package app.kleer.desktop.mpv

import com.sun.management.OperatingSystemMXBean
import java.io.File
import java.lang.management.ManagementFactory
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import kotlin.io.path.createTempDirectory

/** Run with ./gradlew -p desktop benchmarkMacPlayback on Apple Silicon. Measures completed
 * offscreen renders, not refreshes on a physical display. CPU is process time, 100% per core. */
internal object MacPlaybackBenchmark {
    @JvmStatic fun main(args: Array<String>) {
        val dir = createTempDirectory("kleer-video").toFile()
        try {
            val generator = dir.resolve("pattern").absolutePath
            runCommand("swiftc", "-O", "src/test/fixtures/playback.swift", "-o", generator)
            fun clip(width: Int, height: Int, fps: Int) = dir.resolve("${height}p$fps.mp4").also {
                runCommand(generator, width.toString(), height.toString(), fps.toString(), it.absolutePath)
            }
            val film = clip(1920, 1080, 24)
            val hd = clip(1920, 1080, 60)
            val uhd = clip(3840, 2160, 60)
            measure(film, 1512, 949)
            measure(hd, 1920, 1080)
            measure(uhd, 3840, 2160)
            measure(uhd, 3024, 1898)
        } finally { dir.deleteRecursively() }
    }

    private fun runCommand(vararg args: String) {
        check(ProcessBuilder(*args).inheritIO().start().waitFor() == 0) { "Could not generate benchmark video" }
    }

    private fun measure(clip: File, width: Int, height: Int) {
        val cpu = ManagementFactory.getOperatingSystemMXBean() as OperatingSystemMXBean
        val player = Mpv.create()
        try {
            player.option("config", "no")
            player.option("vo", "libmpv")
            player.option("ao", "null")
            player.option("idle", "yes")
            player.option("keep-open", "yes")
            player.option("force-window", "no")
            player.option("cache", "yes")
            player.option("demuxer-max-bytes", "512MiB")
            player.option("demuxer-readahead-secs", "60")
            MpvControls.configure(player)
            player.initialize()
            check(player.accelerated) { "The benchmark requires the Mac GPU renderer" }
            player.set("hwdec", "auto-safe")
            player.activateVideo()
            val started = CountDownLatch(1)
            player.listen { if (it == Mpv.Event.PlaybackRestart) started.countDown() }
            MpvControls.load(player)
            val frames = AtomicInteger()
            checkNotNull(MacVideo.current.get()).resize(width, height, direct = true) { frames.incrementAndGet() }
            SwingUtilities.invokeAndWait { }
            check(player.command("loadfile", clip.absolutePath) && started.await(5, TimeUnit.SECONDS))
            Thread.sleep(750) // Exclude startup, including first-use shader compilation.
            fun drops() = checkNotNull(player.get("frame-drop-count")).toLong()
            val delays = mutableListOf<Long>()
            val initialDrops = drops()
            val initialFrames = frames.get()
            val initialCpu = cpu.processCpuTime
            val start = System.nanoTime()
            while (System.nanoTime() - start < 6_000_000_000L) {
                val queued = System.nanoTime()
                SwingUtilities.invokeAndWait { delays += System.nanoTime() - queued }
                Thread.sleep(3)
            }
            val seconds = (System.nanoTime() - start) / 1e9
            val process = (cpu.processCpuTime - initialCpu) / 1e9
            val rendered = frames.get() - initialFrames
            check(rendered > 0) { "Video stalled" }
            delays.sort()
            val p95Ms = delays[((delays.size - 1) * 0.95).toInt()] / 1e6
            System.out.printf(Locale.ROOT, "%s at %dx%d  %s  %.1f fps  %d drops  %.1f%% CPU  %.2f ms Swing p95%n",
                clip.name, width, height, player.get("hwdec-current"), rendered / seconds, drops() - initialDrops,
                process * 100 / seconds, p95Ms)
        } finally { player.destroy() }
    }
}
