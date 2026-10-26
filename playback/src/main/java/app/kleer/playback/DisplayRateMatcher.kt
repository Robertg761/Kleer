package app.kleer.playback

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.provider.Settings
import android.view.Display
import android.view.View
import android.view.Window
import kotlin.math.abs
import kotlin.math.max

/** One output mode of a display. */
internal data class DisplayModeSpec(val id: Int, val width: Int, val height: Int, val refreshRate: Float)

/**
 * The display mode that shows [contentFps] without uneven frame repetition, or null to keep [current]. A current mode
 * that is already an exact multiple (25 on 50 Hz) is kept: every frame repeats evenly and a switch only blanks HDMI.
 * Otherwise the mode of the current resolution with the smallest exact multiple wins; 23.976 is not 24.
 */
internal fun matchingDisplayMode(current: DisplayModeSpec, modes: List<DisplayModeSpec>, contentFps: Float): Int? {
    if (!contentFps.isFinite() || contentFps < 10f) return null
    fun multiple(mode: DisplayModeSpec): Int? = (1..5).firstOrNull { k ->
        abs(mode.refreshRate - contentFps * k) <= k * max(.01f, contentFps * .0002f)
    }
    if (multiple(current) != null) return null
    return modes.filter { it.width == current.width && it.height == current.height }
        .mapNotNull { mode -> multiple(mode)?.let { mode to it } }
        .minByOrNull { (_, k) -> k }?.first?.id
}

/**
 * Switches the display to the content's frame rate through the window's preferred mode and gives it back on [restore].
 * Media3's own Surface frame-rate request only switches seamlessly, and an HDMI rate change never is, so on a TV
 * film stays at 60 Hz with 3:2 judder without this. Android TV's "Match content frame rate: Never" is honoured.
 */
internal class DisplayRateMatcher {
    private var window: Window? = null

    fun match(view: View?, contentFps: Float) {
        val display = view?.display ?: return
        val target = view.context.activity()?.window ?: return
        if (!systemAllowsSwitching(view.context)) return
        val id = matchingDisplayMode(display.mode.spec(), display.supportedModes.map { it.spec() }, contentFps) ?: return
        if (window !== target) restore()
        target.attributes = target.attributes.apply { preferredDisplayModeId = id }
        window = target
    }

    fun restore() {
        val requested = window ?: return
        window = null
        requested.attributes = requested.attributes.apply { preferredDisplayModeId = 0 }
    }

    private fun Display.Mode.spec() = DisplayModeSpec(modeId, physicalWidth, physicalHeight, refreshRate)

    private tailrec fun Context.activity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.activity()
        else -> null
    }

    /** Android TV's setting (0 never, 1 seamless only, 2 always); unreadable means allowed. */
    private fun systemAllowsSwitching(context: Context): Boolean =
        runCatching { Settings.Secure.getInt(context.contentResolver, "match_content_frame_rate", 2) != 0 }.getOrDefault(true)
}
