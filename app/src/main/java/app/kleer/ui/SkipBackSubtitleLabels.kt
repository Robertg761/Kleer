package app.kleer.ui

import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import app.kleer.playback.PlaybackController
import app.kleer.player.PanelSwitchRow
import app.kleer.player.usesKleerPlaybackControls

/** Subtitles after skipping back ([app.kleer.playback.SkipBackSubtitles]), named the same in Settings and in the player. */
internal const val SKIP_BACK_SUBTITLES_SETTING = "Subtitles after skipping back"
private const val SKIP_BACK_SUBTITLES_HINT = "Show briefly when subtitles are off"

@Composable
internal fun SkipBackSubtitlesSetting(controller: PlaybackController, on: Boolean, inPlayer: Boolean = false) {
    if (!usesKleerPlaybackControls) return
    fun toggle() {
        val current = controller.state.value.preferences
        controller.updatePreferences(current.copy(subtitlesOnSkipBack = !current.subtitlesOnSkipBack))
    }
    if (inPlayer) PanelSwitchRow(SKIP_BACK_SUBTITLES_SETTING, on, ::toggle, supporting = SKIP_BACK_SUBTITLES_HINT)
    else CinemaListRow(SKIP_BACK_SUBTITLES_SETTING, Modifier.semantics { toggleableState = ToggleableState(on) },
        supporting = SKIP_BACK_SUBTITLES_HINT, icon = KleerIcons.Subtitles, role = Role.Switch,
        trailing = { Switch(on, null) }, onClick = ::toggle)
}
