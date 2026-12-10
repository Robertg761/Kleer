package app.kleer.ui

import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.Role
import app.kleer.player.PanelSwitchRow
import app.kleer.playback.PlaybackController

/** The setting's name and what it does, the same in Settings and in the player. */
internal const val CLEARER_VOICES = "Clearer voices"
internal const val CLEARER_VOICES_ON = "Lifts dialogue and evens out loud scenes"

/** Settings > Playback: a switch, Off by default. */
@Composable
internal fun ClearerVoicesSettingRow(on: Boolean, onToggle: () -> Unit) {
    CinemaListRow(CLEARER_VOICES, supporting = if (on) CLEARER_VOICES_ON else "Off · for TV speakers at low volume",
        icon = KleerIcons.Voice, role = Role.Switch, trailing = { Switch(on, null) }, onClick = onToggle)
}

/** The player's Audio & subtitles panel: switched during playback, without restarting the video. */
@Composable
internal fun ClearerVoicesPanelRow(controller: PlaybackController, on: Boolean, passthrough: Boolean) {
    PanelSwitchRow(CLEARER_VOICES, on, {
        val current = controller.state.value.preferences
        controller.updatePreferences(current.copy(options = current.options.copy(clearerVoices = !current.options.clearerVoices)))
    }, icon = KleerIcons.Voice, supporting = when {
        passthrough -> "Not for sound sent undecoded to the TV or receiver"
        on -> CLEARER_VOICES_ON
        else -> null
    })
}
