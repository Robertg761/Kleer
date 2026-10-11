package app.kleer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.material3.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.compose.viewModel
import app.kleer.addons.*
import app.kleer.browse.*
import app.kleer.core.CoreFacade
import app.kleer.core.CoreCommand
import kotlinx.coroutines.launch
import app.kleer.core.CoreCommandResult
import app.kleer.core.LibraryEntry
import app.kleer.playback.*
import app.kleer.player.PlayerScreen
import app.kleer.player.PlaybackSettingsRuntime
import app.kleer.imports.*

@Composable fun PhoneShell(core: CoreFacade, incomingLink: String?, onLinkConsumed: () -> Unit,
    incomingImport: ImportInput? = null, onImportConsumed: () -> Unit = {}, openPlayerRequest: Int = 0,
    pictureInPicture: Boolean = false, onPictureInPicture: (() -> Unit)? = null) = BrowseShell(core, false, incomingLink, onLinkConsumed, incomingImport, onImportConsumed, openPlayerRequest, pictureInPicture, onPictureInPicture)

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable internal fun BrowseShell(core: CoreFacade, television: Boolean, incomingLink: String?, onLinkConsumed: () -> Unit,
    incomingImport: ImportInput? = null, onImportConsumed: () -> Unit = {}, openPlayerRequest: Int = 0, pictureInPicture: Boolean = false, onPictureInPicture: (() -> Unit)? = null) {
    val model: BrowseViewModel = viewModel(factory = remember(core) { object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
            BrowseViewModel(core, extras.createSavedStateHandle()) as T
    } })
    val state by model.state.collectAsState()
    val quick: QuickPlayController = viewModel(factory = remember(core) { object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T = QuickPlayController(core) as T
    } })
    val quickState by quick.state.collectAsState()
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
    val addonController: AddonController = viewModel(factory = remember(core) { object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T = AddonController(core) as T
    } })
    var section by rememberSaveable { mutableStateOf("Home") }
    var pane by rememberSaveable { mutableStateOf("root") }
    var preparationBack by rememberSaveable { mutableStateOf("root") }
    var addonReturnPane by rememberSaveable { mutableStateOf("root") }
    val holder = rememberSaveableStateHolder()
    val railItems = remember { listOf("Home", "Search", "Library", "Addons", "Settings") }
    val railFocus = remember { railItems.associateWith { FocusRequester() } }
    var railHasFocus by remember { mutableStateOf(true) }
    var homeRailRequested by remember { mutableStateOf(false) }
    var searchEntryRequested by remember { mutableStateOf(false) }
    var restoreManageAddons by rememberSaveable { mutableStateOf(false) }
    fun returnImport() {
        if (player.state.value.phase !in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED)) player.stop()
        imports.returned()
    }
    LaunchedEffect(incomingLink) { if (incomingLink != null) {
        quick.cancel()
        if (imports.hasPlayback) returnImport() else player.stop()
        imports.cancel(); imports.clearPlayback()
        if (pane != "addons") addonReturnPane = if (pane == "streams") "streams" else "root"
        pane = "addons"
    } }
    LaunchedEffect(incomingImport) { incomingImport?.let { input ->
        quick.cancel()
        if (imports.hasPlayback) returnImport() else player.stop()
        imports.pending(input); pane = "imports"; onImportConsumed()
    } }
    LaunchedEffect(importState.launch) { importState.launch?.let { selection ->
        if (imports.consumeLaunch(selection)) { player.play(selection); pane = "player" }
    } }
    LaunchedEffect(Unit) {
        if (pane == "preparing" && !quickState.loading && quickState.result == null) pane = "root"
        if (pane in listOf("details", "streams", "player") && state.metaId == null && !imports.hasPlayback && playbackState.phase == PlaybackPhase.IDLE) pane = "root"
    }
    LaunchedEffect(openPlayerRequest) {
        if (openPlayerRequest > 0 && player.state.value.phase !in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED)) pane = "player"
    }
    LaunchedEffect(state.discovering) { if (state.discovering) section = "Search" }
    LaunchedEffect(state.addons, section, pane, state.discovering) {
        if (pane == "root" && section == "Home" && !state.discovering) model.openHome()
    }
    LaunchedEffect(quickState.result) {
        quickState.result?.let { result ->
            if (pane == "preparing" && quick.consume(result)) {
                model.adoptPlaybackTarget(result)
                val selection = result.selection
                if (selection != null) { imports.clearPlayback(); player.play(selection); pane = "player" }
                else pane = if (model.state.value.details != null) "streams" else "details"
            }
        }
    }
    fun beginQuick(type: String, metaId: String, videoId: String, startOver: Boolean = false) {
        preparationBack = if (pane == "player") "details" else pane
        pane = "preparing"
        quick.prepare(type, metaId, videoId, startOver, player.state.value.preferences.preferredAddonKey) {
            player.stop()
            player.awaitStopped() == CoreCommandResult.Success
        }
    }
    fun resume(entry: LibraryEntry) {
        if (entry.type == "other" && entry.id.startsWith("kleer-import:")) { pane = "imports"; imports.reopen(entry.id) }
        else beginQuick(entry.type, entry.id, entry.videoId ?: entry.id)
    }
    fun clearProgress(entry: LibraryEntry) {
        scope.launch {
            player.stop()
            if (player.awaitStopped() == CoreCommandResult.Success) model.clearProgress(entry)
        }
    }
    fun leavePlayer() {
        if (imports.hasPlayback) { returnImport(); pane = "imports" }
        else if (state.details != null && state.videoId != null) {
            stopPlaybackForSourcePicker(player, model); pane = "streams"
        } else {
            // Notification return may create a fresh Activity while the service owns playback.
            player.stop(); pane = "root"
        }
    }
    fun leaveAddons() {
        pane = if (addonReturnPane == "streams" && state.metaId != null && state.videoId != null) {
            model.retryStreams()
            "streams"
        } else "root"
        addonReturnPane = "root"
    }
    fun openAddons(returnPane: String = "root") {
        addonReturnPane = returnPane
        pane = "addons"
    }
    fun back() {
        quick.cancel()
        when (pane) {
            "preparing" -> pane = preparationBack
            "player" -> leavePlayer()
            "imports" -> { imports.cancel(); pane = "root" }
            "addons" -> leaveAddons()
            "streams" -> { player.stop(); pane = "details" }
            else -> pane = "root"
        }
    }
    BackHandler(pane != "root" || television && (section != "Home" || !railHasFocus)) {
        if (pane != "root") back()
        else {
            if (section != "Home") { section = "Home"; model.openHome() }
            homeRailRequested = true
        }
    }
    LaunchedEffect(homeRailRequested, section, pane) {
        if (homeRailRequested) {
            if (pane == "root" && section == "Home") {
                // Home clears its saved card focus for this explicit rail return. Wait for
                // that update before consuming the request, including when rows load later.
                withFrameNanos { }
                railFocus.getValue("Home").requestFocus()
            }
            homeRailRequested = false
        }
    }
    fun open(type: String, id: String) {
        quick.cancel()
        if (type == "other" && id.startsWith("kleer-import:")) { pane = "imports"; imports.reopen(id) }
        else {
            // A new TV visit starts with the primary action. Sources return through back(),
            // retaining the episode and scroll state from the current visit.
            if (television) holder.removeState("details:$id")
            model.openDetails(type, id)
            pane = "details"
        }
    }
    fun streams(type: String, id: String) { quick.cancel(); model.openStreams(type, id); pane = "streams" }
    fun navigate(name: String) {
        quick.cancel()
        if (name == "Addons") openAddons()
        else { section = name; if (name == "Home") model.openHome() }
    }
    Column(Modifier.fillMaxSize().background(CinemaBackground).then(if (pictureInPicture) Modifier else Modifier.safeDrawingPadding())) {
        if (!pictureInPicture) PersistenceWarnings(state.errors, playbackState,
            retryProfile = { scope.launch { core.dispatch(CoreCommand.RetryProfilePersistence) } },
            retryLibrary = { scope.launch { core.dispatch(CoreCommand.RetryLibraryPersistence) } },
            retryProgress = player::retryProgress,
            playbackSettings = playbackSettingsState,
            retrySettingsRead = { playbackSettings.retryRead() },
            retrySettingsSave = playbackSettings::retrySave)
        if (!pictureInPicture && pane != "player") state.removedFromLibrary?.let { removed ->
            androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().background(CinemaSurface).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CinemaText("Removed ${removed.name}")
                CinemaAction("Undo", primary = true) { model.undoLibraryRemoval() }
                CinemaAction("Dismiss") { model.dismissLibraryUndo() }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            // Video owns its composition independently of navigation fades. A route change must
            // never retain another PlayerScreen or recreate its surface for an animation.
            if (pane == "player") PlayerScreen(player, onChooseSource = ::leavePlayer,
                television = television, title = if (imports.hasPlayback) "" else buildString {
                    append(state.details?.name.orEmpty())
                    state.details?.videos?.firstOrNull { it.id == state.videoId }?.let { append(" · "); append(episodeLabel(it)) }
                }, nextEpisodeLabel = if (imports.hasPlayback) null else nextEpisode(state.details, state.videoId)?.let(::episodeLabel),
                onNextEpisode = { nextEpisode(state.details, state.videoId)?.let { video ->
                    state.details?.let { beginQuick(it.type, it.id, video.id, startOver = true) }
                } }, pictureInPicture = pictureInPicture, onPictureInPicture = onPictureInPicture)
            else PaneEntrance(pane, animate = pane == "details" || pane == "streams") {
              when (pane) {
                "preparing" -> Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
                    CinemaText("Getting your video ready", heading = true)
                    CinemaText("Refreshing sources from your last provider…", muted = true)
                    Spacer(Modifier.height(20.dp))
                    CinemaAction("Cancel", onClick = ::back)
                }
                "imports" -> ImportsScreen(imports, ::back)
                "addons" -> AddonScreen(core, addonController, television, incomingLink, onLinkConsumed, ::leaveAddons)
                "details" -> holder.SaveableStateProvider("details:${state.metaId}") { DetailScreen(state, model, ::back, onClearProgress = ::clearProgress, onQuickPlay = { type, video, over -> state.metaId?.let { beginQuick(type, it, video, over) } }, onStreams = ::streams) }
                "streams" -> holder.SaveableStateProvider("streams:${state.videoId}") { StreamPickerScreen(state, model, ::back, onSelect = { selection ->
                    quick.cancel()
                    selection.stream.addonKey.takeIf { it.matches(Regex("[0-9a-f]{64}")) }?.let { key ->
                        player.updatePreferences(player.state.value.preferences.copy(preferredAddonKey = key))
                    }
                    imports.clearPlayback(); player.play(selection); pane = "player" }, onSetupProvider = { openAddons("streams") }) }
                else -> {
                    val content: @Composable () -> Unit = {
                        PaneEntrance(section) {
                            holder.SaveableStateProvider(section) {
                                when (section) {
                                    "Home" -> HomeScreen(state, model, ::open, onResume = ::resume,
                                        resetFocus = homeRailRequested) { openAddons() }
                                    "Search" -> SearchScreen(state, model, ::open, onAddons = { openAddons() },
                                        entryFocusRequest = searchEntryRequested, onEntryFocusHandled = { searchEntryRequested = false })
                                    "Library" -> LibraryScreen(state, model, ::open, onResume = ::resume, onClearProgress = ::clearProgress,
                                        onBrowseHome = { navigate("Home"); if (television) homeRailRequested = true })
                                    else -> SettingsScreen(onAddons = { restoreManageAddons = television; openAddons() },
                                        onImports = { imports.refresh(); pane = "imports" }, restoreManageAddons = restoreManageAddons,
                                        onFocusRestored = { restoreManageAddons = false })
                                }
                            }
                        }
                    }
                    if (television) Row(Modifier.fillMaxSize().padding(28.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                        Column(Modifier.width(156.dp).fillMaxHeight().onFocusChanged { railHasFocus = it.hasFocus }
                            .focusGroup().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Text("KLEER", color = CinemaMint, fontSize = 25.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp)
                            Spacer(Modifier.height(12.dp))
                            railItems.forEach { name ->
                                CinemaAction(name, Modifier.fillMaxWidth().focusRequester(railFocus.getValue(name))
                                    .onPreviewKeyEvent { event ->
                                        if (name == "Search" && section == "Search" && event.key == Key.DirectionRight) {
                                            if (event.type == KeyEventType.KeyDown) searchEntryRequested = true
                                            true
                                        } else false
                                    }, selected = section == name) { navigate(name) }
                            }
                            LaunchedEffect(Unit) {
                                if (section != "Settings" || !restoreManageAddons) railFocus.getValue(section).requestFocus()
                            }
                        }
                        Box(Modifier.weight(1f).fillMaxHeight().focusProperties {
                            exit = { direction ->
                                if (direction == FocusDirection.Left) railFocus.getValue(section) else FocusRequester.Default
                            }
                        }.focusGroup()) { content() }
                    } else BoxWithConstraints(Modifier.fillMaxSize()) {
                        val compactHeight = maxHeight < 480.dp && maxWidth > 540.dp
                        Row(Modifier.fillMaxSize()) {
                            if (compactHeight) PhoneNavigation(section, ::navigate, rail = true)
                            Column(Modifier.weight(1f).fillMaxHeight()) {
                                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("KLEER", color = CinemaMint, fontSize = 23.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp)
                                    TextButton(onClick = { navigate("Addons") }) { Text("Addons") }
                                }
                                Box(Modifier.weight(1f)) { content() }
                                if (!compactHeight) PhoneNavigation(section, ::navigate)
                            }
                        }
                    }
                }
              }
            }
        }
    }
}

