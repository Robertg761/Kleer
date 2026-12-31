package app.kleer.desktop.mpv

import app.kleer.desktop.Platform
import app.kleer.player.LanguageNames
import java.io.File

/** mpv renders these controls in the video itself, including on platforms with native video windows. */
internal object MpvControls {
    private val resources get() = System.getProperty("compose.application.resources.dir")?.let(::File)

    fun configure(player: Mpv) {
        // On the Mac, mpv would cancel MBTN_LEFT when a slider drag crosses its window-move threshold.
        // Kleer owns the window, so a drag inside the video always belongs to the controls.
        if (Platform.mac) runCatching { player.option("window-dragging", "no") }
        // Keep mpv's own controls as a fallback until Kleer's bundled script has initialized.
        runCatching { player.option("osc", "yes") } // Some system builds omit scripting.
        val fonts = resources?.resolve("osd-fonts")?.takeIf { it.isDirectory } ?: return
        runCatching { player.option("osd-fonts-dir", fonts.absolutePath) } // Older Linux packages
        player.option("osd-font", "Manrope ExtraLight")
        player.option("osd-font-size", "21")
        player.option("osd-align-x", "center")
    }

    fun load(player: Mpv) {
        player.command("keybind", "ESC", "script-message kleer back")
        player.command("keybind", "MBTN_LEFT_DBL", "script-message kleer fullscreen")
        val file = resources?.resolve("kleer_controls.lua")?.takeIf { it.isFile } ?: return
        player.command("load-script", file.absolutePath)
    }

    fun mouse(player: Mpv, x: Int, y: Int, pressed: Boolean? = null) {
        player.command("mouse", x.toString(), y.toString())
        // mpv's controls need separate press and release events, including for drags on the seek bar.
        if (pressed != null) player.command(if (pressed) "keydown" else "keyup", "MBTN_LEFT")
    }

    fun update(player: Mpv, title: String?, subtitle: String?, stepMs: Long, fullscreen: Boolean) {
        // Pass metadata as separate arguments, never as mpv commands or formatted overlay text.
        player.command("script-message-to", "kleer_controls", "kleer-info",
            title.orEmpty().ifBlank { "Kleer" }, subtitle.orEmpty(), (stepMs / 1000).toString(),
            if (fullscreen) "yes" else "no")
    }

    /** Only the label and an opaque click token go to Lua. Kleer owns the action and the seek destination. */
    fun updatePrompt(player: Mpv, label: String?, token: Long) {
        player.command("script-message-to", "kleer_controls", "kleer-prompt", label.orEmpty(), token.toString())
    }

    /** Use the same localized track names as the rest of Kleer, including legacy three-letter codes. */
    fun updateLanguages(player: Mpv, codes: List<String>) {
        val names = codes.distinct().flatMap { code ->
            LanguageNames.languageName(code)?.let { listOf(code, it) }.orEmpty()
        }
        if (names.isNotEmpty()) {
            player.command("script-message-to", "kleer_controls", "kleer-languages", *names.toTypedArray())
        }
    }
}
