package app.kleer.desktop.mpv

import java.io.ByteArrayInputStream
import java.util.concurrent.LinkedBlockingQueue
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Real mpv, a generated grey video and a memory-only surface. No screen, mouse or speakers needed. */
class MpvControlsTest {
    private val dir = createTempDirectory("kleer-controls").toFile()
    private val player = Mpv.create()
    private val messages = LinkedBlockingQueue<String>()
    private lateinit var renderer: MacVideo
    private var width = 960
    private var height = 600

    @BeforeTest fun prepare() {
        val clip = dir.resolve("video.y4m")
        clip.outputStream().buffered().use { out ->
            out.write("YUV4MPEG2 W64 H36 F10:1 Ip A1:1 C420jpeg\n".toByteArray())
            repeat(400) {
                out.write("FRAME\n".toByteArray())
                out.write(ByteArray(64 * 36) { 100 })
                out.write(ByteArray(2 * 32 * 18) { 128.toByte() })
            }
        }
        player.option("config", "no")
        player.option("vo", "libmpv")
        player.option("force-window", "no")
        player.option("ao", "null")
        player.option("idle", "yes")
        player.option("pause", "yes")
        player.option("sub-pos", "95")
        MpvControls.configure(player)
        player.initialize(renderVideo = true)
        player.activateVideo()
        renderer = checkNotNull(MacVideo.current.get())
        renderer.resize(width, height, direct = false) {}
        player.listen { event ->
            if (event is Mpv.Event.ClientMessage && event.args.firstOrNull() == "kleer") messages.add(event.args.drop(1).joinToString(" "))
        }
        MpvControls.load(player)
        assertTrue(player.command("loadfile", clip.absolutePath))
        expect("controls-ready")
        MpvControls.update(player, "Test {title}", "Part one", 10_000, false)
        waitFor("mint play button") { green(45, 550) > 180 }
    }

    @AfterTest fun dispose() {
        player.destroy()
        dir.deleteRecursively()
    }

    @Test fun episodePromptOutlivesTheToolbarAndOnlyTheButtonPressedCanBeActivated() {
        MpvControls.updatePrompt(player, "Skip intro", 17)
        waitFor("intro over the video") { green(760, 413) > 180 }
        waitFor("toolbar hidden, prompt still up") {
            player.double("sub-pos") == 95.0 && green(45, 550) < 150 && green(760, 413) > 180
        }
        // A resize while the toolbar timer is stopped also moves the hit area (1.5× controls here).
        width = 1920
        height = 1080
        renderer.resize(width, height, direct = false)
        waitFor("scaled prompt without toolbar") { green(1620, 800) > 180 && green(68, 1005) < 150 }
        click(1733, 800)
        expect("prompt 17")
        width = 960
        height = 600
        renderer.resize(width, height, direct = false)
        waitFor("toolbar and prompt after click") { green(45, 550) > 180 && green(760, 413) > 180 }

        // A menu owns its rectangle. A click there must never reach the prompt underneath.
        click(741, 550)
        waitFor("speed menu covering prompt") { green(760, 413) < 55 }
        key("ESC")
        waitFor("prompt restored") { green(760, 413) > 180 }

        // The intro ended between mouse down and up. Do not activate either the old or new button.
        MpvControls.mouse(player, 835, 413, true)
        MpvControls.updatePrompt(player, null, 17)
        waitFor("intro removed") { green(760, 413) < 150 }
        MpvControls.updatePrompt(player, "Next episode", 18)
        waitFor("next episode") { green(760, 413) > 180 }
        MpvControls.mouse(player, 835, 413, false)
        click(835, 413)
        expect("prompt 18")
        MpvControls.updatePrompt(player, null, 18)
        waitFor("next episode removed") { green(760, 413) < 150 }
        click(835, 413)
        key("ESC")
        expect("back")
    }

