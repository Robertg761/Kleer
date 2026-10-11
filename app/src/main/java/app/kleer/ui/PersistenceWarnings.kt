package app.kleer.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.kleer.core.*
import app.kleer.playback.PlaybackState
import app.kleer.player.PlaybackSettingsState

/** Owned by the shell, so late native writes remain visible after leaving the player or addon pane. */
@Composable internal fun PersistenceWarnings(errors: List<CoreError>, playback: PlaybackState,
    retryProfile: () -> Unit, retryLibrary: () -> Unit, retryProgress: () -> Unit,
    playbackSettings: PlaybackSettingsState = PlaybackSettingsState(),
    retrySettingsRead: () -> Unit = {},
    retrySettingsSave: () -> Unit = {}) {
    val storage = errors.filter { it.operation == CoreOperation.STORAGE }
    val profile = storage.any { it.requestKey == "runtime-profile" || it.requestKey == "addon-preferences" }
    val library = storage.any { it.requestKey == "runtime-library" }
    val other = storage.any { it.requestKey !in setOf("runtime-profile", "addon-preferences", "runtime-library", "command") } ||
        (!profile && !library && storage.any { it.requestKey == "command" } && playback.progressFailure == null)
    val libraryAction = errors.firstOrNull { it.operation == CoreOperation.LIBRARY }
    var libraryActionDismissed by remember(libraryAction) { mutableStateOf(false) }
    if (!profile && !library && !other && playback.progressFailure == null && (libraryAction == null || libraryActionDismissed) &&
        playbackSettings.readFailure == null && playbackSettings.saveFailure == null) return
    Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }.background(CinemaSurface).heightIn(max = 240.dp).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (playbackSettings.readFailure != null) {
            CinemaText("Playback settings could not be loaded.")
            CinemaAction("Retry loading settings", onClick = retrySettingsRead)
        }
        if (playbackSettings.saveFailure != null) {
            CinemaText("Playback settings could not be saved.")
            CinemaAction("Retry saving settings", onClick = retrySettingsSave)
        }
        if (profile) {
            CinemaText("Addon changes could not be saved.")
            CinemaAction("Retry saving addons", onClick = retryProfile)
        }
        if (library) {
            CinemaText("Library and playback history could not be saved.")
            CinemaAction("Retry saving library", onClick = retryLibrary)
        }
        if (playback.progressFailure != null && !library) {
            CinemaText("Playback history could not be saved.")
            if (playback.canRetryProgress) CinemaAction("Retry saving progress", onClick = retryProgress)
        }
        if (other) CinemaText("Private storage is unavailable. Changes may not survive a restart.")
        if (!libraryActionDismissed) libraryAction?.let {
            CinemaText("Library change failed. ${it.message} Try the library action again.")
            CinemaAction("Dismiss library error") { libraryActionDismissed = true }
        }
    }
}
