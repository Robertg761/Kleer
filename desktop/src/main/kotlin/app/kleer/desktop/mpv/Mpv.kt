package app.kleer.desktop.mpv

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.DoubleByReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** The libmpv client API calls Kleer uses (mpv/client.h, API 2.x). */
@Suppress("FunctionName")
internal interface LibMpv : Library {
    fun mpv_render_context_create(out: com.sun.jna.ptr.PointerByReference, handle: Pointer, params: Pointer): Int
    fun interface RenderUpdate : com.sun.jna.Callback { fun update(data: Pointer?) }
    fun mpv_render_context_set_update_callback(context: Pointer, callback: RenderUpdate?, data: Pointer?)
    fun mpv_render_context_update(context: Pointer): Long
    fun mpv_render_context_render(context: Pointer, params: Pointer): Int
    fun mpv_render_context_free(context: Pointer)
    fun mpv_create(): Pointer?
    fun mpv_initialize(handle: Pointer): Int
    fun mpv_terminate_destroy(handle: Pointer)
    fun mpv_set_option_string(handle: Pointer, name: String, value: String): Int
    fun mpv_set_property_string(handle: Pointer, name: String, value: String): Int
    fun mpv_get_property_string(handle: Pointer, name: String): Pointer?
    fun mpv_get_property(handle: Pointer, name: String, format: Int, data: Pointer): Int
    fun mpv_command(handle: Pointer, args: Array<String?>): Int
    fun mpv_observe_property(handle: Pointer, userdata: Long, name: String, format: Int): Int
    fun mpv_wait_event(handle: Pointer, timeout: Double): Pointer
    fun mpv_wakeup(handle: Pointer)
    fun mpv_free(data: Pointer)
    fun mpv_error_string(error: Int): String

    companion object {
        /**
         * RTLD_NOW | RTLD_LOCAL: JNA's default (RTLD_GLOBAL) would publish libmpv's dependencies, the system OpenSSL
         * among them, and libtorrent4j's lazily bound calls into its own static OpenSSL then resolve to the system
         * copy and crash (SSL_CTX_callback_ctrl) on the first HTTPS web seed.
         */
        val instance: LibMpv by lazy {
            // Windows: libmpv-2.dll ships in the app's resources (jna.library.path, set in Main). Linux: the system's.
            if (app.kleer.desktop.Platform.windows) Native.load("libmpv-2", LibMpv::class.java)
            else if (app.kleer.desktop.Platform.mac) Native.load("mpv.2", LibMpv::class.java)
            else Native.load("mpv", LibMpv::class.java, mapOf(Library.OPTION_OPEN_FLAGS to 2))
        }
        const val FORMAT_NONE = 0
        const val FORMAT_STRING = 1
        const val FORMAT_FLAG = 3
        const val FORMAT_DOUBLE = 5
        const val EVENT_NONE = 0
        const val EVENT_SHUTDOWN = 1
        const val EVENT_START_FILE = 6
        const val EVENT_END_FILE = 7
        const val EVENT_FILE_LOADED = 8
        const val EVENT_CLIENT_MESSAGE = 16
        const val EVENT_VIDEO_RECONFIG = 17
        const val EVENT_PLAYBACK_RESTART = 21
        const val EVENT_PROPERTY_CHANGE = 22
        const val END_EOF = 0
        const val END_STOP = 2
        const val END_QUIT = 3
        const val END_ERROR = 4
    }
}

/**
 * One mpv instance. Calls are thread-safe (libmpv's guarantee). [listen] runs the event loop on its own thread, and
 * that thread is also the one that frees the instance: libmpv forbids mpv_terminate_destroy while another thread
 * waits on the same handle, so [destroy] asks mpv to quit and waits for the loop to finish it.
 */
internal class Mpv private constructor(private val handle: Pointer) {
    private val api = LibMpv.instance
    /** No more calls into mpv: set when destruction starts. */
    @Volatile private var destroyed = false
    private var listening = false
    private val finished = CountDownLatch(1)
    // Let ordinary mpv calls run concurrently. A subtitle download can block, so quit must be able
    // to interrupt it. Only final destruction needs exclusive access to the native handle.
    private val lifetime = ReentrantReadWriteLock()
    private inline fun <T> withPlayer(ifClosed: T, call: () -> T): T =
        if (destroyed) ifClosed else lifetime.read { if (destroyed) ifClosed else call() }

