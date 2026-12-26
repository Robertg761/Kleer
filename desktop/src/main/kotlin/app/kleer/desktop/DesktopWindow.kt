package app.kleer.desktop

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import app.kleer.desktop.mpv.DesktopVideo

/** The Kleer window's full-screen switch, for the player (Main wires it to the window state). */
object DesktopWindow {
    private val state: MutableState<Boolean> = mutableStateOf(false)
    val fullscreen: State<Boolean> get() = state
    internal var apply: (Boolean) -> Unit = {}
    fun setFullscreen(on: Boolean) { state.value = on; apply(on) }
    internal fun reportFullscreen(on: Boolean) {
        state.value = on
        // The embedded player cannot see the native window's state.
        DesktopVideo.windowFullscreen(on)
    }
}
