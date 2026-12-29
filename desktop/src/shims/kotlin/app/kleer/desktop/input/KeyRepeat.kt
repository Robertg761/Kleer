package app.kleer.desktop.input

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import java.util.WeakHashMap

/**
 * Desktop delivers repeated downs, without an Android repeat count or long-press bit. Record the
 * actual Compose event in the focus root's preview pass. Its nativeKeyEvent is a Compose wrapper, not
 * the java.awt.event.KeyEvent seen by KeyboardFocusManager. All access is on the event thread.
 */
internal object KeyRepeat {
    private class Hold(val start: Long, var count: Int = 0, var longSent: Boolean = false, var lastStep: Long? = null)
    private class Facts(val count: Int, val longPress: Boolean)
    private val held = HashMap<Key, Hold>()
    private val facts = WeakHashMap<Any, Facts>()

    fun record(event: KeyEvent, nowMs: Long = System.nanoTime() / 1_000_000) {
        when (event.type) {
            KeyEventType.KeyDown -> {
                val hold = held.getOrPut(event.key) { Hold(nowMs) }
                val long = !hold.longSent && nowMs - hold.start >= 500
                if (long) hold.longSent = true
                facts[event.nativeKeyEvent] = Facts(hold.count++, long)
            }
            KeyEventType.KeyUp -> held.remove(event.key)
        }
    }

    /** Pace only held directional navigation so focus doesn't outrun lazy rows. Distinct presses
     * and keys already consumed by a text field or player are never throttled. */
    fun allowFocusStep(event: KeyEvent, nowMs: Long = System.nanoTime() / 1_000_000): Boolean {
        val hold = held[event.key] ?: return true
        // A shelf must finish moving into view before a vertical focus search uses its geometry.
        val interval = if (event.key == Key.DirectionDown || event.key == Key.DirectionUp) 190 else 110
        if (hold.lastStep?.let { nowMs - it < interval } == true) return false
        hold.lastStep = nowMs
        return true
    }

    // A key released in a different window won't send its up event to this one.
    fun reset() { held.clear(); facts.clear() }
    fun repeatCount(native: Any?): Int = facts[native]?.count ?: 0
    fun isLongPress(native: Any?): Boolean = facts[native]?.longPress == true
}
