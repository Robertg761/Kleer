package app.kleer.desktop.mpv

import app.kleer.desktop.Platform
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.io.path.createTempFile
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MacVideoTest {
    @Test fun softwareFallback() = checkRenderer(preferGpu = false)
    @Test fun defaultRenderer() = checkRenderer(preferGpu = true)

    private fun checkRenderer(preferGpu: Boolean) {
        if (!Platform.mac) return
        // Red above blue. The GL framebuffer, the IOSurface and the software renderer must agree
        // on orientation, channel order and the row stride, including an odd-sized destination.
        val clip = createTempFile(suffix = ".y4m").toFile()
        clip.outputStream().buffered().use { out ->
            out.write("YUV4MPEG2 W64 H36 F25:1 Ip A1:1 C420jpeg\n".toByteArray())
            repeat(100) {
                out.write("FRAME\n".toByteArray())
                out.write(ByteArray(64 * 36) { if (it < 64 * 18) 81 else 41 })
                out.write(ByteArray(32 * 18) { if (it < 32 * 9) 90 else 240.toByte() })
                out.write(ByteArray(32 * 18) { if (it < 32 * 9) 240.toByte() else 110 })
            }
        }
        val player = Mpv.create()
        try {
            player.option("config", "no")
            player.option("vo", "libmpv")
            player.option("ao", "null")
            player.option("idle", "yes")
            player.option("pause", "yes")
            player.option("force-window", "no")
            player.initialize(preferGpu = preferGpu)
            if (!preferGpu || System.getenv("KLEER_MAC_RENDERER") == "software") assertFalse(player.accelerated)
            else if (System.getenv("KLEER_REQUIRE_GPU") == "1") assertTrue(player.accelerated, "Missing Mac GPU renderer")
            // A player still opening must not claim the currently visible surface.
            assertNull(MacVideo.current.get())
            player.activateVideo()
            val renderer = checkNotNull(MacVideo.current.get())
            val ready = CountDownLatch(1)
            player.listen { if (it == Mpv.Event.PlaybackRestart) ready.countDown() }
            assertTrue(player.command("loadfile", clip.absolutePath))
            assertTrue(ready.await(5, TimeUnit.SECONDS), "Hidden video must start before the panel is shown")
            for (width in listOf(321, 640)) {
                val drawn = CountDownLatch(1)
                renderer.resize(width, 181, direct = false) { drawn.countDown() }
                assertTrue(drawn.await(2, TimeUnit.SECONDS), "Paused video must repaint on resize")
                var checked = false
                renderer.paint {
                    val top = it.getRGB(width / 2, 45) and 0xffffff
                    val bottom = it.getRGB(width / 2, 135) and 0xffffff
                    assertTrue(top and 0xff0000 > 0xe00000 && top and 0xffff < 0x1010, "Expected red, got ${top.toString(16)}")
                    assertTrue(bottom and 0xff > 0xe0 && bottom and 0xffff00 < 0x101000, "Expected blue, got ${bottom.toString(16)}")
                    checked = it.width == width
                }
                assertTrue(checked)
            }
            val playing = CountDownLatch(5)
            renderer.resize(640, 360, direct = renderer.accelerated) { playing.countDown() }
            assertTrue(player.set("pause", "no"))
            // A busy UI thread must not stop the render loop.
            SwingUtilities.invokeAndWait { assertTrue(playing.await(2, TimeUnit.SECONDS)) }
        } finally {
            player.destroy()
            clip.delete()
        }
        assertNull(MacVideo.current.get())
    }
}
