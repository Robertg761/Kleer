package app.kleer.desktop.mpv

import app.kleer.core.SelectedStream
import app.kleer.core.StreamDescriptor
import app.kleer.desktop.Platform
import app.kleer.playback.EngineEvent
import app.kleer.playback.ExternalSubtitle
import app.kleer.playback.PlaybackOptions
import app.kleer.playback.PlaybackRequest
import app.kleer.playback.Seekability
import com.sun.net.httpserver.HttpServer
import java.awt.event.InputEvent
import java.awt.event.MouseWheelEvent
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The real Mac engine and packaged controls, with a loopback fixture, memory surface and null audio. */
class MpvEngineTest {
    @Test fun promptClickReturnsToKleerWithThePlayheadAndLeavesTheNextKeyAlone() = withFixture(captureFrames = true) {
        start(hold = true, resumeMs = 15_000)
        val renderer = checkNotNull(MacVideo.current.get())
        val clicks = CopyOnWriteArrayList<Long>()
        ui {
            val remove = checkNotNull(DesktopVideo.showPrompt("Skip recap") { error("Replaced prompt") })
            DesktopVideo.showPrompt("Skip intro") { at ->
                check(SwingUtilities.isEventDispatchThread())
                clicks += at
                seekTo(55_000)
            }
            remove() // A late disposal cannot clear the new button.
        }
        await("episode prompt") {
            var mint = false
            renderer.paint {
                val pixel = it.getRGB(760, 413)
                mint = (pixel shr 8 and 255) > 200 && (pixel shr 16 and 255) in 100..150
            }
            mint
        }
        // A client message still in flight from a previous button must not activate this one.
        assertTrue(player.command("script-message", "kleer", "prompt", "1"))
        ui {
            DesktopVideo.mouse(835, 413, true)
            DesktopVideo.mouse(835, 413, false)
        }
        await("skip by mouse") { player.double("time-pos") == 55.0 }
        assertEquals(listOf(15_000L), clicks)
        runBlocking {
            val command = async(start = CoroutineStart.UNDISPATCHED) { DesktopVideo.commands.first() }
            ui { keypress("n") }
            assertEquals("next", withTimeout(5_000) { command.await() })
        }
    }

    @Test fun trackpadScrollAccumulatesFractionsAndIgnoresHorizontalGestures() = withFixture {
        start(hold = true)
        await("Kleer wheel bindings") { player.get("osc") == "no" }
        assertTrue(player.set("volume", "72"))
        ui {
            val panel = MacVideoPanel()
            fun scroll(rotation: Double, modifiers: Int = 0) {
                val event = MouseWheelEvent(panel, MouseWheelEvent.MOUSE_WHEEL, System.currentTimeMillis(),
                    modifiers, 64, 32, 64, 32, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, 1, rotation)
                panel.dispatchEvent(event)
            }
            repeat(8) { scroll(0.125) }
            scroll(1.0, InputEvent.SHIFT_DOWN_MASK)
            scroll(1.0)
        }
        // Native key bindings and Lua run on separate threads. Wait for the volume updates
        // themselves before checking a subsequent action.
        await("two four-percent wheel steps") { player.double("volume") == 64.0 }
        ui { keypress("RIGHT") }
        await("seek after scrolling") { engine.positionMs in 4_900..5_100 }
        assertEquals(64.0, player.double("volume"))
    }

    @Test fun holdDuringOpenThenUseKeysAndDragWhilePaused() = withFixture {
        start(hold = true)
        assertFalse(events.contains(EngineEvent.Playing))
        assertEquals(Seekability.SEEKABLE, events.filterIsInstance<EngineEvent.Capabilities>().last().seekability)
        assertEquals(125_000L, engine.durationMs)

        ui { keypress("SPACE") }
        await("play") { events.contains(EngineEvent.Playing) }
        events.clear()
        ui { keypress("SPACE") }
        await("pause") { events.contains(EngineEvent.Paused) }
        ui {
            // mpv's own window-dragging used to cancel a slider once it moved far enough.
            repeat(1_500) { mouse(60 + it % 800, 501, null) }
            mouse(150, 501, true)
            repeat(300) { mouse(150 + it, 501, null) }
            mouse(480, 501, false)
        }
        await("drag to the midpoint") { engine.positionMs in 62_400..62_600 }
        ui { keypress("RIGHT") }
        await("configured five second step") { engine.positionMs in 67_400..67_600 }
        assertEquals("yes", player.get("pause"))
        ui {
            repeat(100) { seekTo(10_000 + it * 100L) }
            seekTo(45_000)
        }
        await("final absolute seek") { player.double("time-pos") == 45.0 && engine.positionMs == 45_000L }
    }

