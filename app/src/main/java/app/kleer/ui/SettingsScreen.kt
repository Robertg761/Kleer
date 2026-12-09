package app.kleer.ui

import android.content.pm.ApplicationInfo
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Switch
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.focus.onFocusChanged
import kotlinx.coroutines.delay
import app.kleer.playback.PlaybackController
import app.kleer.playback.PlaybackPreferences
import app.kleer.playback.SubtitleSize
import app.kleer.playback.SubtitleStyle
import app.kleer.playback.TimeDisplay
import app.kleer.playback.VideoFit
import app.kleer.update.AppUpdater
import app.kleer.update.UpdatePhase

private val SeekSteps = listOf(5_000L, 10_000L, 20_000L, 30_000L, 60_000L)

/** "30 seconds", "1 minute": whole minutes read as minutes. */
internal fun skipStepLabel(ms: Long): String {
    val seconds = ms / 1000
    return if (seconds >= 60 && seconds % 60 == 0L) (seconds / 60).let { if (it == 1L) "1 minute" else "$it minutes" }
    else if (seconds == 1L) "1 second" else "$seconds seconds"
}
private val Speeds = listOf(0.75f, 1f, 1.25f, 1.5f, 2f)

private fun speedLabel(speed: Float): String {
    val text = if (speed % 1f == 0f) speed.toInt().toString() else speed.toString().trimEnd('0')
    return "$text×"
}

private fun SubtitleSize.label() = when (this) {
    SubtitleSize.SYSTEM -> "Device default"; SubtitleSize.SMALL -> "Small"; SubtitleSize.MEDIUM -> "Medium"; SubtitleSize.LARGE -> "Large"
}
private fun SubtitleStyle.label() = when (this) {
    SubtitleStyle.SYSTEM -> "Device default"; SubtitleStyle.OUTLINED -> "Outlined"; SubtitleStyle.HIGH_CONTRAST -> "High contrast"
}
private fun TimeDisplay.label() = when (this) {
    TimeDisplay.ELAPSED_TOTAL -> "Elapsed and total"; TimeDisplay.REMAINING -> "Time remaining"; TimeDisplay.FINISH_TIME -> "Finish time"
}
private fun VideoFit.label() = when (this) { VideoFit.FIT -> "Fit"; VideoFit.CROP -> "Crop"; VideoFit.STRETCH -> "Stretch" }

/** Release builds show the plain version; the "-dev" suffix is for debuggable builds only. */
@Composable private fun appVersion(): String {
    val context = LocalContext.current
    return remember(context) {
        val raw = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: "0.1.0"
        val debuggable = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (debuggable) raw else raw.substringBefore("-dev")
    }
}

/**
 * Settings panel. Padded enough that a focused row (which lifts a little on TV) stays inside the rounded card, so its
 * fill never pokes out square at the edges.
 */
@Composable private fun SettingsCard(title: String? = null, footer: String? = null, content: @Composable ColumnScope.() -> Unit) {
    val inset = if (LocalTelevision.current) 14.dp else 6.dp
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (title != null) CinemaText(title.uppercase(), Modifier.padding(start = 4.dp), style = CinemaStyle.LabelS,
            color = CinemaColors.TextTertiary, semanticHeading = true)
        Column(Modifier.fillMaxWidth().clip(CinemaShapes.L).background(CinemaColors.Surface1)
            .border(1.dp, CinemaColors.Outline, CinemaShapes.L).padding(inset), verticalArrangement = Arrangement.spacedBy(2.dp), content = content)
        if (footer != null) CinemaText(footer, Modifier.padding(horizontal = 4.dp), style = CinemaStyle.BodyS, color = CinemaColors.TextTertiary)
    }
}

/** A setting with a short list of values: pressing opens a sheet of radio rows instead of cycling blindly. */
@Composable private fun <T> ChoiceRow(title: String, current: T, options: List<Pair<String, T>>, icon: ImageVector,
    onSelect: (T) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    val label = options.firstOrNull { it.second == current }?.first ?: ""
    CinemaListRow(title, supporting = label, icon = icon, onClick = { open = true })
    if (open) ChoiceSheet(title, options, current, onSelect, onDismiss = { open = false })
}

