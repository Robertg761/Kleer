package app.kleer.desktop.mpv

import java.awt.event.KeyEvent

/** AWT key presses as mpv key names, sent to the playing mpv (its default bindings and OSC menus then apply). */
object MpvKeys {
    private val special = mapOf(
        KeyEvent.VK_SPACE to "SPACE", KeyEvent.VK_ENTER to "ENTER", KeyEvent.VK_TAB to "TAB", KeyEvent.VK_BACK_SPACE to "BS",
        KeyEvent.VK_LEFT to "LEFT", KeyEvent.VK_RIGHT to "RIGHT", KeyEvent.VK_UP to "UP", KeyEvent.VK_DOWN to "DOWN",
        KeyEvent.VK_PAGE_UP to "PGUP", KeyEvent.VK_PAGE_DOWN to "PGDWN", KeyEvent.VK_HOME to "HOME", KeyEvent.VK_END to "END",
        KeyEvent.VK_DELETE to "DEL", KeyEvent.VK_INSERT to "INS", KeyEvent.VK_ESCAPE to "ESC",
        KeyEvent.VK_PAUSE to "PAUSE", KeyEvent.VK_STOP to "STOP",
    ) + (1..12).associate { (KeyEvent.VK_F1 + it - 1) to "F$it" }
    private val modifiersOnly = setOf(KeyEvent.VK_SHIFT, KeyEvent.VK_CONTROL, KeyEvent.VK_ALT, KeyEvent.VK_META, KeyEvent.VK_ALT_GRAPH,
        KeyEvent.VK_CAPS_LOCK, KeyEvent.VK_WINDOWS)

    fun name(event: KeyEvent): String? {
        if (event.keyCode in modifiersOnly) return null
        val prefix = buildString {
            if (event.isControlDown) append("Ctrl+")
            if (event.isAltDown) append("Alt+")
            if (event.isMetaDown) append("Meta+")
        }
        special[event.keyCode]?.let { return prefix + (if (event.isShiftDown) "Shift+" else "") + it }
        val char = event.keyChar
        val key = when {
            char != KeyEvent.CHAR_UNDEFINED && !char.isISOControl() && !event.isControlDown -> char.toString()
            else -> KeyEvent.getKeyText(event.keyCode).takeIf { it.length == 1 }?.lowercase()
                ?.let { if (event.isShiftDown) it.uppercase() else it } ?: return null
        }
        return prefix + when (key) { "#" -> "SHARP"; else -> key }
    }

    fun forward(event: KeyEvent) { name(event)?.let(DesktopVideo::keypress) }
}