    @Test fun aBurstOfLateSubtitlesPublishesStableEntriesAndKeepsTheManualChoice() = withFixture {
        start()
        val additions = List(24) { n ->
            val file = dir.resolve("$n.srt").apply { writeText("1\n00:01:10,000 --> 00:01:12,000\nTest $n\n\n") }
            ExternalSubtitle("entry-$n", if (n == 23) "en" else "fr", file.absolutePath)
        }
        events.clear()
        ui { addSubtitles(additions); addSubtitles(additions) }
        await("preferred addon subtitle") {
            player.get("track-list/count") == "26" && selected() == "x:entry-23"
        }
        assertEquals("1", player.get("sid"))
        ui { selectSubtitle("x:entry-3") }
        await("manual selection") { selected() == "x:entry-3" }
        assertEquals("5", player.get("sid"))
        val lists = events.filterIsInstance<EngineEvent.Tracks>().map { it.subtitles }
        assertTrue(lists.size in 2..3, "Unexpected track publications: ${lists.size}")
        for (list in lists) assertEquals(additions.map { "x:${it.id}" }, list.map { it.id })
        ui { selectSubtitle(null) }
        await("subtitles off") { player.get("sid") == "no" && selected() == null }
    }

    @Test fun slowSubtitleDoesNotHoldUpPauseOrRelease() = withFixture {
        start()
        events.clear()
        ui { addSubtitles(listOf(ExternalSubtitle("slow", "en", "$base/slow.srt"))) }
        await("subtitle request") { requested.count == 0L }
        ui { pause() }
        await("pause while the server is waiting") { events.contains(EngineEvent.Paused) }
        ui { release(); release() }
        val finalCount = events.size
        await("player shutdown while the server is waiting") { MacVideo.current.get() == null }
        reply.countDown()
        ui { keypress("SPACE"); play() }
        assertEquals(finalCount, events.size)
        assertEquals(0L, engine.positionMs)
    }

    @Test fun turningSubtitlesOffDuringDownloadWinsOverThePreferredTrack() = withFixture {
        start()
        events.clear()
        ui { addSubtitles(listOf(ExternalSubtitle("slow", "en", "$base/slow.srt"))) }
        await("preferred subtitle request") { requested.count == 0L }
        ui { selectSubtitle(null) }
        await("subtitles disabled") { player.get("sid") == "no" }
        reply.countDown()
        await("download finished") {
            player.get("track-list/count") == "3" && events.any { it is EngineEvent.SubtitleStatus && !it.loading }
        }
        assertEquals("no", player.get("sid"))
        // Explicitly selecting it afterwards uses the already registered track.
        ui { selectSubtitle("x:slow") }
        await("manual reselection") { selected() == "x:slow" }
        assertEquals("3", player.get("track-list/count"))
    }

    @Test fun sourceReplacementIgnoresOldEventsAndResumesTheNewTimeline() = withFixture {
        start()
        ui {
            repeat(100) { seekTo(2_000L * (it % 20)) }
            keypress("SPACE")
        }
        start(hold = true, resumeMs = 70_000)
        await("new resume position") { engine.positionMs in 69_900..70_100 }
        assertEquals("yes", player.get("pause"))
        assertFalse(events.any { it is EngineEvent.Failed || it == EngineEvent.Playing || it == EngineEvent.Stopped })
        start(hold = true, resumeMs = 120_000)
        await("restart near the end") {
            events.any { it is EngineEvent.StartPosition && it.positionMs == 0L } && player.double("time-pos") == 0.0
        }
    }

