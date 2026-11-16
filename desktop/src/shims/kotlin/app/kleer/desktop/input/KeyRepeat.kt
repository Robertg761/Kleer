package app.kleer.desktop.input

import java.awt.KeyboardFocusManager
import java.awt.event.KeyEvent
import java.util.WeakHashMap

/**
 * AWT reports auto-repeat only as more KEY_PRESSED events. Android's KeyEvent carries a repeat count and a one-time
 * long-press flag, which the shared TV/keyboard code reads; this tracker derives both for every press it sees.
 */
object KeyRepeat {
    private class Hold(val startedAt: Long) { var count = 0; var longPressSent = false }
    private class Facts(val repeatCount: Int, val longPress: Boolean)
    private const val LONG_PRESS_MS = 500L
    private val holds = HashMap<Int, Hold>()
    private val facts = WeakHashMap<KeyEvent, Facts>()
    @Volatile private var installed = false

    @Synchronized fun install() {
        if (installed) return
        installed = true
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher { event -> record(event); false }
    }

    @Synchronized private fun record(event: KeyEvent) {
        when (event.id) {
            KeyEvent.KEY_PRESSED -> {
                val hold = holds[event.keyCode]
                if (hold == null) { holds[event.keyCode] = Hold(event.`when`); facts[event] = Facts(0, false) }
                else {
                    hold.count++
                    val long = !hold.longPressSent && event.`when` - hold.startedAt >= LONG_PRESS_MS
                    if (long) hold.longPressSent = true
                    facts[event] = Facts(hold.count, long)
                }
            }
            KeyEvent.KEY_RELEASED -> holds.remove(event.keyCode)
        }
    }

    @Synchronized fun repeatCount(native: Any?): Int = (native as? KeyEvent)?.let { facts[it]?.repeatCount } ?: 0
    @Synchronized fun isLongPress(native: Any?): Boolean = (native as? KeyEvent)?.let { facts[it]?.longPress } ?: false
}
