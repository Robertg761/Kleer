package app.kleer.desktop.mpv

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Where mpv draws: the X11 window id of the player screen's video canvas. An engine waits briefly for the screen
 * to show one; without it (KLEER_MPV_WINDOW=separate, or no screen) mpv opens its own window.
 *
 * Also carries the commands mpv's own key bindings send back to Kleer (Back, next episode, full screen).
 */
object DesktopVideo {
    private val surface = MutableStateFlow<Long?>(null)
    private val engines = LinkedHashSet<MpvEngine>()
    private val mutableCommands = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val commands: SharedFlow<String> = mutableCommands
    val separateWindow: Boolean get() = System.getenv("KLEER_MPV_WINDOW") == "separate"

    internal suspend fun awaitSurface(): Long? =
        if (app.kleer.desktop.Platform.mac || separateWindow) null else withTimeoutOrNull(5_000) { surface.filterNotNull().first() }

    /** The canvas became displayable. */
    fun surfaceShown(windowId: Long) { surface.value = windowId }

    /** The canvas is about to be destroyed: every engine drawing into it lets go first (blocking). */
    fun surfaceGone(windowId: Long) {
        if (surface.value == windowId) surface.value = null
        synchronized(engines) { engines.toList() }.forEach { it.dropSurface(windowId) }
        val pending = synchronized(destroys) { destroys.toList().also { destroys.clear() } }
        if (pending.isNotEmpty()) runBlocking { withTimeoutOrNull(3_000) { pending.joinAll() } }
    }

    private val destroys = ArrayList<Job>()
    internal fun destroying(job: Job) {
        synchronized(destroys) { destroys.removeAll { it.isCompleted }; destroys.add(job) }
    }

    internal fun command(name: String) { mutableCommands.tryEmit(name) }
    /** Sends a key to the engine that is drawing (the newest one). */
    fun keypress(name: String) { synchronized(engines) { engines.lastOrNull() }?.keypress(name) }
    internal fun mouse(x: Int, y: Int, click: Boolean = false) {
        synchronized(engines) { engines.lastOrNull() }?.mouse(x, y, click)
    }
    internal fun engineCreated(engine: MpvEngine) = synchronized(engines) { engines.add(engine) }
    internal fun engineReleased(engine: MpvEngine) = synchronized(engines) { engines.remove(engine) }
}
