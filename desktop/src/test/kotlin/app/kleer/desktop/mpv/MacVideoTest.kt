package app.kleer.desktop.mpv

import app.kleer.desktop.Platform
import kotlin.test.Test
import kotlin.test.assertTrue

class MacVideoTest {
    @Test fun rendersRedFrameAndReleasesContext() {
        if (!Platform.mac) return
        val clip = kotlin.io.path.createTempFile(suffix = ".y4m").toFile()
        clip.outputStream().buffered().use { out ->
            out.write("YUV4MPEG2 W64 H36 F25:1 Ip A1:1 C420jpeg\n".toByteArray())
            repeat(100) {
                out.write("FRAME\n".toByteArray())
                out.write(ByteArray(64 * 36) { 81 })
                out.write(ByteArray(32 * 18) { 90 })
                out.write(ByteArray(32 * 18) { 240.toByte() })
            }
        }
        val player = Mpv.create()
        try {
            player.option("config", "no")
            player.option("vo", "libmpv")
            player.option("ao", "null")
            player.option("idle", "yes")
            player.option("force-window", "no")
            player.initialize()
            player.listen {}
            assertTrue(player.command("loadfile", clip.absolutePath))
            val renderer = checkNotNull(MacVideo.current.get())
            for (width in listOf(320, 640)) {
                val deadline = System.nanoTime() + 5_000_000_000L
                var red = false
                while (!red && System.nanoTime() < deadline) {
                    val rgb = renderer.render(width, 180)?.getRGB(width / 2, 90) ?: 0
                    red = rgb and 0xff0000 > 0xe00000 && rgb and 0xffff < 0x1010
                    Thread.sleep(16)
                }
                assertTrue(red, "Expected red video at width $width")
            }
        } finally { player.destroy(); clip.delete() }
        assertTrue(MacVideo.current.get() == null)
    }
}
