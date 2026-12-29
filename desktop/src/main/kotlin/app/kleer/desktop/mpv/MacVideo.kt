package app.kleer.desktop.mpv

import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import java.awt.Canvas
import java.awt.Frame
import java.awt.Graphics
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.HierarchyBoundsAdapter
import java.awt.event.HierarchyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.event.WindowStateListener
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

/**
 * One render thread per embedded player. libmpv times frames inside render(), sometimes waiting a
 * whole frame interval. Neither the AWT event thread nor the mpv client thread should ever do that.
 * Keep servicing mpv even when the window is hidden so startup, seeking and quitting cannot stall.
 */
internal class MacVideo(handle: Pointer, preferGpu: Boolean) : AutoCloseable {
    private val api = LibMpv.instance
    private val ready = CompletableFuture<Long>()
    // The software fallback also works without the Mac JNI bridge.
    private val updates = Semaphore(0)
    private val pending = AtomicBoolean(false)
    private val wakeup = LibMpv.RenderUpdate { signalSoftware() }
    private val worker = Thread({
        try {
            runRenderer(handle, preferGpu)
        } catch (error: Throwable) {
            // On startup, signal failure only after releasing all native resources.
            if (!ready.completeExceptionally(error)) throw error
        }
    }, "kleer-mpv-render").apply { isDaemon = true }
    @Volatile private var closed = false
    @Volatile private var output: Output? = null
    private val imageLock = Any()
    private var front: BufferedImage? = null
    private var back: BufferedImage? = null
    private val gpu: Long
    val accelerated: Boolean get() = gpu != 0L

    init {
        worker.start()
        gpu = ready.join()
    }

    /** Publish only after the engine has accepted this player. A cancelled prepare cannot steal a window. */
    @Synchronized fun activate() {
        if (closed) return
        current.set(this)
        SwingUtilities.invokeLater { panel?.refresh() }
    }

    /** Attach/detach on the AWT thread while the heavyweight Canvas peer is valid. */
    @Synchronized fun attach(canvas: Canvas?): Boolean =
        !closed && accelerated && MacGpu.attach(gpu, canvas)

    @Synchronized fun place(x: Int, y: Int, width: Int, height: Int) {
        if (!closed && accelerated) MacGpu.place(gpu, x, y, width, height)
    }

    private class Output(val width: Int, val height: Int, val direct: Boolean, val present: () -> Unit)

    @Synchronized fun resize(width: Int, height: Int, direct: Boolean, present: () -> Unit = {}) {
        if (closed) return
        output = if (width > 0 && height > 0) Output(width, height, direct && accelerated, present) else null
        if (accelerated) MacGpu.wake(gpu) else signalSoftware()
    }

    // Called under mpv's own lock. Coalesce new work without blocking or calling back into mpv.
    private fun signalSoftware() {
        if (!pending.getAndSet(true)) updates.release()
    }

    fun paint(draw: (BufferedImage) -> Unit) {
        synchronized(imageLock) { front?.let(draw) }
    }

    private fun runRenderer(handle: Pointer, preferGpu: Boolean) {
        val native = if (preferGpu) MacGpu.create(handle) else 0L
        val context = if (native != 0L) Pointer(MacGpu.context(native)) else softwareContext(handle)
        try {
            if (native == 0L) api.mpv_render_context_set_update_callback(context, wakeup, null)
            ready.complete(native)
            Memory(4).use { skip ->
                skip.setInt(0, 1)
                params(13 to skip).use { renderLoop(context, native, it) } // MPV_RENDER_PARAM_SKIP_RENDERING
            }
        } finally {
            deactivate()
            if (native != 0L) MacGpu.close(native) else {
                api.mpv_render_context_set_update_callback(context, null, null)
                api.mpv_render_context_free(context)
            }
        }
    }

    private fun renderLoop(context: Pointer, native: Long, skip: Pointer) {
        var previous: Output? = null
        var frame: Frame? = null
        try {
            while (!closed) {
                if (native != 0L) MacGpu.awaitUpdate(native) else {
                    updates.acquireUninterruptibly()
                    pending.set(false)
                }
                if (closed) break
                val next = output
                val changed = api.mpv_render_context_update(context) and 1L != 0L
                if (previous === next && !changed) continue
                previous = next
                if (next == null) {
                    if (changed) api.mpv_render_context_render(context, skip)
                    continue
                }
                val w = next.width
                val h = next.height
                if (native != 0L) {
                    if (!MacGpu.draw(native, w, h)) {
                        // The compositor still has every surface. Consume the frame instead of blocking mpv.
                        api.mpv_render_context_render(context, skip)
                        continue
                    }
                } else {
                    if (frame?.width != w || frame.height != h) {
                        frame?.close()
                        frame = Frame(w, h)
                    }
                    if (api.mpv_render_context_render(context, frame.args) < 0) continue
                }
                if (!next.direct) copyFrame(next, native, frame)
                if (output === next) next.present()
            }
        } finally { frame?.close() }
    }

    private fun copyFrame(target: Output, native: Long, frame: Frame?) {
        val image = back?.takeIf { it.width == target.width && it.height == target.height }
            ?: BufferedImage(target.width, target.height, BufferedImage.TYPE_INT_RGB)
        val pixels = (image.raster.dataBuffer as DataBufferInt).data
        if (native != 0L) MacGpu.copy(native, pixels)
        else checkNotNull(frame).bytes.read(0, pixels, 0, pixels.size)
        // AWT may draw the previous image while the renderer fills the other one.
        synchronized(imageLock) { back = front; front = image }
    }

    private fun softwareContext(handle: Pointer): Pointer {
        val result = PointerByReference()
        Memory(3).use { name ->
            name.setString(0, "sw")
            params(1 to name).use {
                if (api.mpv_render_context_create(result, handle, it) < 0) throw MpvException("Cannot create software renderer")
            }
        }
        return result.value
    }

