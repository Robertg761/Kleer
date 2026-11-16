package androidx.activity.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState

/**
 * Android's system Back for the desktop. Like OnBackPressedDispatcher, the most recently registered enabled handler
 * wins; the window sends Escape, the mouse Back button and Alt+Left here (see BackDispatcher.dispatch).
 */
object BackDispatcher {
    class Entry(var enabled: Boolean, var onBack: () -> Unit)
    private val entries = ArrayList<Entry>()
    @Synchronized internal fun add(entry: Entry) { entries.add(entry) }
    @Synchronized internal fun remove(entry: Entry) { entries.remove(entry) }
    /** True when a handler took the Back. */
    fun dispatch(): Boolean {
        val handler = synchronized(this) { entries.lastOrNull { it.enabled } } ?: return false
        handler.onBack()
        return true
    }
}

@Composable fun BackHandler(enabled: Boolean = true, onBack: () -> Unit) {
    val current by rememberUpdatedState(onBack)
    val entry = remember { BackDispatcher.Entry(enabled) { current() } }
    SideEffect { entry.enabled = enabled }
    DisposableEffect(entry) {
        BackDispatcher.add(entry)
        onDispose { BackDispatcher.remove(entry) }
    }
}

private operator fun <T> androidx.compose.runtime.State<T>.getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>): T = value