@Composable internal fun SettingsScreen(onAddons: () -> Unit, onImports: () -> Unit,
    restoreRow: String? = null, onFocusRestored: () -> Unit = {},
    playback: PlaybackController? = null, onAccount: () -> Unit = {}, accountEmail: String? = null,
    onProfiles: () -> Unit = {}, profile: RailProfile? = null) {
    val listState = rememberLazyListState()
    val addonsFocus = remember { FocusRequester() }
    val importsFocus = remember { FocusRequester() }
    val accountFocus = remember { FocusRequester() }
    val profilesFocus = remember { FocusRequester() }
    var rowFocused by remember { mutableStateOf(false) }
    // Sections are keyed, never indexed by hand, so inserting a group cannot break focus restoration.
    val sections = remember(playback != null) {
        buildList { add("header"); add("account"); add("files"); if (playback != null) add("playback"); add("addons"); add("updates"); add("privacy"); add("about") }
    }
    // Back from a screen a row opened (Manage addons, Open torrent) lands on that row.
    LaunchedEffect(restoreRow) {
        val row = restoreRow ?: return@LaunchedEffect
        val requester = when (row) { "imports" -> importsFocus; "account" -> accountFocus; "profiles" -> profilesFocus; else -> addonsFocus }
        listState.scrollToItem(sections.indexOf(when (row) { "imports" -> "files"; "account", "profiles" -> "account"; else -> "addons" }).coerceAtLeast(0))
        withFrameNanos { }
        runCatching { requester.requestFocus() }
        // The returning pane fades in while the other one leaves; re-assert once the transition has settled.
        delay(Motion.Long + 160L)
        if (!rowFocused) runCatching { requester.requestFocus() }
        onFocusRestored()
    }
    val tv = LocalTelevision.current
    var updatesFocused by remember { mutableStateOf(false) }
    LaunchedEffect(updatesFocused) {
        if (!updatesFocused) return@LaunchedEffect
        withFrameNanos { }
        runCatching { listState.animateScrollToItem(sections.lastIndex) }
    }
    val gutter = cinemaMetrics().gutter
    LazyColumn(Modifier.fillMaxSize(), state = listState,
        contentPadding = PaddingValues(start = gutter, end = gutter, top = 20.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)) {
        items(sections, key = { it }) { section ->
            when (section) {
                "header" -> CinemaText("Settings", style = CinemaStyle.Headline, semanticHeading = true)
                "account" -> SettingsCard("Account") {
                    CinemaListRow(if (accountEmail == null) "Sign in to sync" else "Signed in as $accountEmail",
                        Modifier.focusRequester(accountFocus).onFocusChanged { if (restoreRow == "account") rowFocused = it.isFocused },
                        supporting = if (accountEmail == null) "Keep your place, Library and addons the same on your TV and phone"
                            else "Syncing your place, Library and addons", icon = KleerIcons.Account, onClick = onAccount)
                    // Profiles live under the account: each person's own Continue watching, Library and Watched marks.
                    // The row shows who: the avatar in the leading place tells it apart from the account row above.
                    if (accountEmail != null) CinemaListRow(profile?.let { "Watching as ${it.name}" } ?: "Profiles",
                        Modifier.focusRequester(profilesFocus).onFocusChanged { if (restoreRow == "profiles") rowFocused = it.isFocused },
                        supporting = "Switch, add or edit profiles", icon = KleerIcons.Account,
                        leading = profile?.let { { app.kleer.account.ProfileAvatar(it.name, it.color, 36.dp) } }, onClick = onProfiles)
                }
                "files" -> SettingsCard("Your files") {
                    CinemaListRow("Open torrent", Modifier.focusRequester(importsFocus).onFocusChanged { if (restoreRow == "imports") rowFocused = it.isFocused },
                        supporting = "Play a magnet link or a .torrent file", icon = KleerIcons.Folder, onClick = onImports)
                }
                "playback" -> if (playback != null) PlaybackGroup(playback)
                "addons" -> SettingsCard("Addons") {
                    CinemaListRow("Manage addons", Modifier.focusRequester(addonsFocus).onFocusChanged { if (restoreRow == "addons") rowFocused = it.isFocused },
                        supporting = "Catalogs and sources, their order and setup", icon = KleerIcons.Extension, onClick = onAddons)
                }
                // On a television the updates rows are the page's last controls: focus there scrolls the page to its
                // end, so the privacy note and the version line under them come into view without being focus stops.
                "updates" -> Box(if (tv) Modifier.onFocusChanged { updatesFocused = it.hasFocus } else Modifier) { UpdatesGroup() }
                "privacy" -> SettingsCard("Privacy") {
                    // Information, not a control: not focusable, no chevron.
                    CinemaListRow(if (accountEmail == null) "Private on this device" else "Synced with your account",
                        supporting = if (accountEmail == null) "Your addons, saved titles and playback progress stay on this device until you sign in."
                            else "Your addons, saved titles and playback progress are kept in your Kleer account. Addon settings are stored encrypted.",
                        icon = KleerIcons.Shield)
                }
                // Plain text: nothing to press here (the installed version is also under "Check for updates").
                else -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CinemaText("Kleer · ${appVersion()}", style = CinemaStyle.Caption, color = CinemaColors.TextTertiary,
                        textAlign = TextAlign.Center)
                }
            }
        }
    }
}

