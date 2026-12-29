package app.kleer.desktop.mpv

import androidx.compose.ui.awt.ComposeWindow
import app.kleer.core.CoreCommandResult
import app.kleer.core.SelectedStream
import app.kleer.core.StreamDescriptor
import app.kleer.desktop.DesktopNative
import app.kleer.desktop.configureVideoBackground
import app.kleer.playback.PlaybackController
import app.kleer.playback.PlaybackPhase
import app.kleer.player.PlayerScreen
import app.kleer.ui.KleerTheme
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.net.httpserver.HttpServer
import java.awt.GraphicsEnvironment
import java.awt.KeyboardFocusManager
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.net.InetSocketAddress
import javax.swing.SwingUtilities
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Opt-in because WindowServer must be running. An IOSurface can contain a perfect
 * frame even if Core Animation never presents it. Sample the composited window.
 */
internal object MacPlaybackWindowCheck {
    private interface Probe : Library {
        fun samplePlayerWindow(pixels: IntArray, width: Int, height: Int): Int
        fun holdUntilMetal(): Int
        fun releasePlayerFrames()
    }

    @JvmStatic fun main(args: Array<String>) {
        DesktopNative.prepareTorrent()
        val dir = createTempDirectory("kleer-window").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val controller = PlaybackController(scope, {
            MpvEngine(dir) { Mpv.create().apply { option("ao", "null") } }
        }, { CoreCommandResult.Success })
        var window: ComposeWindow? = null
        try {
            val library = dir.resolve("window.dylib").absolutePath
            check(ProcessBuilder("clang", "-mmacosx-version-min=12.0", "-fobjc-arc", "-dynamiclib",
                "src/test/fixtures/player-window.m", "-framework", "AppKit", "-framework", "CoreGraphics",
                "-framework", "QuartzCore", "-framework", "IOSurface", "-o", library)
                .inheritIO().start().waitFor() == 0)
            val probe = Native.load(library, Probe::class.java)
            server.serveTestPattern()
            server.start()
            val stream = StreamDescriptor("fixture", buildJsonObject { put("url", "http://127.0.0.1:${server.address.port}/video.mp4") })
            val selection = SelectedStream("movie", "tt1", stream, 0)
            val left = GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.minOf { it.defaultConfiguration.bounds.x }
            SwingUtilities.invokeAndWait {
                window = ComposeWindow().apply {
                    title = "Kleer playback check"
                    isUndecorated = true
                    focusableWindowState = false
                    isAutoRequestFocus = false
                    opacity = 0f
                    setBounds(left - 2400, 100, 1280, 720)
                    setContent {
                        KleerTheme(television = true) {
                            PlayerScreen(controller, {}, television = true, title = "Test film")
                        }
                    }
                    configureVideoBackground()
                    isVisible = true
                    check(locationOnScreen.x + width < left)
                    opacity = 1f
                }
            }
            val pixels = IntArray(160 * 90)
            fun await(label: String, width: Int, ready: () -> Boolean) {
                val deadline = System.nanoTime() + 5_000_000_000L
                while (true) {
                    val size = probe.samplePlayerWindow(pixels, 160, 90)
                    if (size > 0) check(pixels.count { p ->
                        (p shr 16 and 255) > 225 && (p shr 8 and 255) > 225 && (p and 255) > 225
                    } < pixels.size * 0.9) { "White flash while waiting for $label" }
                    if (size == width && ready()) break
                    check(System.nanoTime() < deadline) {
                        "No $label in offscreen window, size=$size, phase=${controller.state.value.phase}"
                    }
                    Thread.sleep(8)
                }
                println("PASS $label")
            }
            fun loading() = pixels.count { (it and 0xffffff) < 0x303030 } > pixels.size * 0.9 &&
                pixels.count { (it and 0xffffff) > 0xaaaaaa } >= 6
            fun pattern() = pixels.count { p ->
                val r = p shr 16 and 255
                val g = p shr 8 and 255
                val b = p and 255
                maxOf(r, g, b) - minOf(r, g, b) > 70
            } > pixels.size / 4
            await("loading UI", 1280) { loading() }
            SwingUtilities.invokeAndWait { controller.play(selection) }
            await("test pattern", 1280) { controller.state.value.phase == PlaybackPhase.PLAYING && pattern() }
            val gpu = checkNotNull(MacVideo.current.get()).accelerated
            check(gpu == (System.getenv("KLEER_MAC_RENDERER") != "software"))
            fun awaitMotion(label: String, changes: Int, width: Int = 1280) {
                val previous = pixels.copyOf()
                var seen = 0
                await(label, width) {
                    // Exclude the toolbar. A ticking progress indicator can hide a frozen movie.
                    if (pattern() && (160 * 20 until 160 * 67).count { pixels[it] != previous[it] } > 200) {
                        pixels.copyInto(previous)
                        seen++
                    }
                    seen >= changes
                }
            }
            awaitMotion("motion inside video", 2)
            if (gpu) {
                try {
                    await("Metal presentation when the surface pool is busy", 1280) { probe.holdUntilMetal() != 0 }
                    awaitMotion("motion while the original buffers are busy", 12)
                } finally { probe.releasePlayerFrames() }
            }
            // Dispatch to our own panel only. This also exercises the conversion
            // from AWT points to the backing pixels used by the mpv controls.
            SwingUtilities.invokeAndWait {
                val panel = checkNotNull(MacVideo.panel)
                fun mouse(id: Int, button: Int) {
                    panel.dispatchEvent(MouseEvent(panel, id, System.currentTimeMillis(), 0,
                        59, 670, 59, 670, 1, false, button))
                }
                mouse(MouseEvent.MOUSE_MOVED, MouseEvent.NOBUTTON)
                mouse(MouseEvent.MOUSE_PRESSED, MouseEvent.BUTTON1)
                mouse(MouseEvent.MOUSE_RELEASED, MouseEvent.BUTTON1)
            }
            await("pause by mouse", 1280) { controller.state.value.phase == PlaybackPhase.PAUSED && pattern() }
            SwingUtilities.invokeAndWait {
                window!!.setSize(960, 540)
            }
            await("paused picture after resize", 960) { controller.state.value.phase == PlaybackPhase.PAUSED && pattern() }
            SwingUtilities.invokeAndWait {
                val panel = checkNotNull(MacVideo.panel)
                val manager = KeyboardFocusManager.getCurrentKeyboardFocusManager()
                for (id in listOf(KeyEvent.KEY_PRESSED, KeyEvent.KEY_RELEASED)) {
                    manager.dispatchEvent(KeyEvent(panel, id, System.currentTimeMillis(), 0, KeyEvent.VK_SPACE, ' '))
                }
            }
            await("resume by keyboard", 960) { controller.state.value.phase == PlaybackPhase.PLAYING && pattern() }
            awaitMotion("motion after resizing and resuming", 3, width = 960)
            SwingUtilities.invokeAndWait { controller.stop() }
            await("Compose UI after stopping", 960) { loading() }
        } finally {
            SwingUtilities.invokeAndWait {
                controller.stop()
                window?.dispose()
            }
            scope.cancel()
            server.stop(0)
            dir.deleteRecursively()
        }
    }
}