    sealed interface Event {
        data object Shutdown : Event
        data object StartFile : Event
        data object FileLoaded : Event
        data object VideoReconfig : Event
        data object PlaybackRestart : Event
        class EndFile(val reason: Int, val error: Int) : Event
        class Property(val name: String, val value: Any?) : Event
        class ClientMessage(val args: List<String>) : Event
    }

    fun option(name: String, value: String) = check(api.mpv_set_option_string(handle, name, value), "option $name")
    private var renderer: MacVideo? = null
    fun initialize(renderVideo: Boolean = app.kleer.desktop.Platform.mac, preferGpu: Boolean = app.kleer.desktop.Platform.mac) {
        try {
            check(api.mpv_initialize(handle), "initialize")
            if (renderVideo) renderer = MacVideo(handle, preferGpu)
        } catch (error: Throwable) {
            destroy()
            throw error
        }
    }
    fun activateVideo() { renderer?.activate() }
    val accelerated get() = renderer?.accelerated == true

    fun set(name: String, value: String): Boolean = withPlayer(false) {
        api.mpv_set_property_string(handle, name, value) >= 0
    }
    fun get(name: String): String? = withPlayer(null) {
        val pointer = api.mpv_get_property_string(handle, name) ?: return@withPlayer null
        try { pointer.getString(0, "UTF-8") } finally { api.mpv_free(pointer) }
    }
    fun double(name: String): Double? = withPlayer(null) {
        val value = DoubleByReference()
        if (api.mpv_get_property(handle, name, LibMpv.FORMAT_DOUBLE, value.pointer) >= 0) value.value else null
    }
    fun command(vararg args: String): Boolean = withPlayer(false) { api.mpv_command(handle, arrayOf(*args, null)) >= 0 }
    fun observe(name: String, format: Int) = withPlayer(Unit) { api.mpv_observe_property(handle, 0, name, format); Unit }

    /** Delivers every event to [onEvent] on a dedicated thread and releases the handle before Shutdown. */
    fun listen(onEvent: (Event) -> Unit) {
        synchronized(this) { check(!listening && !destroyed); listening = true }
        Thread({
            try {
                while (true) {
                    val event = next() ?: continue
                    if (event == Event.Shutdown) break
                    onEvent(event)
                }
            } finally { terminate() }
            onEvent(Event.Shutdown)
        }, "kleer-mpv-events").apply { isDaemon = true }.start()
    }

    /** Blocks until the next event (null for events Kleer ignores, as [Event] is narrower). */
    private fun next(timeoutSeconds: Double = -1.0): Event? {
        val event = api.mpv_wait_event(handle, timeoutSeconds)
        val data = event.getPointer(16)
        return when (event.getInt(0)) {
            LibMpv.EVENT_SHUTDOWN -> Event.Shutdown
            LibMpv.EVENT_START_FILE -> Event.StartFile
            LibMpv.EVENT_FILE_LOADED -> Event.FileLoaded
            LibMpv.EVENT_VIDEO_RECONFIG -> Event.VideoReconfig
            LibMpv.EVENT_PLAYBACK_RESTART -> Event.PlaybackRestart
            LibMpv.EVENT_END_FILE -> Event.EndFile(data.getInt(0), data.getInt(4))
            LibMpv.EVENT_CLIENT_MESSAGE -> {
                val count = data.getInt(0)
                Event.ClientMessage(if (count <= 0) emptyList() else data.getPointer(8).getPointerArray(0, count).map { it.getString(0, "UTF-8") })
            }
            LibMpv.EVENT_PROPERTY_CHANGE -> {
                val name = data.getPointer(0).getString(0, "UTF-8")
                val value = data.getPointer(16)
                Event.Property(name, if (value == null) null else when (data.getInt(8)) {
                    LibMpv.FORMAT_FLAG -> value.getInt(0) != 0
                    LibMpv.FORMAT_DOUBLE -> value.getDouble(0)
                    LibMpv.FORMAT_STRING -> value.getPointer(0)?.getString(0, "UTF-8")
                    else -> null
                })
            }
            else -> null
        }
    }

