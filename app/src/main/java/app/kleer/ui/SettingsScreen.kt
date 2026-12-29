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
@Composable internal fun SettingsCard(title: String? = null, footer: String? = null, content: @Composable ColumnScope.() -> Unit) {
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
@Composable internal fun <T> ChoiceRow(title: String, current: T, options: List<Pair<String, T>>, icon: ImageVector,
    onSelect: (T) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    val label = options.firstOrNull { it.second == current }?.first ?: ""
    CinemaListRow(title, supporting = label, icon = icon, onClick = { open = true })
    if (open) ChoiceSheet(title, options, current, onSelect, onDismiss = { open = false })
}

@Composable internal fun SettingsScreen(onAddons: () -> Unit, onImports: () -> Unit,
    restoreRow: String? = null, onFocusRestored: () -> Unit = {},
    playback: PlaybackController? = null, onAccount: () -> Unit = {}, accountEmail: String? = null,
    onProfiles: () -> Unit = {}, profile: RailProfile? = null, onSetup: () -> Unit = onAddons) {
    val listState = rememberLazyListState()
    val addonsFocus = remember { FocusRequester() }
    val setupFocus = remember { FocusRequester() }
    val importsFocus = remember { FocusRequester() }
    val accountFocus = remember { FocusRequester() }
    val profilesFocus = remember { FocusRequester() }
    var rowFocused by remember { mutableStateOf(false) }
    // Feature modules' cards (app.kleer.features), each one only while it has something to show.
    val featureFocus = remember { app.kleer.features.FeatureSettingsFocus() }
    featureFocus.restoreRow = restoreRow; featureFocus.onRowFocused = { rowFocused = it }
    val featureSections = app.kleer.features.featureSettingsSections(featureFocus)
    // Sections are keyed, never indexed by hand, so inserting a group cannot break focus restoration.
    val sections = remember(playback != null, featureSections) {
        buildList {
            add("header")
            add("account")
            add("files")
            if (playback != null) add("playback")
            addAll(featureSections)
            add("addons")
            add("updates")
            add("privacy")
            add("about")
        }
    }
    // The row key is recorded on the way out. Only reclaim focus on the way back.
    val exiting = LocalPaneExiting.current
    LaunchedEffect(restoreRow, exiting) {
        if (exiting) return@LaunchedEffect
        val row = restoreRow ?: return@LaunchedEffect
        val requester = when (row) { "imports" -> importsFocus; "account" -> accountFocus; "profiles" -> profilesFocus; "setup" -> setupFocus; else -> featureFocus.requester(row) ?: addonsFocus }
        listState.scrollToItem(sections.indexOf(when (row) { "imports" -> "files"; "account", "profiles" -> "account"; else -> featureFocus.section(row) ?: "addons" }).coerceAtLeast(0))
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
                in app.kleer.features.FeatureSettingsSections -> app.kleer.features.FeatureSettingsCard(section, featureFocus)
                "addons" -> SettingsCard("Addons") {
                    CinemaListRow("Manage addons", Modifier.focusRequester(addonsFocus).onFocusChanged { if (restoreRow == "addons") rowFocused = it.isFocused },
                        supporting = "Catalogs and sources, their order and setup", icon = KleerIcons.Extension, onClick = onAddons)
                    CinemaListRow("Set up playback", Modifier.focusRequester(setupFocus).onFocusChanged { if (restoreRow == "setup") rowFocused = it.isFocused },
                        supporting = "Connect Real-Debrid or add a source with a setup link", icon = KleerIcons.Link, onClick = onSetup)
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
    SettingsCard("App updates", footer = if (state.supported) AppUpdater.INSTALL_HINT
    else "Download updates from Kleer's releases on GitHub.") {
        if (available != null) CinemaListRow(if (state.signingProblem != null) "Kleer ${available.version}" else "Update to ${available.version}",
            Modifier.onFocusChanged { onUpdateRow[0] = it.isFocused }, supporting = if (state.signingProblem != null) "Different signing key · See details" else when (state.phase) {
            UpdatePhase.DOWNLOADING -> "Downloading… ${(state.progress * 100).toInt()}%"
            UpdatePhase.VERIFYING -> "Checking the download…"
            UpdatePhase.READY -> "Downloaded and ready to install"
            else -> "See what's new and install"
        }, icon = KleerIcons.Download, onClick = updater::openSheet)
        // Acts in place, so no chevron; while a check runs it shows a spinner and ignores presses but keeps TV focus.
        CinemaListRow(if (state.checking) "Checking for updates…" else "Check for updates", Modifier.focusRequester(check),
            supporting = state.message.ifBlank { "Installed version ${state.installedVersion}" }, icon = KleerIcons.History,
            chevron = false, busy = state.checking, onClick = { updater.check() })
        if (state.supported) CinemaListRow("Check automatically", supporting = AppUpdater.AUTOMATIC_HINT, icon = KleerIcons.Timer,
            role = Role.Switch, trailing = { Switch(state.automatic, null) }, onClick = { updater.automatic(!state.automatic) })
    }
}

@Composable private fun PlaybackGroup(controller: PlaybackController) {
    val state by controller.state.collectAsState()
    val prefs = state.preferences
    fun update(change: (PlaybackPreferences) -> PlaybackPreferences) = controller.updatePreferences(change(controller.state.value.preferences))
    var expanded by rememberSaveable { mutableStateOf("") }
    SettingsCard("Playback", footer = "These defaults apply to all profiles on this device.") {
        fun toggle(group: String) { expanded = if (expanded == group) "" else group }
        CinemaListRow("Audio & subtitles", supporting = if (prefs.options.subtitlesEnabled)
            "Subtitles on · ${prefs.options.subtitleSize.label()}" else "Subtitles off",
            icon = KleerIcons.Subtitles, onClick = { toggle("audio") })
        if (expanded == "audio") {
            CinemaListRow("Subtitles", supporting = if (prefs.options.subtitlesEnabled) "On when available" else "Off",
                icon = KleerIcons.Subtitles, role = Role.Switch, trailing = { Switch(prefs.options.subtitlesEnabled, null) },
                onClick = { update { it.copy(options = it.options.copy(subtitlesEnabled = !it.options.subtitlesEnabled)) } })
            ChoiceRow(PlaybackSettingNames.SUBTITLE_SIZE, prefs.options.subtitleSize, SubtitleSize.entries.map { it.label() to it }, KleerIcons.Subtitles) { value ->
                update { it.copy(options = it.options.copy(subtitleSize = value)) }
            }
            ChoiceRow(PlaybackSettingNames.SUBTITLE_STYLE, prefs.options.subtitleStyle, SubtitleStyle.entries.map { it.label() to it }, KleerIcons.Tune) { value ->
                update { it.copy(options = it.options.copy(subtitleStyle = value)) }
            }
        }
        CinemaListRow("Skipping & resume",
            supporting = "Skip ${skipStepLabel(prefs.seekStepMs)} · Rewind ${rewindLabel(prefs.resumeRewindMs).lowercase()}",
            icon = KleerIcons.Replay, onClick = { toggle("skip") })
        if (expanded == "skip") {
            if (app.kleer.player.usesKleerPlaybackControls) ChoiceRow(INTROS_SETTING, prefs.skipIntros, app.kleer.playback.IntroSkipMode.entries.map { it.label() to it }, KleerIcons.FastForward) { value ->
                update { it.copy(skipIntros = value) }
            }
            ChoiceRow(REWIND_SETTING, prefs.resumeRewindMs, app.kleer.playback.ResumeRewind.CHOICES.map { rewindLabel(it) to it },
                KleerIcons.Replay) { value -> update { it.copy(resumeRewindMs = value) } }
            if (app.kleer.player.usesKleerPlaybackControls) ChoiceRow(SKIP_BACK_SUBTITLES_SETTING, prefs.subtitlesOnSkipBack, listOf("On" to true, "Off" to false),
                KleerIcons.Subtitles) { value -> update { it.copy(subtitlesOnSkipBack = value) } }
            if (app.kleer.playback.SeekPreviewSupport.available) ChoiceRow("Seek previews", prefs.seekPreviews,
                listOf("On" to true, "Off" to false), KleerIcons.Forward) { value -> update { it.copy(seekPreviews = value) } }
            ChoiceRow(PlaybackSettingNames.SKIP_STEP, prefs.seekStepMs, (SkipSteps + prefs.seekStepMs).distinct().sorted().map { skipStepLabel(it) to it },
                KleerIcons.Forward) { value -> update { it.copy(seekStepMs = value) } }
        }
        CinemaListRow("Playback defaults", supporting = listOfNotNull(speedLabel(prefs.options.speed),
            prefs.options.videoFit.label(), prefs.timeDisplay.label().takeIf { app.kleer.player.usesKleerPlaybackControls }).joinToString(" · "),
            icon = KleerIcons.Speed, onClick = { toggle("video") })
        if (expanded == "video") {
            if (app.kleer.player.usesKleerPlaybackControls) ChoiceRow(PlaybackSettingNames.TIME, prefs.timeDisplay, TimeDisplay.entries.map { it.label() to it }, KleerIcons.Timer) { value ->
                update { it.copy(timeDisplay = value) }
            }
            ChoiceRow(PlaybackSettingNames.SPEED, prefs.options.speed, (PlaybackSpeeds + prefs.options.speed).distinct().sorted().map { speedLabel(it) to it },
                KleerIcons.Speed) { value -> update { it.copy(options = it.options.copy(speed = value)) } }
            ChoiceRow(PlaybackSettingNames.PICTURE, prefs.options.videoFit, VideoFit.entries.map { it.label() to it }, KleerIcons.AspectRatio) { value ->
                update { it.copy(options = it.options.copy(videoFit = value)) }
            }
        }
        ClearerVoicesSettingRow(prefs.options.clearerVoices, controller::toggleLoudnessEqualization)
    }
}
