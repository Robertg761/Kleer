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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.runtime.*
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.Alignment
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

/** One thing that could not be saved, with its retry when there is one. */
private class WarningLine(val key: String, val message: String, val retryLabel: String? = null, val retry: (() -> Unit)? = null)

/**
 * Owned by the shell, so late native writes remain visible after leaving the player or addon pane.
 * Every save failure shares one compact [InlineBanner]: a single failure says what failed and offers its retry; several
 * say how many, with Retry all and Details (each failure and its own retry). Dismiss hides what the banner shows for
 * the rest of the session (the shell lives as long as the app); a different failure shows the banner again. A failed
 * library action keeps its own error banner. The stack expands and collapses smoothly.
 */
@Composable internal fun PersistenceWarnings(errors: List<CoreError>, playback: PlaybackState,
    retryProfile: () -> Unit, retryLibrary: () -> Unit, retryProgress: () -> Unit,
    playbackSettings: PlaybackSettingsState = PlaybackSettingsState(),
    retrySettingsRead: () -> Unit = {},
    retrySettingsSave: () -> Unit = {},
    /** Told whether the warnings are showing, so a shell that overlays them can still route the remote to them. */
    onShown: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier) {
    val storage = errors.filter { it.operation == CoreOperation.STORAGE }
    val profile = storage.any { it.requestKey == "runtime-profile" || it.requestKey == "addon-preferences" }
    val library = storage.any { it.requestKey == "runtime-library" }
    val other = storage.any { it.requestKey !in setOf("runtime-profile", "addon-preferences", "runtime-library", "command") } ||
        (!profile && !library && storage.any { it.requestKey == "command" } && playback.progressFailure == null)
    val libraryAction = errors.firstOrNull { it.operation == CoreOperation.LIBRARY }
    var libraryActionDismissed by remember(libraryAction) { mutableStateOf(false) }
    var dismissed by remember { mutableStateOf(emptySet<String>()) }
    fun shows(key: String, failing: Boolean) = failing && key !in dismissed
    val current = Warnings(
        settingsRead = shows("settings-read", playbackSettings.readFailure != null),
        settingsSave = shows("settings-save", playbackSettings.saveFailure != null),
        profile = shows("profile", profile), library = shows("library", library),
        progress = shows("progress", playback.progressFailure != null && !library),
        canRetryProgress = playback.canRetryProgress, other = shows("other", other),
        libraryAction = if (libraryActionDismissed) null else libraryAction?.message)
    val visible = current.any
    val shownNow by rememberUpdatedState(onShown)
    LaunchedEffect(visible) { shownNow(visible) }
    // While the stack leaves, keep drawing what it last said.
    val shown = rememberHeld(current.takeIf { visible }) ?: current
    val lines = buildList {
        if (shown.settingsRead) add(WarningLine("settings-read", "Playback settings could not be loaded.", "Retry loading settings", retrySettingsRead))
        if (shown.settingsSave) add(WarningLine("settings-save", "Playback settings could not be saved.", "Retry saving settings", retrySettingsSave))
        if (shown.profile) add(WarningLine("profile", "Addon changes could not be saved.", "Retry saving addons", retryProfile))
        if (shown.library) add(WarningLine("library", "Library and playback history could not be saved.", "Retry saving library", retryLibrary))
        if (shown.progress) add(if (shown.canRetryProgress) WarningLine("progress", "Playback history could not be saved.", "Retry saving progress", retryProgress)
            else WarningLine("progress", "Playback history could not be saved."))
        if (shown.other) add(WarningLine("other", "Private storage is unavailable. Changes may not survive a restart."))
    }
    var details by remember { mutableStateOf(false) }
    if (lines.size < 2 && details) details = false
    val motion = LocalMotion.current
    // TV: when the warnings clear or are dismissed under the remote, focus goes back to the control it came from.
    // It used to fall to the rail. The warning's own buttons stay off the trail so that "back" never means them.
    val trail = LocalFocusTrail.current
    var inside by remember { mutableStateOf(false) }
    LaunchedEffect(visible) { if (!visible && inside) trail?.restore() }
    AnimatedVisibility(visible, modifier.onFocusChanged { inside = it.hasFocus },
        enter = expandVertically(motion.spring(spring(Spring.DampingRatioNoBouncy, Spring.StiffnessMediumLow))) + fadeIn(motion.tween(Motion.Medium)),
        exit = shrinkVertically(motion.tween(Motion.Short, easing = Motion.Accelerate)) + fadeOut(motion.tween(Motion.Short))) {
        // Each InlineBanner announces itself; a live region around the stack would read the whole stack again.
        CompositionLocalProvider(LocalFocusTrail provides null) { Column(Modifier.fillMaxWidth().heightIn(max = 240.dp)
            .verticalScroll(rememberScrollState()).animateContentSize().padding(horizontal = cinemaMetrics().gutter, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val dismiss: @Composable () -> Unit = {
                CinemaIconButton(Icons.Default.Close, "Dismiss warning", { dismissed = dismissed + lines.map { it.key }; details = false },
                    variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
            }
            lines.singleOrNull()?.let { line ->
                InlineBanner(line.message, tone = FeedbackTone.Warning, dismiss = dismiss) {
                    if (line.retry != null) CinemaButton(line.retryLabel.orEmpty(), line.retry, size = ButtonSize.Compact)
                }
            }
            if (lines.size > 1) {
                val retries = lines.mapNotNull { it.retry }
                InlineBanner("${lines.size} problems saving your changes.", tone = FeedbackTone.Warning, dismiss = dismiss) {
                    if (retries.isNotEmpty()) CinemaButton("Retry all", { retries.forEach { it() } }, size = ButtonSize.Compact)
                    CinemaButton(if (details) "Hide details" else "Details", { details = !details }, variant = ButtonVariant.Ghost,
                        size = ButtonSize.Compact)
                }
                if (details) Column(Modifier.padding(start = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    lines.forEach { line ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            CinemaText(line.message, Modifier.weight(1f, fill = false), style = CinemaStyle.BodyS, color = CinemaColors.TextSecondary)
                            if (line.retry != null) CinemaButton(line.retryLabel.orEmpty(), line.retry, variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
                        }
                    }
                }
            }
            shown.libraryAction?.let { message ->
                InlineBanner("Library change failed. $message Try the library action again.", tone = FeedbackTone.Error) {
                    CinemaButton("Dismiss library error", { libraryActionDismissed = true }, size = ButtonSize.Compact)
                }
            }
        } }
    }
}
