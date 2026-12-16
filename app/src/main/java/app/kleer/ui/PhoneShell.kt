package app.kleer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import app.kleer.addons.*
import app.kleer.browse.*
import app.kleer.core.CoreFacade
import app.kleer.core.CoreCommand
import kotlinx.coroutines.launch
import app.kleer.playback.*
import app.kleer.player.PlayerScreen
import app.kleer.player.PlaybackSettingsRuntime
import app.kleer.imports.*

@Composable fun PhoneShell(core: CoreFacade, incomingLink: String?, onLinkConsumed: () -> Unit,
    incomingImport: ImportInput? = null, onImportConsumed: () -> Unit = {}) = BrowseShell(core, false, incomingLink, onLinkConsumed, incomingImport, onImportConsumed)

@Composable internal fun BrowseShell(core: CoreFacade, television: Boolean, incomingLink: String?, onLinkConsumed: () -> Unit,
    incomingImport: ImportInput? = null, onImportConsumed: () -> Unit = {}) {
    val model: BrowseViewModel = viewModel(factory = remember(core) { object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T = BrowseViewModel(core) as T
    } })
    val state by model.state.collectAsState()
    val context = LocalContext.current
    val importsModel: ImportsViewModel = viewModel(factory = remember(core) { object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T = ImportsViewModel(context.applicationContext, core) as T
    } })
    val imports = importsModel.controller
    val importState by imports.state.collectAsState()
    val player = remember(core) { PlaybackRuntime.controller(context, core) }
    val playbackState by player.state.collectAsState()
    val playbackSettings = remember(core) { PlaybackSettingsRuntime.coordinator(context, core) }
    val playbackSettingsState by playbackSettings.state.collectAsState()
    val scope = rememberCoroutineScope()
    val addonModel: AddonViewModel = viewModel(factory = remember(core) { object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T = AddonViewModel(core) as T
    } })
    val addonController = addonModel.controller
    var section by rememberSaveable { mutableStateOf("Home") }
    var pane by rememberSaveable { mutableStateOf("root") }
    var previousPane by remember { mutableStateOf(pane) }
    val holder = rememberSaveableStateHolder()
    val firstFocus = remember { FocusRequester() }
    fun returnImport() {
        if (player.state.value.phase !in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED)) player.stop()
        imports.returned()
    }
    LaunchedEffect(incomingLink) { if (incomingLink != null) {
        if (imports.hasPlayback) returnImport() else player.stop()
        imports.cancel(); imports.clearPlayback(); pane = "addons"
    } }
    LaunchedEffect(incomingImport) { incomingImport?.let { input ->
        if (imports.hasPlayback) returnImport() else player.stop()
        imports.pending(input); pane = "imports"; onImportConsumed()
    } }
    LaunchedEffect(importState.launch) { importState.launch?.let { selection ->
        if (imports.consumeLaunch(selection)) { player.play(selection); pane = "player" }
    } }
    LaunchedEffect(Unit) { if (pane in listOf("details", "streams", "player") && state.metaId == null && !imports.hasPlayback) pane = "root" }
    LaunchedEffect(state.discovering) { if (state.discovering) section = "Search" }
    LaunchedEffect(state.addons) { if (section == "Home") model.openHome() }
    fun back() {
        when (pane) {
            "player" -> {
                if (imports.hasPlayback) { returnImport(); pane = "imports" }
                else { stopPlaybackForSourcePicker(player, model); pane = "streams" }
            }
            "imports" -> { imports.cancel(); pane = "root" }
            "addons" -> { addonModel.cancelPreview(); pane = "root" }
            "streams" -> { player.stop(); pane = "details" }
            "details" -> pane = "root"
            else -> if (section != "Home") {
                section = "Home"
                model.openHome()
            }
        }
    }
    BackHandler(pane != "root" || section != "Home", ::back)
    fun open(type: String, id: String) { model.openDetails(type, id); pane = "details" }
    fun streams(type: String, id: String) { model.openStreams(type, id); pane = "streams" }
    val destinations = listOf("Home", "Search", "Library", "Addons", "Settings")
    val navigation: @Composable () -> Unit = {
        // Request focus on the nav rail/bar on initial TV mount or when returning from overlays
        // without overriding card-level restorationFocus when returning from details.
        LaunchedEffect(pane) {
            val shouldFocusNav = pane == "root" && (previousPane == "root" && television || previousPane in setOf("addons", "imports"))
            previousPane = pane
            if (shouldFocusNav) runCatching { firstFocus.requestFocus() }
        }
        destinations.forEach { name ->
            CinemaAction(if (section == name) "• $name" else name, if (section == name) Modifier.focusRequester(firstFocus) else Modifier) {
                if (name == "Addons") pane = "addons"
                else { section = name; if (name == "Home") model.openHome() }
            }
        }
    }
    val shellModifier = if (pane == "player") Modifier.fillMaxSize().background(CinemaBackground)
        else Modifier.fillMaxSize().background(CinemaBackground).safeDrawingPadding()
    Column(shellModifier) {
        PersistenceWarnings(state.errors, playbackState,
            retryProfile = { scope.launch { core.dispatch(CoreCommand.RetryProfilePersistence) } },
            retryLibrary = { scope.launch { core.dispatch(CoreCommand.RetryLibraryPersistence) } },
            retryProgress = player::retryProgress,
            playbackSettings = playbackSettingsState,
            retrySettingsRead = { playbackSettings.retryRead() },
            retrySettingsSave = playbackSettings::retrySave)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (pane) {
                "imports" -> ImportsScreen(imports, ::back)
                "addons" -> AddonScreen(core, addonController, television, incomingLink, onLinkConsumed,
                    onPreview = addonModel::startPreview, onInstall = addonModel::install, onCancelPreview = addonModel::cancelPreview,
                    onBack = ::back)
                "details" -> holder.SaveableStateProvider("details:${state.metaId}") { DetailScreen(state, model, ::back, ::streams) }
                "streams" -> holder.SaveableStateProvider("streams:${state.videoId}") { StreamPickerScreen(state, model, ::back) { selection -> imports.clearPlayback(); player.play(selection); pane = "player" } }
                "player" -> PlayerScreen(player, onChooseSource = {
                    if (imports.hasPlayback) { returnImport(); pane = "imports" }
                    else { stopPlaybackForSourcePicker(player, model); pane = "streams" }
                }, television = television)
                else -> {
                    val content: @Composable () -> Unit = {
                        holder.SaveableStateProvider(section) {
                            when (section) {
                                "Home" -> HomeScreen(state, model, ::open) { pane = "addons" }
                                "Search" -> SearchScreen(state, model, ::open)
                                "Library" -> LibraryScreen(state, model, ::open)
                                else -> SettingsScreen(onAddons = { pane = "addons" }, onImports = { imports.refresh(); pane = "imports" })
                            }
                        }
                    }
                    if (television) Row(Modifier.fillMaxSize().padding(24.dp), horizontalArrangement = Arrangement.spacedBy(22.dp)) {
                        Column(Modifier.width(172.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) { CinemaText("KLEER", heading = true); navigation() }
                        Box(Modifier.weight(1f).fillMaxHeight()) { content() }
                    } else Column(Modifier.fillMaxSize()) {
                        Row(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) { CinemaText("KLEER", heading = true) }
                        LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) { item { Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { navigation() } } }
                        Box(Modifier.weight(1f)) { content() }
                    }
                }
            }
        }
    }
}

@Composable private fun SettingsScreen(onAddons: () -> Unit, onImports: () -> Unit) {
    androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        item { CinemaText("Settings & about", heading = true) }
        item { CinemaText("Private, on this device", heading = true); CinemaText("Your addons, saved titles and playback progress are stored locally. Account sync is not available in this build.", muted = true) }
        item { CinemaText("Playback", heading = true); CinemaText("Direct HTTP(S) and torrent video use the device player. Audio and subtitle tracks are selected during playback. External-player and casting support are not available in this build.", muted = true) }
        item { CinemaText("Your files", heading = true); CinemaAction("Open torrent", onClick = onImports) }
        item { CinemaText("Addons", heading = true); CinemaText("Manage catalog and source providers, their order and configuration.", muted = true); CinemaAction("Manage addons", onClick = onAddons) }
        item { CinemaText("Kleer · 0.1.0", muted = true) }
    }
}

/** Terminate playback while returning to the still-open episode source picker. */
internal fun stopPlaybackForSourcePicker(player: PlaybackController, model: BrowseViewModel) {
    model.resumeAt(player.stopForSourcePicker())
}
