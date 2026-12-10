package app.kleer.ui

import app.kleer.playback.ResumeRewind

/** Rewind when resuming ([ResumeRewind]), named the same in Settings and in the player. */
internal const val REWIND_SETTING = "Rewind when resuming"

/**
 * What it really does: a start at a saved place (Resume, Continue watching), or coming back to Kleer after a long
 * pause once the player had been let go. Play on a paused player that is still there carries on where it is.
 */
internal const val REWIND_HINT = "When you resume, or come back to Kleer after a long pause"

/** "Off", "5 seconds". */
internal fun rewindLabel(ms: Long): String = if (ms <= 0) "Off" else skipStepLabel(ms)

/** The player's menu has no page for it: each press moves to the next length. */
internal fun nextRewind(ms: Long): Long = ResumeRewind.CHOICES.let { it[(it.indexOf(ms) + 1) % it.size] }
