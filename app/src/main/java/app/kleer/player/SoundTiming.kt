package app.kleer.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.kleer.playback.PlaybackController
import app.kleer.playback.PlaybackState
import app.kleer.playback.SOUND_DELAY_STEP_MS
import app.kleer.ui.CinemaColors
import app.kleer.ui.CinemaStyle
import app.kleer.ui.CinemaText

/** The player's name for the control, in the Audio & subtitles panel and on the strip. */
internal const val SOUND_TIMING = "Sound timing"

/** "In sync", "0.25s later", "0.05s earlier": like the subtitle timing label, without a redundant sign. */
internal fun soundDelayLabel(delayMs: Long): String = when {
    delayMs == 0L -> "In sync"
    else -> String.format(java.util.Locale.ROOT, "%.2fs %s", kotlin.math.abs(delayMs) / 1000.0, if (delayMs > 0) "later" else "earlier")
}

/**
 * Sound timing, as a non-modal strip over the top of the video like subtitle timing, so the faces and voices being
 * matched stay in view. Each press moves the sound by [SOUND_DELAY_STEP_MS].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SoundTimingStrip(controller: PlaybackController, state: PlaybackState, gutter: Dp, onDone: () -> Unit,
    modifier: Modifier = Modifier) {
    val first = remember { FocusRequester() }
    LaunchedEffect(state.soundPassthrough) { try { first.requestFocus() } catch (_: IllegalStateException) {} }
    Column(modifier.fillMaxWidth().background(Color.Black.copy(alpha = .78f)).padding(horizontal = gutter, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CinemaText("$SOUND_TIMING · ${soundDelayLabel(state.soundDelayMs)}",
            Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = CinemaStyle.TitleS)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Undecoded sound cannot be moved: the three buttons are off and Done takes the focus.
            val movable = !state.soundPassthrough
            PlayerPill("Sound earlier", null, { controller.adjustSoundDelay(-SOUND_DELAY_STEP_MS) },
                if (movable) Modifier.focusRequester(first) else Modifier, enabled = movable)
            PlayerPill("Sound later", null, { controller.adjustSoundDelay(SOUND_DELAY_STEP_MS) }, enabled = movable)
            PlayerPill("Reset timing", null, { controller.setSoundDelay(0) }, enabled = movable && state.soundDelayMs != 0L)
            PlayerPill("Done", null, onDone, if (movable) Modifier else Modifier.focusRequester(first), primary = true)
        }
        CinemaText(if (state.soundPassthrough) "This sound goes to the TV or receiver undecoded, so its timing can't be moved here."
            else "Choose Sound later when voices come before the lips move, Sound earlier when they come after.",
            style = CinemaStyle.BodyS, color = CinemaColors.TextSecondary)
    }
}