@Composable private fun UpdatesGroup() {
    val context = LocalContext.current
    val updater = remember(context) { AppUpdater.get(context) }
    val state by updater.state.collectAsState()
    val available = state.available
    // TV: when the update row goes away under the remote (installed, or no longer offered), focus moves to the row
    // below it instead of falling out of the page.
    val check = remember { FocusRequester() }
    val onUpdateRow = remember { booleanArrayOf(false) }
    val toCheck = remember(available == null) { available == null && onUpdateRow[0] }
    LaunchedEffect(toCheck) { if (toCheck) { onUpdateRow[0] = false; withFrameNanos { }; runCatching { check.requestFocus() } } }
    SettingsCard("App updates", footer = "Updates come from Kleer's releases on GitHub. Android asks before installing one.") {
        if (available != null) CinemaListRow("Update to ${available.version}", Modifier.onFocusChanged { onUpdateRow[0] = it.isFocused }, supporting = when (state.phase) {
            UpdatePhase.DOWNLOADING -> "Downloading… ${(state.progress * 100).toInt()}%"
            UpdatePhase.VERIFYING -> "Checking the download…"
            UpdatePhase.READY -> "Downloaded and ready to install"
            else -> "See what's new and install"
        }, icon = KleerIcons.Download, onClick = updater::openSheet)
        // Acts in place, so no chevron; while a check runs it shows a spinner and ignores presses but keeps TV focus.
        CinemaListRow(if (state.checking) "Checking for updates…" else "Check for updates", Modifier.focusRequester(check),
            supporting = state.message.ifBlank { "Installed version ${state.installedVersion}" }, icon = KleerIcons.History,
            chevron = false, busy = state.checking, onClick = { updater.check() })
        if (state.supported) CinemaListRow("Check automatically", supporting = "Once a day when Kleer opens", icon = KleerIcons.Timer,
            role = Role.Switch, trailing = { Switch(state.automatic, null) }, onClick = { updater.automatic(!state.automatic) })
    }
}

@Composable private fun PlaybackGroup(controller: PlaybackController) {
    val state by controller.state.collectAsState()
    val prefs = state.preferences
    fun update(change: (PlaybackPreferences) -> PlaybackPreferences) = controller.updatePreferences(change(controller.state.value.preferences))
    SettingsCard("Playback", footer = "Applies to everything you play. You can still change these from the player.") {
        CinemaListRow("Subtitles", supporting = if (prefs.options.subtitlesEnabled) "On when available" else "Off",
            icon = KleerIcons.Subtitles, role = Role.Switch, trailing = { Switch(prefs.options.subtitlesEnabled, null) },
            onClick = { update { it.copy(options = it.options.copy(subtitlesEnabled = !it.options.subtitlesEnabled)) } })
        ChoiceRow("Subtitle size", prefs.options.subtitleSize, SubtitleSize.entries.map { it.label() to it }, KleerIcons.Subtitles) { value ->
            update { it.copy(options = it.options.copy(subtitleSize = value)) }
        }
        ChoiceRow("Subtitle style", prefs.options.subtitleStyle, SubtitleStyle.entries.map { it.label() to it }, KleerIcons.Tune) { value ->
            update { it.copy(options = it.options.copy(subtitleStyle = value)) }
        }
        CinemaListRow("Skip intro button", supporting = if (prefs.skipIntros) "In series, when the intro or recap is known"
            else "Off · nothing is looked up", icon = KleerIcons.FastForward, role = Role.Switch,
            trailing = { Switch(prefs.skipIntros, null) }, onClick = { update { it.copy(skipIntros = !it.skipIntros) } })
        ChoiceRow("Skip step", prefs.seekStepMs, (SeekSteps + prefs.seekStepMs).distinct().sorted().map { skipStepLabel(it) to it },
            KleerIcons.Forward) { value -> update { it.copy(seekStepMs = value) } }
        ChoiceRow("Time display", prefs.timeDisplay, TimeDisplay.entries.map { it.label() to it }, KleerIcons.Timer) { value ->
            update { it.copy(timeDisplay = value) }
        }
        ChoiceRow("Playback speed", prefs.options.speed, (Speeds + prefs.options.speed).distinct().sorted().map { speedLabel(it) to it },
            KleerIcons.Speed) { value -> update { it.copy(options = it.options.copy(speed = value)) } }
        ChoiceRow("Picture", prefs.options.videoFit, VideoFit.entries.map { it.label() to it }, KleerIcons.AspectRatio) { value ->
            update { it.copy(options = it.options.copy(videoFit = value)) }
        }
    }
}
