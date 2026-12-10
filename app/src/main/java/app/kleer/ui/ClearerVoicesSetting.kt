package app.kleer.ui

import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.semantics.Role
import app.kleer.player.PanelRow
import app.kleer.player.PanelSwitchRow
import app.kleer.playback.clearerVoicesCanProcess
import app.kleer.playback.PlaybackController

/** The setting's name and what it does, the same in Settings and in the player. */
internal const val CLEARER_VOICES = "Clearer voices"
internal const val CLEARER_VOICES_ON = "Lifts dialogue and evens out loud scenes"
internal const val CLEARER_VOICES_UNAVAILABLE = "Not available for this sound"
/** What the viewer gives up: the feature is for TV speakers, so it mixes surround down to stereo. */
internal const val CLEARER_VOICES_STEREO = "For TV speakers. Surround sound plays as stereo."

/** Settings > Playback: a switch, Off by default. */
@Composable
internal fun ClearerVoicesSettingRow(on: Boolean, onToggle: () -> Unit) {
    CinemaListRow(CLEARER_VOICES, supporting = if (on) "$CLEARER_VOICES_ON. $CLEARER_VOICES_STEREO"
        else "Off · $CLEARER_VOICES_STEREO",
        icon = KleerIcons.Voice, role = Role.Switch, trailing = { Switch(on, null) }, onClick = onToggle)
}

/** The player's Audio & subtitles panel: switched during playback, without restarting the video. */
@Composable
internal fun ClearerVoicesPanelRow(controller: PlaybackController, on: Boolean, passthrough: Boolean) {
    val audio = controller.state.collectAsState().value.audio
    // Sound it cannot process (undecoded, or more than 8 channels) gets no switch that would look on and do nothing.
    if (passthrough || !clearerVoicesCanProcess(audio.firstOrNull { it.selected }?.channels ?: 0)) {
        PanelRow(CLEARER_VOICES, {}, icon = KleerIcons.Voice, enabled = false, supporting = CLEARER_VOICES_UNAVAILABLE)
        return
    }
    PanelSwitchRow(CLEARER_VOICES, on, {
        val current = controller.state.value.preferences
        controller.updatePreferences(current.copy(options = current.options.copy(clearerVoices = !current.options.clearerVoices)))
    }, icon = KleerIcons.Voice, supporting = when {
        on -> "$CLEARER_VOICES_ON. $CLEARER_VOICES_STEREO"
        else -> CLEARER_VOICES_STEREO
    })
}
