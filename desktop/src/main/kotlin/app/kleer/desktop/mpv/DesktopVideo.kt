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
 * The embedded video surface uses a native window on Linux and Windows and libmpv's render API on macOS.
 * Without a native surface on Linux or Windows, mpv opens its own window.
 *
 * Carries player commands back to Kleer, including fullscreen and loudness equalization.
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
    /** Send window changes and input to the engine that is drawing (the newest one). */
    private fun active() = synchronized(engines) { engines.lastOrNull() }
    fun keypress(name: String) { active()?.keypress(name) }
    internal fun showPrompt(label: String, onClick: (Long) -> Unit) = active()?.showPrompt(label, onClick)
    internal fun notice(label: String) { active()?.notice(label) }
    internal fun mouse(x: Int, y: Int, pressed: Boolean? = null) { active()?.mouse(x, y, pressed) }
    internal fun windowFullscreen(on: Boolean) { active()?.windowFullscreen(on) }
    internal fun engineCreated(engine: MpvEngine) = synchronized(engines) { engines.add(engine) }
    internal fun engineReleased(engine: MpvEngine) = synchronized(engines) { engines.remove(engine) }
}
