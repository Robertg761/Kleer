package app.kleer.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.kleer.core.*
import app.kleer.playback.PlaybackState
import app.kleer.player.PlaybackSettingsState

/** What the banner stack currently has to say. Immutable so the stack can keep drawing it while it leaves. */
@Immutable private data class Warnings(
    val settingsRead: Boolean, val settingsSave: Boolean, val profile: Boolean, val library: Boolean,
    val progress: Boolean, val canRetryProgress: Boolean, val other: Boolean, val libraryAction: String?) {
    val any: Boolean get() = settingsRead || settingsSave || profile || library || progress || other || libraryAction != null
}

/**
 * Owned by the shell, so late native writes remain visible after leaving the player or addon pane.
 * Each failure is a compact [InlineBanner] with its retry; the stack expands and collapses smoothly and keeps
 * announcing each new failure through its own banner.
 */
@Composable internal fun PersistenceWarnings(errors: List<CoreError>, playback: PlaybackState,
    retryProfile: () -> Unit, retryLibrary: () -> Unit, retryProgress: () -> Unit,
    playbackSettings: PlaybackSettingsState = PlaybackSettingsState(),
    retrySettingsRead: () -> Unit = {},
    retrySettingsSave: () -> Unit = {},
    modifier: Modifier = Modifier) {
    val storage = errors.filter { it.operation == CoreOperation.STORAGE }
    val profile = storage.any { it.requestKey == "runtime-profile" || it.requestKey == "addon-preferences" }
    val library = storage.any { it.requestKey == "runtime-library" }
    val other = storage.any { it.requestKey !in setOf("runtime-profile", "addon-preferences", "runtime-library", "command") } ||
        (!profile && !library && storage.any { it.requestKey == "command" } && playback.progressFailure == null)
    val libraryAction = errors.firstOrNull { it.operation == CoreOperation.LIBRARY }
    var libraryActionDismissed by remember(libraryAction) { mutableStateOf(false) }
    val current = Warnings(
        settingsRead = playbackSettings.readFailure != null, settingsSave = playbackSettings.saveFailure != null,
        profile = profile, library = library, progress = playback.progressFailure != null && !library,
        canRetryProgress = playback.canRetryProgress, other = other,
        libraryAction = if (libraryActionDismissed) null else libraryAction?.message)
    val visible = current.any
    // While the stack leaves, keep drawing what it last said.
    val shown = rememberHeld(current.takeIf { visible }) ?: current
    val motion = LocalMotion.current
    AnimatedVisibility(visible, modifier,
        enter = expandVertically(motion.spring(spring(Spring.DampingRatioNoBouncy, Spring.StiffnessMediumLow))) + fadeIn(motion.tween(Motion.Medium)),
        exit = shrinkVertically(motion.tween(Motion.Short, easing = Motion.Accelerate)) + fadeOut(motion.tween(Motion.Short))) {
        // Each InlineBanner announces itself; a live region around the stack would read the whole stack again.
        Column(Modifier.fillMaxWidth().heightIn(max = 240.dp)
            .verticalScroll(rememberScrollState()).animateContentSize().padding(horizontal = cinemaMetrics().gutter, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (shown.settingsRead) InlineBanner("Playback settings could not be loaded.", tone = FeedbackTone.Warning) {
                CinemaButton("Retry loading settings", retrySettingsRead, size = ButtonSize.Compact)
            }
            if (shown.settingsSave) InlineBanner("Playback settings could not be saved.", tone = FeedbackTone.Warning) {
                CinemaButton("Retry saving settings", retrySettingsSave, size = ButtonSize.Compact)
            }
            if (shown.profile) InlineBanner("Addon changes could not be saved.", tone = FeedbackTone.Warning) {
                CinemaButton("Retry saving addons", retryProfile, size = ButtonSize.Compact)
            }
            if (shown.library) InlineBanner("Library and playback history could not be saved.", tone = FeedbackTone.Warning) {
                CinemaButton("Retry saving library", retryLibrary, size = ButtonSize.Compact)
            }
            if (shown.progress) InlineBanner("Playback history could not be saved.", tone = FeedbackTone.Warning) {
                if (shown.canRetryProgress) CinemaButton("Retry saving progress", retryProgress, size = ButtonSize.Compact)
            }
            if (shown.other) InlineBanner("Private storage is unavailable. Changes may not survive a restart.", tone = FeedbackTone.Warning)
            shown.libraryAction?.let { message ->
                InlineBanner("Library change failed. $message Try the library action again.", tone = FeedbackTone.Error) {
                    CinemaButton("Dismiss library error", { libraryActionDismissed = true }, size = ButtonSize.Compact)
                }
            }
        }
    }
}