/** Keep only the active destination composed, so outgoing focus and media cannot survive a fade. */
@Composable private fun PaneEntrance(destination: String, animate: Boolean = true, content: @Composable () -> Unit) {
    key(destination) {
        val opacity = remember { Animatable(if (animate) 0f else 1f) }
        LaunchedEffect(Unit) { if (animate) opacity.animateTo(1f, tween(160)) }
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = opacity.value }) { content() }
    }
}

@Composable private fun SettingsScreen(onAddons: () -> Unit, onImports: () -> Unit,
    restoreManageAddons: Boolean = false, onFocusRestored: () -> Unit = {}) {
    val listState = rememberLazyListState()
    val addonsFocus = remember { FocusRequester() }
    LaunchedEffect(restoreManageAddons) {
        if (restoreManageAddons) {
            listState.scrollToItem(4)
            withFrameNanos { }
            addonsFocus.requestFocus()
            onFocusRestored()
        }
    }
    LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        item { CinemaText("Settings & about", heading = true) }
        item { CinemaText("Private, on this device", heading = true); CinemaText("Your addons, saved titles and playback progress are stored locally. Account sync is not available in this build.", muted = true) }
        item { CinemaText("Playback", heading = true); CinemaText("Direct HTTP(S) and torrent video use the device player. Audio and subtitle tracks are selected during playback. External-player and casting support are not available in this build.", muted = true) }
        item { CinemaText("Your files", heading = true); CinemaAction("Open torrent", onClick = onImports) }
        item { CinemaText("Addons", heading = true); CinemaText("Manage catalog and source providers, their order and configuration.", muted = true); CinemaAction("Manage addons", Modifier.focusRequester(addonsFocus), onClick = onAddons) }
        item { CinemaText("Kleer · 0.1.0", muted = true) }
    }
}

/** Terminate playback while returning to the still-open episode source picker. */
internal fun stopPlaybackForSourcePicker(player: PlaybackController, model: BrowseViewModel) {
    val failed = player.state.value.phase == PlaybackPhase.FAILED
    model.resumeAt(player.stopForSourcePicker())
    if (failed) model.retryStreams()
}