    private fun withFixture(captureFrames: Boolean = false, test: Fixture.() -> Unit) {
        if (Platform.mac) Fixture(captureFrames).use(test)
    }

    private class Fixture(private val captureFrames: Boolean) : AutoCloseable {
        val dir = createTempDirectory("kleer-mpv").toFile()
        val events = CopyOnWriteArrayList<EngineEvent>()
        val requested = CountDownLatch(1)
        val reply = CountDownLatch(1)
        private var surface: MacVideo? = null
        @Volatile lateinit var player: Mpv
        val engine = MpvEngine(dir) {
            Mpv.create().also { it.option("ao", "null"); player = it }
        }
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            serveTestPattern()
            createContext("/slow.srt") { exchange -> exchange.use {
                requested.countDown()
                reply.await(15, TimeUnit.SECONDS)
                val srt = "1\n00:00:00,000 --> 00:00:05,000\nSlow subtitle\n\n".toByteArray()
                it.sendResponseHeaders(200, srt.size.toLong())
                it.responseBody.write(srt)
            } }
            start()
        }
        val base = "http://127.0.0.1:${server.address.port}"

        fun start(hold: Boolean = false, resumeMs: Long = 0) {
            val descriptor = StreamDescriptor("fixture", buildJsonObject { put("url", "$base/video.mp4") })
            val request = PlaybackRequest(SelectedStream("movie", "tt1", descriptor, resumeMs), emptyList(),
                options = PlaybackOptions(preferredSubtitleLanguage = "en"))
            ui {
                events.clear()
                prepare(request) { check(SwingUtilities.isEventDispatchThread()); events.add(it) }
                updateSeekStep(5_000)
                if (hold) holdStart()
            }
            await("initial playback and tracks") {
                events.contains(if (hold) EngineEvent.Paused else EngineEvent.Playing) &&
                    events.any { it is EngineEvent.Tracks && it.video.isNotEmpty() }
            }
        }

        fun selected() = events.filterIsInstance<EngineEvent.Tracks>().lastOrNull()?.subtitles?.singleOrNull { it.selected }?.id

        fun ui(action: MpvEngine.() -> Unit) = SwingUtilities.invokeAndWait { engine.action() }

        fun await(what: String, ready: () -> Boolean) {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!ready()) {
                check(System.nanoTime() < deadline) { "Timed out waiting for $what, events ${events.map { it.javaClass.simpleName }}" }
                val current = MacVideo.current.get()
                if (current !== surface) {
                    surface = current
                    // Initial playback can arrive before the fixture sees the surface. Apply the capture
                    // mode here so a late attachment never switches a pixel test to direct presentation.
                    current?.resize(960, 600, direct = current.accelerated && !captureFrames) {}
                }
                Thread.sleep(8)
            }
        }

        override fun close() {
            reply.countDown()
            try {
                ui { release() }
                // Release runs in the background. Keep the HTTP fixture alive until
                // the demuxer has stopped reading the current range.
                await("renderer release") { MacVideo.current.get() == null }
            } finally {
                server.stop(0)
                dir.deleteRecursively()
            }
        }
    }
}

/** Byte ranges let the real demuxer seek while all traffic stays on loopback. */
internal fun HttpServer.serveTestPattern() {
    val clip = File("../fixtures/media/test-pattern.mp4").readBytes()
    createContext("/video.mp4") { exchange -> exchange.use {
        val range = it.requestHeaders.getFirst("Range")
        val start = range?.substringAfter('=')?.substringBefore('-')?.toInt() ?: 0
        it.responseHeaders.add("Accept-Ranges", "bytes")
        if (range != null) it.responseHeaders.add("Content-Range", "bytes $start-${clip.lastIndex}/${clip.size}")
        it.sendResponseHeaders(if (range != null) 206 else 200, (clip.size - start).toLong())
        it.responseBody.write(clip, start, clip.size - start)
    } }
}
