package app.kleer.desktop.mpv

import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import java.awt.Graphics
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JPanel
import javax.swing.Timer

/** AWT on macOS cannot supply an X11/Win32 window handle. Use libmpv's software render API. */
internal class MacVideo(handle: Pointer) : AutoCloseable {
    private val api = LibMpv.instance
    private val context: Pointer
    private var closed = false
    private var frame: Frame? = null

    init {
        val result = PointerByReference()
        Memory(3).use { name ->
            name.setString(0, "sw")
            params(1 to name).use {
                if (api.mpv_render_context_create(result, handle, it) < 0) throw MpvException("Cannot create software renderer")
            }
        }
        context = result.value
        current.set(this)
    }

    // mpv_render_param is a 32-bit enum, alignment padding and a pointer on arm64.
    private class Frame(val width: Int, val height: Int) : AutoCloseable {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val pixels = (image.raster.dataBuffer as DataBufferInt).data
        val bytes = Memory(pixels.size * 4L)
        val size = Memory(8).apply { setInt(0, width); setInt(4, height) }
        val format = Memory(5).apply { setString(0, "bgr0") }
        val stride = Memory(8).apply { setLong(0, width * 4L) }
        // SW_SIZE, SW_FORMAT, SW_STRIDE, SW_POINTER (mpv/render.h).
        val args = params(17 to size, 18 to format, 19 to stride, 20 to bytes)
        override fun close() { listOf(args, size, format, stride, bytes).forEach { it.close() } }
    }

    @Synchronized fun render(width: Int, height: Int): BufferedImage? {
        if (closed || width <= 0 || height <= 0) return null
        val changed = api.mpv_render_context_update(context) and 1L != 0L
        val previous = frame
        if (previous?.width == width && previous.height == height && !changed) return null
        val next = if (previous?.width == width && previous.height == height) previous else {
            previous?.close()
            Frame(width, height).also { frame = it }
        }
        if (api.mpv_render_context_render(context, next.args) < 0) return null
        next.bytes.read(0, next.pixels, 0, next.pixels.size)
        return next.image
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        current.compareAndSet(this, null)
        api.mpv_render_context_free(context)
        frame?.close()
        frame = null
    }

    companion object {
        val current = AtomicReference<MacVideo?>()
        private fun params(vararg values: Pair<Int, Pointer>) = Memory(16L * (values.size + 1)).apply {
            clear()
            values.forEachIndexed { i, (type, data) ->
                setInt(i * 16L, type)
                setPointer(i * 16L + 8, data)
            }
        }
    }
}

internal class MacVideoPanel : JPanel() {
    private var image: BufferedImage? = null
    private val timer = Timer(16) {
        MacVideo.current.get()?.render(width, height)?.let { image = it; repaint() }
    }
    init {
        background = java.awt.Color.BLACK
        isFocusable = false
        val mouse = object : MouseAdapter() {
            override fun mouseMoved(e: MouseEvent) = DesktopVideo.mouse(e.x, e.y)
            override fun mouseDragged(e: MouseEvent) = mouseMoved(e)
            override fun mousePressed(e: MouseEvent) {
                if (e.button == MouseEvent.BUTTON1) DesktopVideo.mouse(e.x, e.y, pressed = true)
            }
            override fun mouseReleased(e: MouseEvent) {
                if (e.button == MouseEvent.BUTTON1) DesktopVideo.mouse(e.x, e.y, pressed = false)
            }
            // mpv derives double-clicks from the down/up events and knows if a control is under the pointer.
            override fun mouseWheelMoved(e: MouseWheelEvent) {
                mouseMoved(e)
                if (e.preciseWheelRotation != 0.0) {
                    DesktopVideo.keypress(if (e.preciseWheelRotation < 0) "WHEEL_UP" else "WHEEL_DOWN")
                }
            }
        }
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
        addMouseWheelListener(mouse)
    }
    override fun addNotify() { super.addNotify(); timer.start() }
    override fun removeNotify() { timer.stop(); image = null; super.removeNotify() }
    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        image?.let { g.drawImage(it, 0, 0, width, height, null) }
    }
}
