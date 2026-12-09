package app.kleer.ui

import app.kleer.playback.SubtitleSize
import app.kleer.playback.SubtitleStyle
import app.kleer.playback.TimeDisplay
import app.kleer.playback.VideoFit

/*
 * One name and one list of choices per playback setting, shared by the player's menus and Settings (issue #45),
 * so the same option never reads two ways.
 */

/** Speeds offered in both places; a speed set some other way is shown as well, marked current. */
internal val PlaybackSpeeds = listOf(.5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
/** Skip steps offered in both places. */
internal val SkipSteps = listOf(5_000L, 10_000L, 20_000L, 30_000L, 60_000L)

internal object PlaybackSettingNames {
    const val SPEED = "Playback speed"
    const val SKIP_STEP = "Skip step"
    const val PICTURE = "Picture"
    const val TIME = "Time display"
    const val SUBTITLE_SIZE = "Subtitle size"
    const val SUBTITLE_STYLE = "Subtitle style"
}

/** "1×", "1.25×". */
internal fun speedLabel(speed: Float): String = "${speed.toString().removeSuffix(".0")}×"

/** "30 seconds", "1 minute": whole minutes read as minutes. */
internal fun skipStepLabel(ms: Long): String {
    val seconds = ms / 1000
    return if (seconds >= 60 && seconds % 60 == 0L) (seconds / 60).let { if (it == 1L) "1 minute" else "$it minutes" }
    else if (seconds == 1L) "1 second" else "$seconds seconds"
}

internal fun SubtitleSize.label() = when (this) {
    SubtitleSize.SYSTEM -> "Device default"; SubtitleSize.SMALL -> "Small"; SubtitleSize.MEDIUM -> "Medium"; SubtitleSize.LARGE -> "Large"
}
internal fun SubtitleStyle.label() = when (this) {
    SubtitleStyle.SYSTEM -> "Device default"; SubtitleStyle.OUTLINED -> "Outlined"; SubtitleStyle.HIGH_CONTRAST -> "High contrast"
}
internal fun TimeDisplay.label() = when (this) {
    TimeDisplay.ELAPSED_TOTAL -> "Elapsed and total"; TimeDisplay.REMAINING -> "Time remaining"; TimeDisplay.FINISH_TIME -> "Finish time"
}
internal fun VideoFit.label() = when (this) { VideoFit.FIT -> "Fit"; VideoFit.CROP -> "Crop"; VideoFit.STRETCH -> "Stretch" }
