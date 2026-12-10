package app.kleer.ui

import app.kleer.playback.IntroSkipMode

/** The intros and recaps setting, named the same in Settings and in the player. */
internal const val INTROS_SETTING = "Intros and recaps"

internal fun IntroSkipMode.label() = when (this) {
    IntroSkipMode.OFF -> "Off"
    IntroSkipMode.BUTTON -> "Show a Skip button"
    IntroSkipMode.AUTOMATIC -> "Skip by themselves"
}

/** The player's menu has no page for it: each press moves to the next choice. */
internal fun IntroSkipMode.next() = IntroSkipMode.entries[(ordinal + 1) % IntroSkipMode.entries.size]
