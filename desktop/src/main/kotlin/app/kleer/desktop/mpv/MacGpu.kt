package app.kleer.desktop.mpv

import app.kleer.desktop.Platform
import com.sun.jna.Pointer
import java.awt.Canvas
import java.io.File

/** macos-video.m renders into a Core Animation layer without copying video through the JVM. */
internal object MacGpu {
    private val available by lazy {
        if (!Platform.mac || System.getenv("KLEER_MAC_RENDERER") == "software") return@lazy false
        try {
            // Resolve the JDK's copy before loading our library, including in a jlink runtime.
            System.loadLibrary("jawt")
            val directory = System.getProperty("jna.library.path") ?: return@lazy false
            System.load(File(directory, System.mapLibraryName("kleer_video")).absolutePath)
            true
        } catch (_: LinkageError) { false }
    }

    fun create(player: Pointer): Long = if (available) open(Pointer.nativeValue(player)) else 0L
    private external fun open(player: Long): Long
    external fun context(video: Long): Long
    external fun awaitUpdate(video: Long)
    external fun wake(video: Long)
    external fun attach(video: Long, canvas: Canvas?): Boolean
    external fun place(video: Long, x: Int, y: Int, width: Int, height: Int)
    external fun draw(video: Long, width: Int, height: Int): Boolean
    external fun copy(video: Long, pixels: IntArray)
    external fun close(video: Long)
}