    /** Stops playback and frees the instance; blocks until mpv has let go of the video window (at most 5 s). */
    fun destroy() {
        val terminateHere = lifetime.read {
            val loop = synchronized(this) {
                if (destroyed) return@read false
                destroyed = true
                listening
            }
            if (loop) api.mpv_command(handle, arrayOf("quit", null))
            !loop
        }
        if (terminateHere) terminate() else finished.await(5, TimeUnit.SECONDS)
    }

    private fun terminate() {
        destroyed = true
        try {
            lifetime.write {
                renderer?.close()
                api.mpv_terminate_destroy(handle)
            }
            X11Errors.restoreAwtHandler()
        } finally { finished.countDown() }
    }

    private fun check(result: Int, what: String) { if (result < 0) throw MpvException("$what: ${api.mpv_error_string(result)}") }

    companion object {
        fun create(): Mpv {
            // libmpv requires the C numeric locale on POSIX; the JVM may have set another one.
            if (!app.kleer.desktop.Platform.windows) runCatching { CLib.setlocale(if (app.kleer.desktop.Platform.mac) 4 else CLib.LC_NUMERIC, "C") }
            return Mpv(LibMpv.instance.mpv_create() ?: throw MpvException("mpv_create failed"))
        }
        fun available(): Boolean = try { LibMpv.instance; true } catch (_: Throwable) { false }

        /**
         * Before loadfile mpv accepts even missing lavfi filters, then fails to open audio. Exercise
         * the graph once on a private in-memory PCM clip with no device or window, off the UI thread.
         */
        fun supportsAudioFilter(filter: String): Boolean {
            val probe = try { create() } catch (_: MpvException) { return false }
            try {
                probe.option("config", "no")
                probe.option("load-scripts", "no")
                probe.option("vo", "null")
                probe.option("ao", "null")
                probe.option("pause", "yes")
                // A very short clip can drain the null device before PlaybackRestart is handled.
                // Keep the output open long enough to inspect it, even on older system mpv builds.
                probe.option("keep-open", "yes")
                probe.option("demuxer", "rawaudio")
                probe.option("demuxer-rawaudio-rate", "16000")
                probe.option("af", filter)
                probe.initialize(renderVideo = false)
                if (!probe.command("loadfile", "memory://" + "0".repeat(16_384))) return false
                val deadline = System.nanoTime() + 2_000_000_000L
                while (System.nanoTime() < deadline) {
                    when (probe.next(0.1)) {
                        Event.PlaybackRestart -> return probe.get("audio-out-params/format") != null
                        is Event.EndFile, Event.Shutdown -> return false
                        else -> Unit
                    }
                }
                return false
            } catch (_: MpvException) {
                return false
            } finally { probe.destroy() }
        }
    }
}

internal class MpvException(message: String) : RuntimeException(message)

@Suppress("FunctionName")
private interface CLib : Library {
    fun setlocale(category: Int, locale: String): Pointer?
    companion object : CLib by Native.load("c", CLib::class.java) { const val LC_NUMERIC = 1 }
}

/**
 * mpv's X11 output sets the process-wide Xlib error handler and resets it to Xlib's default when it shuts down. The
 * default handler exits the process on any X error, so a harmless BadWindow in AWT afterwards would end Kleer.
 * AWT's own handler (which logs and carries on) goes back in after every mpv instance.
 */
internal object X11Errors {
    private val install: java.lang.reflect.Method? by lazy {
        runCatching { Class.forName("sun.awt.X11.XlibWrapper").getDeclaredMethod("SetToolkitErrorHandler").apply { isAccessible = true } }.getOrNull()
    }
    fun restoreAwtHandler() { if (app.kleer.desktop.Platform.linux) runCatching { install?.invoke(null) } }
}