    private class Frame(val width: Int, val height: Int) : AutoCloseable {
        val bytes = Memory(width * 4L * height)
        val size = Memory(8).apply { setInt(0, width); setInt(4, height) }
        val format = Memory(5).apply { setString(0, "bgr0") }
        val stride = Memory(8).apply { setLong(0, width * 4L) }
        // SW_SIZE, SW_FORMAT, SW_STRIDE, SW_POINTER (mpv/render.h).
        val args = params(17 to size, 18 to format, 19 to stride, 20 to bytes)
        override fun close() { listOf(args, size, format, stride, bytes).forEach { it.close() } }
    }

    @Synchronized private fun deactivate() {
        if (closed) return
        closed = true
        output = null
        if (accelerated) MacGpu.wake(gpu) else signalSoftware()
        if (current.compareAndSet(this, null)) SwingUtilities.invokeLater { panel?.refresh() }
    }

    override fun close() {
        deactivate()
        worker.join()
    }

    companion object {
        val current = AtomicReference<MacVideo?>()
        var panel: MacVideoPanel? = null // EDT only
        // mpv_render_param is a 32-bit enum, alignment padding and a pointer on 64-bit hosts.
        private fun params(vararg values: Pair<Int, Pointer>) = Memory(16L * (values.size + 1)).apply {
            clear()
            values.forEachIndexed { i, (type, data) ->
                setInt(i * 16L, type)
                setPointer(i * 16L + 8, data)
            }
        }
    }
}

internal class MacVideoPanel : Canvas() {
    private var player: MacVideo? = null
    private var direct = false
    private var scale = 1.0
    private var host: Frame? = null
    private val windowState = WindowStateListener { refresh() }

    init {
        background = java.awt.Color.BLACK
        isFocusable = false
        addHierarchyListener { if (it.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) refresh() }
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) = refresh()
            override fun componentMoved(e: ComponentEvent) = place()
        })
        addHierarchyBoundsListener(object : HierarchyBoundsAdapter() {
            override fun ancestorMoved(e: HierarchyEvent) { if (e.changed !== host) place() }
        })
        addPropertyChangeListener("graphicsConfiguration") { refresh() }
        val mouse = object : MouseAdapter() {
            private var wheel = 0.0
            private var lastWheel = 0L
            override fun mouseMoved(e: MouseEvent) = forward(e)
            override fun mouseDragged(e: MouseEvent) = forward(e)
            override fun mousePressed(e: MouseEvent) {
                if (e.button == MouseEvent.BUTTON1) forward(e, true)
            }
            override fun mouseReleased(e: MouseEvent) {
                if (e.button == MouseEvent.BUTTON1) forward(e, false)
            }
            // mpv derives double-clicks from the down/up events and knows if a control is under the pointer.
            override fun mouseWheelMoved(e: MouseWheelEvent) {
                // AWT marks horizontal Mac scrolling with Shift. A trackpad can deliver a
                // dozen tiny deltas per notch. Sending each one changes volume by 4% every time.
                val delta = e.preciseWheelRotation
                if (e.isShiftDown || delta == 0.0 || !delta.isFinite()) return
                if (e.`when` - lastWheel > 250 || wheel * delta < 0) wheel = 0.0
                lastWheel = e.`when`
                wheel += delta.coerceIn(-1.0, 1.0)
                if (kotlin.math.abs(wheel) < 0.999999) return
                val up = wheel < 0
                wheel += if (up) 1.0 else -1.0
                forward(e)
                DesktopVideo.keypress(if (up) "WHEEL_UP" else "WHEEL_DOWN")
            }
        }
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
        addMouseWheelListener(mouse)
    }

    private fun forward(e: MouseEvent, pressed: Boolean? = null) {
        DesktopVideo.mouse((e.x * scale).roundToInt(), (e.y * scale).roundToInt(), pressed)
    }

    override fun addNotify() {
        // SwingPanel gives its wrapper the system panel color, independently of the Canvas.
        parent?.background = background
        super.addNotify()
        MacVideo.panel = this
        host = SwingUtilities.getWindowAncestor(this) as? Frame
        host?.addWindowStateListener(windowState)
        refresh()
    }

    override fun removeNotify() {
        host?.removeWindowStateListener(windowState)
        host = null
        if (MacVideo.panel === this) MacVideo.panel = null
        refresh()
        super.removeNotify()
    }

    private fun place() {
        if (!direct) return
        val window = host ?: return
        val at = SwingUtilities.convertPoint(this, 0, 0, window)
        val inset = window.insets
        player?.place(at.x - inset.left, at.y - inset.top, width, height)
    }

    internal fun refresh() {
        val minimized = (host?.extendedState ?: 0) and Frame.ICONIFIED != 0
        val next = if (isShowing && !minimized && MacVideo.panel === this) MacVideo.current.get() else null
        if (player !== next) {
            player?.let {
                it.resize(0, 0, false)
                if (direct) it.attach(null)
            }
            player = next
            direct = next?.attach(this) == true
            ignoreRepaint = direct
        }
        // Canvas coordinates are in points. mpv and its controls use framebuffer pixels.
        scale = if (direct) graphicsConfiguration?.defaultTransform?.scaleX ?: 1.0 else 1.0
        if (direct) {
            place()
            next?.resize((width * scale).roundToInt(), (height * scale).roundToInt(), direct = true)
        } else next?.resize(width, height, direct = false) { repaint() }
    }

    override fun update(g: Graphics) = paint(g)
    override fun paint(g: Graphics) {
        if (!direct) player?.paint { g.drawImage(it, 0, 0, width, height, null) }
    }
}
