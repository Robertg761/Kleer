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

@Composable fun PhoneShell(core: CoreFacade, incomingLink: String?, onLinkConsumed: () -> Unit) = BrowseShell(core, false, incomingLink, onLinkConsumed)

@Composable internal fun BrowseShell(core: CoreFacade, television: Boolean, incomingLink: String?, onLinkConsumed: () -> Unit) {
    val model: BrowseViewModel = viewModel(factory = remember(core) { object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T = BrowseViewModel(core) as T
    } })
    val state by model.state.collectAsState()
    val context = LocalContext.current
    val player = remember(core) { PlaybackRuntime.controller(context, core) }
    val playbackState by player.state.collectAsState()
    val scope = rememberCoroutineScope()
    val addonController = remember(core) { AddonController(core) }
    var section by rememberSaveable { mutableStateOf("Home") }
    var pane by rememberSaveable { mutableStateOf("root") }
    val holder = rememberSaveableStateHolder()
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(incomingLink) { if (incomingLink != null) { player.stop(); pane = "addons" } }
    LaunchedEffect(Unit) { if (pane in listOf("details", "streams", "player") && state.metaId == null) pane = "root" }
    LaunchedEffect(state.discovering) { if (state.discovering) section = "Search" }
    LaunchedEffect(state.addons) { if (section == "Home") model.openHome() }
    fun back() {
        when (pane) {
            "player" -> { stopPlaybackForSourcePicker(player, model); pane = "streams" }
            "streams" -> { player.stop(); pane = "details" }
            else -> pane = "root"
        }
    }
    BackHandler(pane != "root", ::back)
    fun open(type: String, id: String) { model.openDetails(type, id); pane = "details" }
    fun streams(type: String, id: String) { model.openStreams(type, id); pane = "streams" }
    val destinations = listOf("Home", "Search", "Library", "Addons", "Settings")
    val navigation: @Composable () -> Unit = {
        // Phone navigation is composed lazily; request focus only with its attached controls.
        LaunchedEffect(pane, section) { firstFocus.requestFocus() }
        destinations.forEach { name ->
            CinemaAction(if (section == name) "• $name" else name, if (section == name) Modifier.focusRequester(firstFocus) else Modifier) {
                if (name == "Addons") pane = "addons"
                else { section = name; if (name == "Home") model.openHome() }
            }
        }
    }
    Column(Modifier.fillMaxSize().background(CinemaBackground).safeDrawingPadding()) {
        PersistenceWarnings(state.errors, playbackState,
            retryProfile = { scope.launch { core.dispatch(CoreCommand.RetryProfilePersistence) } },
            retryLibrary = { scope.launch { core.dispatch(CoreCommand.RetryLibraryPersistence) } },
            retryProgress = player::retryProgress)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (pane) {
                "addons" -> AddonScreen(core, addonController, television, incomingLink, onLinkConsumed) { pane = "root" }
                "details" -> holder.SaveableStateProvider("details:${state.metaId}") { DetailScreen(state, model, ::back, ::streams) }
                "streams" -> holder.SaveableStateProvider("streams:${state.videoId}") { StreamPickerScreen(state, model, ::back) { selection -> player.play(selection); pane = "player" } }
                "player" -> PlayerScreen(player, onChooseSource = {
                    model.resumeAt(player.state.value.takeUnless { it.phase == PlaybackPhase.IDLE }?.positionMs)
                    pane = "streams"
                }, television = television)
                else -> {
                    val content: @Composable () -> Unit = {
                        holder.SaveableStateProvider(section) {
                            when (section) {
                                "Home" -> HomeScreen(state, model, ::open) { pane = "addons" }
                                "Search" -> SearchScreen(state, model, ::open)
                                "Library" -> LibraryScreen(state, model, ::open)
                                else -> SettingsScreen { pane = "addons" }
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

@Composable private fun SettingsScreen(onAddons: () -> Unit) {
    androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        item { CinemaText("Settings & about", heading = true) }
        item { CinemaText("Private, on this device", heading = true); CinemaText("Your addons, saved titles and playback progress are stored locally. Account sync is not available in this build.", muted = true) }
        item { CinemaText("Playback", heading = true); CinemaText("Direct HTTP(S) video uses the device player. Audio and subtitle tracks are selected during playback. Torrent, external-player and casting support are not available in this build.", muted = true) }
        item { CinemaText("Addons", heading = true); CinemaText("Manage catalog and source providers, their order and configuration.", muted = true); CinemaAction("Manage addons", onClick = onAddons) }
        item { CinemaText("Kleer · 0.1.0", muted = true) }
    }
}

/** Terminate playback while returning to the still-open episode source picker. */
internal fun stopPlaybackForSourcePicker(player: PlaybackController, model: BrowseViewModel) {
    player.pause()
    model.resumeAt(player.state.value.positionMs)
    player.stop()
}
