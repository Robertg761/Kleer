package app.kleer.ui

import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import app.kleer.player.PanelRow
import app.kleer.player.PanelSwitchRow
import app.kleer.player.usesKleerPlaybackControls
import app.kleer.playback.clearerVoicesCanProcess
import app.kleer.playback.PlaybackController

/** Explain the effect and the stereo trade-off before the viewer switches it on. */
internal const val LOUDNESS_EQUALIZATION = "Loudness equalization"
private const val LOUDNESS_HINT = "Softens loud scenes and lifts dialogue. Surround plays in stereo."

/** Settings > Playback: a switch, Off by default. */
@Composable
internal fun ClearerVoicesSettingRow(on: Boolean, onToggle: () -> Unit) {
    CinemaListRow(LOUDNESS_EQUALIZATION, Modifier.semantics { toggleableState = ToggleableState(on) },
        supporting = if (usesKleerPlaybackControls) LOUDNESS_HINT else "$LOUDNESS_HINT Press Ctrl+L during playback.",
        icon = KleerIcons.Equalizer, role = Role.Switch,
        trailing = { Switch(on, null) }, onClick = onToggle)
}

/** The desktop shortcut and both switches change the same saved preference. */
internal fun PlaybackController.toggleLoudnessEqualization() {
    val current = state.value.preferences
    updatePreferences(current.copy(options = current.options.copy(clearerVoices = !current.options.clearerVoices)))
}

/** The player's Audio & subtitles panel: switched during playback, without restarting the video. */
@Composable
internal fun ClearerVoicesPanelRow(controller: PlaybackController, on: Boolean, passthrough: Boolean) {
    val audio = controller.state.collectAsState().value.audio
    // Keep the saved choice, but never show a checked switch while this track bypasses the effect.
    if (passthrough || !clearerVoicesCanProcess(audio.firstOrNull { it.selected }?.channels ?: 0)) {
        PanelRow(LOUDNESS_EQUALIZATION, {}, enabled = false, opens = false,
            supporting = if (passthrough) "Unavailable with audio passthrough." else "Unavailable for this audio format.")
        return
    }
    PanelSwitchRow(LOUDNESS_EQUALIZATION, on, controller::toggleLoudnessEqualization, supporting = LOUDNESS_HINT)
}