    @Test fun packagedControlsRenderAndHandleClicksAtWindowAndFullscreenSizes() {
        assertEquals("no", player.get("osc"))
        assertEquals("no", player.get("osd-bar"))
        assertTrue(green(480, 300) in 65..135)
        assertTrue(player.double("sub-pos")!! < 95)

        // Rapid clicks on controls must not be interpreted as a fullscreen double-click.
        click(803, 550)
        expect("loudness")
        click(913, 550)
        expect("fullscreen")
        click(480, 501)
        waitFor("seek") { (player.double("time-pos") ?: 0.0) in 19.5..20.5 }
        click(298, 550)
        waitFor("volume") { (player.double("volume") ?: 0.0) in 48.0..52.0 }
        click(741, 550)
        waitFor("open speed menu") { green(800, 335) < 55 }
        click(800, 339)
        waitFor("speed selection") { player.double("speed") == 1.25 }
        click(858, 550)
        // Check the left edge, outside the speed menu's bounds.
        waitFor("audio menu") { green(590, 398) < 55 }
        click(893, 439)
        expect("loudness")
        key("ESC")
        waitFor("dismiss menu") { green(590, 398) > 55 }

        width = 1512
        height = 949
        renderer.resize(width, height, direct = false) {}
        MpvControls.update(player, "Test", "", 10_000, true)
        MpvControls.mouse(player, 1457, 890)
        waitFor("resized play button") { green(54, 890) > 180 }
        click(1457, 890)
        expect("fullscreen")
        waitFor("hidden controls and original subtitle position") { player.double("sub-pos") == 95.0 && green(54, 890) < 150 }
        MpvControls.mouse(player, 1456, 890)
        waitFor("same controls shown again") { green(54, 890) > 180 }
        key("ESC")
        expect("back")
    }

    @Test fun keyboardNavigatesAudioAndScrollableSubtitleMenusWithoutSeeking() {
        val format = AudioFormat(8000f, 8, 1, false, false)
        val silent = ByteArray(40 * 8000) { 128.toByte() }
        listOf("eng", "fra").forEachIndexed { index, lang ->
            val file = dir.resolve("$lang.wav")
            AudioInputStream(ByteArrayInputStream(silent), format, silent.size.toLong()).use {
                AudioSystem.write(it, AudioFileFormat.Type.WAVE, file)
            }
            assertTrue(player.command("audio-add", file.absolutePath, if (index == 0) "select" else "auto", lang, lang))
        }
        for (i in 1..8) {
            val file = dir.resolve("track$i.srt")
            file.writeText("1\n00:00:30,000 --> 00:00:32,000\nLine $i\n\n")
            assertTrue(player.command("sub-add", file.absolutePath, "auto"))
        }
        MpvControls.updateLanguages(player, listOf("eng", "fra"))
        player.command("keybind", "RIGHT", "seek 10 relative+exact")
        waitFor("external tracks") { player.get("track-list/count") == "11" && player.get("aid") == "1" }

        fun openAudio() {
            click(858, 550)
            waitFor("selected Audio tab") { green(595, 276) in 34..50 }
        }
        // Observe the focus highlight on each row. Sending the entire sequence before the
        // next frame can overflow mpv's input queue, especially with a software renderer.
        fun downTo(y: Int) {
            key("DOWN")
            waitFor("focus on row at $y") { green(584, y) in 34..50 }
        }
        openAudio()
        repeat(3) { downTo(339 + it * 50) }
        key("ENTER")
        waitFor("second audio track") { player.get("aid") == "2" && green(595, 276) > 55 }
        openAudio()
        key("RIGHT")
        waitFor("selected Subtitles tab") { green(763, 132) in 34..50 }
        repeat(6) { downTo(189 + it * 50) }
        // With six rows visible the focus stays at the bottom and the scrollbar moves.
        repeat(3) { step ->
            key("DOWN")
            waitFor("scroll step $step") { green(923, 380 + step * 33) > 150 }
        }
        key("ENTER")
        waitFor("last subtitle track") { player.get("sid") == "8" && green(800, 335) > 55 }
        assertEquals(0.0, player.double("time-pos"))
        key("RIGHT")
        waitFor("seek restored") { (player.double("time-pos") ?: 0.0) in 9.5..10.5 }
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        do {
            if (condition()) return
            Thread.sleep(12)
        } while (System.nanoTime() < deadline)
        error("Timed out waiting for $what, ${player.get("mpv-version")}, audio ${player.get("aid")}, " +
            "subtitles ${player.get("sid")}, time ${player.get("time-pos")}, messages $messages")
    }

    private fun expect(message: String) {
        waitFor(message) { messages.isNotEmpty() }
        assertEquals(message, messages.remove())
    }

    private fun key(name: String) = assertTrue(player.command("keypress", name))

    private fun click(x: Int, y: Int) {
        MpvControls.mouse(player, x, y, true)
        MpvControls.mouse(player, x, y, false)
    }

    private fun green(x: Int, y: Int): Int {
        var green = 0
        renderer.paint { if (it.width == width && it.height == height) green = it.getRGB(x, y) shr 8 and 255 }
        return green
    }
}
