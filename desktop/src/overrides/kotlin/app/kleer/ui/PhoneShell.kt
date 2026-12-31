// Desktop override of app/src/main/java/app/kleer/ui/PhoneShell.kt: multiplatform ViewModel factories (KClass).
package app.kleer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.compose.viewModel
import app.kleer.addons.*
import app.kleer.browse.*
import app.kleer.core.AddonInfo
import app.kleer.core.CoreFacade
import app.kleer.core.CoreCommand
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import app.kleer.core.CoreCommandResult
import app.kleer.core.LibraryEntry
import app.kleer.core.MediaItem
import app.kleer.core.SelectedStream
import app.kleer.playback.*
import app.kleer.player.PlayerScreen
import app.kleer.player.PlayerPreparingLayer
import app.kleer.player.FINDING_SOURCE_STATUS
import app.kleer.player.LOADING_STATUS
import androidx.compose.ui.graphics.graphicsLayer
import app.kleer.player.PlaybackSettingsRuntime
import app.kleer.imports.*

@Composable fun PhoneShell(core: CoreFacade, incomingLink: String?, onLinkConsumed: () -> Unit,
    incomingImport: ImportInput? = null, onImportConsumed: () -> Unit = {}, openPlayerRequest: Int = 0,
    pictureInPicture: Boolean = false, onPictureInPicture: (() -> Unit)? = null) = BrowseShell(core, false, incomingLink, onLinkConsumed, incomingImport, onImportConsumed, openPlayerRequest, pictureInPicture, onPictureInPicture)

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable internal fun BrowseShell(core: CoreFacade, television: Boolean, incomingLink: String?, onLinkConsumed: () -> Unit,
    incomingImport: ImportInput? = null, onImportConsumed: () -> Unit = {}, openPlayerRequest: Int = 0, pictureInPicture: Boolean = false, onPictureInPicture: (() -> Unit)? = null,
    incomingResume: Pair<String, String>? = null, onResumeConsumed: () -> Unit = {}) {
    val recentSearchContext = LocalContext.current.applicationContext
    val model: BrowseViewModel = viewModel(factory = remember(core) { object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: kotlin.reflect.KClass<T>, extras: CreationExtras): T =
            BrowseViewModel(core, androidx.lifecycle.SavedStateHandle(), PreferencesRecentSearchStore(recentSearchContext)) as T
    } })
    val state by model.state.collectAsState()
    val quick: QuickPlayController = viewModel(factory = remember(core) { object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: kotlin.reflect.KClass<T>, extras: CreationExtras): T = QuickPlayController(core) as T
    } })
    val quickState by quick.state.collectAsState()
    val context = LocalContext.current
    val importsModel: ImportsViewModel = viewModel(factory = remember(core) { object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: kotlin.reflect.KClass<T>, extras: CreationExtras): T = ImportsViewModel(context.applicationContext, core) as T
    } })
    val imports = importsModel.controller
    val importState by imports.state.collectAsState()
    val player = remember(core) { PlaybackRuntime.controller(context, core) }
    // Only the progress-persistence warning needs playback here. Reading the whole state recomposed the entire shell
    // on every half-second position tick.
    val playbackWarnings by remember(player) {
        player.state.map { PlaybackState(progressFailure = it.progressFailure, canRetryProgress = it.canRetryProgress) }
            .distinctUntilChanged()
    }.collectAsState(player.state.value.let { PlaybackState(progressFailure = it.progressFailure, canRetryProgress = it.canRetryProgress) })
    // When a source cannot be played, the player asks here for the next one of the same video.
    DisposableEffect(player, model) {
        val offer: (AlternativeRequest) -> SelectedStream? = { request ->
            nextSource(model.state.value, request) { stream -> compatibilityNote(streamTraits(stream), DeviceVideoSupport.current()) == null }
        }
        player.alternativeSource = offer
        onDispose { if (player.alternativeSource === offer) player.alternativeSource = null }
    }
    val playbackSettings = remember(core) { PlaybackSettingsRuntime.coordinator(context, core) }
    val playbackSettingsState by playbackSettings.state.collectAsState()
    val scope = rememberCoroutineScope()
    val motion = LocalMotion.current
    val addonController: AddonController = viewModel(factory = remember(core) { object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: kotlin.reflect.KClass<T>, extras: CreationExtras): T = AddonController(core) as T
    } })
    var section by rememberSaveable { mutableStateOf("Home") }
    // Account sign-in, sync and profiles, as on Android (issue #77).
    val accountSync = remember(core) { app.kleer.account.AccountRuntime.sync(core) }
    LaunchedEffect(accountSync) { app.kleer.account.AccountRuntime.syncSoon() }
    // An account with several profiles asks who's watching when the app starts.
    val welcome = remember(core) {
        app.kleer.addons.AddonRuntime.takeFirstLaunch(core) && core.accountEmail.value == null &&
            incomingLink == null && incomingImport == null && incomingResume == null && openPlayerRequest == 0
    }
    var pane by rememberSaveable { mutableStateOf(when {
        accountSync.profiles.value.profiles.size > 1 -> "profiles"
        welcome -> "addons"
        else -> "root"
    }) }
    var preparationBack by rememberSaveable { mutableStateOf("root") }
    // Where the current playback was started from, so Back returns there instead of walking through screens never opened.
    var playbackOrigin by rememberSaveable { mutableStateOf("streams") }
    // Titles left behind by opening a related title ("type\nid"), so Back returns to each in turn.
    var titleTrail by rememberSaveable { mutableStateOf(listOf<String>()) }
    var addonReturnPane by rememberSaveable { mutableStateOf(if (welcome && pane == "addons") "welcome" else "root") }
    // Fresh TV title visits get a new saved-state key, so they start at the primary action while a return
    // from sources keeps the visit (and its episode focus and scroll). Phones keep one key per title.
    var visit by rememberSaveable { mutableIntStateOf(0) }
    val holder = rememberSaveableStateHolder()
    val railFocus = remember { RailItems.associate { it.name to FocusRequester() } }
    // Home opens on its content (the rail stays collapsed); every other section opens on the rail.
    var railHasFocus by remember { mutableStateOf(!television || section != "Home") }
    var contentHasFocus by remember { mutableStateOf(false) }
    var userNavigated by remember { mutableStateOf(false) }
    var shellHasFocus by remember { mutableStateOf(false) }
    // Focus anywhere on screen, including the toasts drawn over the panes.
    var screenHasFocus by remember { mutableStateOf(false) }
    // True while Home's own entry loop is still placing the first focus.
    var rootEntering by remember { mutableStateOf(false) }
    val sectionFocus = remember { RailItems.associate { it.name to FocusRequester() } }
    val contentFocus = sectionFocus.getValue(section)
    val focusManager = LocalFocusManager.current
    var phoneNavPx by remember { mutableIntStateOf(0) }
    var homeRailRequested by remember { mutableStateOf(false) }
    var searchEntryRequested by remember { mutableStateOf(false) }
    var enterSection by remember { mutableStateOf<String?>(null) }
    fun userInput() {
        userNavigated = true
        enterSection = null
        searchEntryRequested = false
    }
    // The Settings row that opened a full screen (Manage addons, Open torrent), focused again when Back returns there.
    var settingsReturn by rememberSaveable { mutableStateOf<String?>(null) }
    // The rail item that opened a full screen (Addons), focused again when Back returns there.
    var railReturn by rememberSaveable { mutableStateOf<String?>(null) }
    val accountScope = rememberCoroutineScope()
    val account = remember(core) { app.kleer.account.AccountController(accountScope, accountSync, television) }
    val accountEmail by core.accountEmail.collectAsState()
    val profilesScope = rememberCoroutineScope()
    val profiles = remember(core) { app.kleer.account.ProfilesController(profilesScope, accountSync) }
    val profilesState by profiles.state.collectAsState()
    val currentProfile = profilesState.list.currentProfile
    val accountState by account.state.collectAsState()
    // "Who's watching?" asked before anything else, when the app starts: there is nothing behind it.
    var profilesGate by rememberSaveable { mutableStateOf(pane == "profiles") }
    var profilesOpener by rememberSaveable { mutableStateOf<String?>(null) }
    fun openProfiles(opener: String? = null) {
        if (pane == "player" || pane == "preparing") return
        profilesGate = false
        profilesOpener = opener
        profiles.open()
        pane = "profiles"
    }
    LaunchedEffect(Unit) { if (pane == "profiles") profiles.open(gate = profilesGate) }
    LaunchedEffect(accountState.askWhoIsWatching) {
        if (accountState.askWhoIsWatching) { account.whoIsWatchingShown(); openProfiles() }
    }
    LaunchedEffect(profilesState.mustChoose, pane) {
        if (profilesState.mustChoose && pane != "profiles" && pane != "player" && pane != "preparing") openProfiles()
    }
    var homeScrolled by remember { mutableStateOf(false) }
    var preparingId by remember { mutableStateOf<String?>(null) }
    var preparingVideo by remember { mutableStateOf<String?>(null) }
    // The loading screen the viewer was watching when the player took it over (see handOver).
    var handoff by remember { mutableStateOf<LoadingLook?>(null) }
    val handoffAlpha = remember { Animatable(0f) }
    var handoffJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // The last loading look, by title and video: kept across a moment of missing details (see loadingLook).
    val lookMemory = remember { arrayOfNulls<Any>(2) }

    // Shell-level black, drawn only: soften the swap without a black frame. Playback stays outside every animated layer.
    val scrim = remember { Animatable(0f) }
    var leavingPlayer by remember { mutableStateOf(false) }
    fun revealPlayerChange(swap: () -> Unit) {
        if (motion.reduced) { swap(); return }
        // Dim briefly and swap in the same frame, then fade the new screen in. The swap is never deferred: a Back
        // pressed during a fade-out would otherwise act on the old pane while the delayed swap still happened.
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            scrim.snapTo(.22f)
            swap()
            withFrameNanos { }
            scrim.animateTo(0f, motion.tween(180, easing = Motion.Standard))
        }
    }

    /**
     * From the shell's loading screen to the player's, which looks the same: no dip to black between them. The shell's
     * copy stays drawn over the player for a moment while the player's artwork decodes, then fades, so the change is
     * the status line's words and nothing else.
     */
    fun handOver(look: LoadingLook, swap: () -> Unit) {
        handoffJob?.cancel()
        handoffJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                handoffAlpha.snapTo(1f)
                handoff = look
                swap()
                delay(HANDOFF_HOLD_MS)
                if (!motion.reduced) handoffAlpha.animateTo(0f, motion.tween(Motion.Medium, easing = Motion.Linear))
            } finally { handoff = null }
        }
    }
    fun loadingLook(): LoadingLook {
        val details = state.details?.takeIf { it.id == preparingId }
        val entry = state.library.firstOrNull { it.id == preparingId }
        // Only the title's own backdrop: a library entry knows just its poster, which would be swapped for the
        // backdrop the moment the title's details arrive (they load with the sources) and again at the hand-over.
        val fresh = LoadingLook(details?.let { it.background ?: it.poster }, details?.logo, details?.name ?: entry?.name.orEmpty(),
            details?.videos?.firstOrNull { it.id == preparingVideo }?.let(::episodeLabel))
        // Play reloads the title's details with its sources, so for a moment they are missing or partial: what was
        // already shown stays (seen on the TV as the backdrop and logo blinking out for a few frames).
        val key = "$preparingId/$preparingVideo"
        val held = (lookMemory[1] as LoadingLook?)?.takeIf { lookMemory[0] == key }
        val look = if (held == null) fresh else LoadingLook(fresh.backdrop ?: held.backdrop, fresh.logo ?: held.logo,
            fresh.title.ifBlank { held.title }, fresh.episode ?: held.episode)
        lookMemory[0] = key; lookMemory[1] = look
        return look
    }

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
        if (imports.consumeLaunch(selection)) { player.play(selection, playbackMetadata(null, selection), SourceChoice.PICKED_SLOW); revealPlayerChange { pane = "player" } }
    } }
    LaunchedEffect(Unit) {
        if (pane == "preparing" && !quickState.loading && quickState.result == null) pane = "root"
        if (pane in listOf("details", "streams", "player") && state.metaId == null && !imports.hasPlayback && player.state.value.phase == PlaybackPhase.IDLE) pane = "root"
        // Restored after the process was reclaimed: the player it remembers no longer exists. Open the title instead,
        // where Resume is the first action, rather than a stopped player.
        else if (pane == "player" && !imports.hasPlayback && player.state.value.phase == PlaybackPhase.IDLE) pane = "details"
    }
    LaunchedEffect(openPlayerRequest) {
        if (openPlayerRequest > 0 && player.state.value.phase !in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED)) pane = "player"
    }
    LaunchedEffect(state.discovering) { if (state.discovering) section = "Search" }
    // The board stays live in the core while a title or the player is open. Returning to it
    // needs no new catalog request. An explicit Home selection still refreshes the board.
    var boardAddons by remember { mutableStateOf<List<AddonInfo>?>(null) }
    fun loadHome() {
        boardAddons = state.addons
        model.openHome()
    }
    LaunchedEffect(state.addons, section, pane, state.discovering) {
        if (pane == "root" && section == "Home" && !state.discovering && boardAddons != state.addons) loadHome()
    }
    LaunchedEffect(quickState.result) {
        quickState.result?.let { result ->
            if (pane == "preparing" && quick.consume(result)) {
                model.adoptPlaybackTarget(result)
                val selection = result.selection
                if (selection != null) {
                    val look = loadingLook()
                    imports.clearPlayback(); player.play(selection, playbackMetadata(model.state.value.details, selection), SourceChoice.AUTOMATIC, resuming = true)
                    handOver(look) { pane = "player" }
                }
                else pane = if (model.state.value.details != null) "streams" else "details"
            }
        }
    }
    fun beginQuick(type: String, metaId: String, videoId: String, startOver: Boolean = false, bingeGroup: String? = null) {
        // A place taken out of Continue Watching is cleared before anything plays, never while it plays.
        model.commitClearProgress()
        // A request that replaces one still being prepared (another card on the TV home row) keeps where Back
        // returns to; otherwise Back would lead to the preparing page itself.
        if (pane != "preparing") {
            preparationBack = if (pane == "player") "details" else pane
            // A next episode started inside the player keeps the origin of the first one.
            if (pane != "player") playbackOrigin = pane
        }
        preparingId = metaId
        preparingVideo = videoId
        pane = "preparing"
        quick.prepare(type, metaId, videoId, startOver, bingeGroup) {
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
            // A dead link usually means every cached link from that addon is stale: fetch fresh ones.
            val stale = player.state.value.failure in setOf(PlaybackFailure.EXPIRED, PlaybackFailure.NOT_MEDIA)
            stopPlaybackForSourcePicker(player, model)
            if (stale) model.retryStreams()
            pane = "streams"
        } else {
            // Notification return may create a fresh Activity while the service owns playback.
            player.stop(); pane = "root"
        }
    }
    /** Leaving the player dips to black first, so the last video frame never hard-cuts to a screen. */
    fun leavePlayerThroughBlack() {
        if (leavingPlayer) return
        leavingPlayer = true
        revealPlayerChange { try { if (pane == "player") leavePlayer() } finally { leavingPlayer = false } }
    }
    fun leaveAddons() {
        if (pane != "addons") return // A second Back during the exit fade must not re-route.
        pane = if (addonReturnPane == "streams" && state.metaId != null && state.videoId != null) {
            model.retryStreams()
            "streams"
        } else "root"
        addonReturnPane = "root"
    }
    fun openAddons(returnPane: String = "root", fromRail: Boolean = false) {
        addonReturnPane = returnPane
        railReturn = if (television && fromRail && returnPane == "root") "Addons" else null
        pane = "addons"
    }
    /** Leaves "Who's watching?" with nothing switched: back to what opened it. */
    fun leaveProfiles() {
        if (pane != "profiles") return
        if (profilesOpener != "settings") settingsReturn = null
        profilesOpener = null
        pane = "root"
    }
    fun profileChosen(switched: Boolean) {
        if (pane != "profiles") return
        if (!switched && !profilesGate) { leaveProfiles(); return }
        // Someone else's Home (or the first screen of this run): nothing of the last place in the app carries over.
        profilesGate = false; profilesOpener = null; settingsReturn = null; railReturn = null
        section = "Home"; loadHome(); pane = "root"
    }
    fun back() {
        quick.cancel()
        when (pane) {
            "preparing" -> pane = preparationBack
            "player" -> {
                val target = playerBackTarget(playbackOrigin, imports.hasPlayback, player.state.value.phase == PlaybackPhase.FAILED,
                    state.details != null)
                if (target == null) leavePlayerThroughBlack()
                else if (!leavingPlayer) {
                    leavingPlayer = true
                    revealPlayerChange { try { if (pane == "player") { player.stop(); pane = target } } finally { leavingPlayer = false } }
                }
            }
            "imports" -> if (!imports.back()) { imports.cancel(); pane = "root" }
            "profiles" -> if (!profiles.back()) leaveProfiles()
            "account" -> {
                val step = account.state.value.step
                if (step == app.kleer.account.AccountStep.Start || step == app.kleer.account.AccountStep.SignedIn) pane = "root"
                else account.back()
            }
            "addons" -> leaveAddons()
            "streams" -> { player.stop(); pane = "details" }
            "details" -> {
                // A later View details should open the full title, not the shortcut's saved episode list.
                if (!television && model.state.value.startAtEpisodes) holder.removeState("details:${model.state.value.metaId}#$visit")
                val previous = titleTrail.lastOrNull()?.split('\n')?.takeIf { it.size == 2 }
                if (previous == null) { titleTrail = emptyList(); pane = "root" }
                else {
                    titleTrail = titleTrail.dropLast(1)
                    if (television) { holder.removeState("details:${previous[1]}#$visit"); visit++ }
                    model.openDetails(previous[0], previous[1])
                }
            }
            else -> pane = "root"
        }
    }
    // A phone tab root goes to Home before Back may leave the app.
    BackHandler(pane != "root" || (television && (section != "Home" || !railHasFocus)) || (!television && section != "Home")) {
        // Escape and mouse Back are dispatched by the window before the content sees the key.
        userInput()
        if (pane != "root") back()
        else if (!television) { section = "Home"; loadHome() }
        // Television: Back in a section's content goes to that section on the rail; Back on the rail goes Home.
        else if (section != "Home" && !railHasFocus) runCatching { railFocus.getValue(section).requestFocus() }
        else {
            if (section != "Home") { section = "Home"; loadHome() }
            homeRailRequested = true
        }
    }
    LaunchedEffect(enterSection, section, pane) {
        val target = enterSection ?: return@LaunchedEffect
        // Both sections exist during the fade. Target only the incoming content.
        withFrameNanos { }
        if (section == target && pane == "root" && enterSection == target) {
            runCatching { contentFocus.requestFocus() }
            enterSection = null
        }
    }
    LaunchedEffect(homeRailRequested, section, pane) {
        if (homeRailRequested && !television) homeRailRequested = false
        else if (homeRailRequested) {
            if (pane == "root" && section == "Home") {
                // Home clears its saved card focus for this explicit rail return. Wait for
                // that update before consuming the request, including when rows load later.
                withFrameNanos { }
                railFocus.getValue("Home").requestFocus()
            }
            homeRailRequested = false
        }
    }
    // Whatever the transition did to focus, the incoming TV screen must end up with some: if nothing holds focus once
    // the pane has settled, hand it to the first focusable item. The root pane has its own, richer entry (below).
    LaunchedEffect(pane) {
        if (television && pane != "root" && pane != "player") {
            delay(Motion.Long + 160L)
            if (!shellHasFocus && pane != "player") runCatching { focusManager.moveFocus(FocusDirection.Next) }
        }
    }
    // Focus can also vanish after a screen has settled: a focused card is removed from its row, or a focused toast
    // button times out. A remote cannot recover from that by itself, so once nothing has held focus for a moment,
    // hand it back to the content (or the rail). A dialog owns its own window, so this waits while one is open.
    val windowFocused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    // Recovery must never act while something holds focus: moving focus on from a control that has just, correctly,
    // been given it back is worse than the problem it solves.
    LaunchedEffect(screenHasFocus, shellHasFocus, windowFocused, pane, rootEntering) {
        if (!television || screenHasFocus || shellHasFocus || !windowFocused || rootEntering || pane == "player" || pane == "preparing") return@LaunchedEffect
        delay(Motion.Long + 700L)
        // Read again rather than trust that a change restarted this effect: after the player, focus came back within
        // the same busy frames and this still ran, moving focus on from Resume to Start over.
        if (screenHasFocus || shellHasFocus) return@LaunchedEffect
        if (pane == "root") {
            runCatching { contentFocus.requestFocus() }
            withFrameNanos { }
            if (!screenHasFocus && !shellHasFocus) runCatching { railFocus.getValue(section).requestFocus() }
        } else runCatching { focusManager.moveFocus(FocusDirection.Next) }
    }
    // The player may turn a phone to landscape; restore free rotation once playback (and any autoplay
    // hand-off through "preparing") is over.
    val shellActivity = androidx.compose.ui.platform.LocalContext.current.let { context ->
        generateSequence(context) { (it as? android.content.ContextWrapper)?.baseContext }.filterIsInstance<android.app.Activity>().firstOrNull()
    }
    val inPlayback = pane == "player" || pane == "preparing"
    LaunchedEffect(inPlayback) {
        if (!inPlayback && !television) shellActivity?.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        // A TV keeps the video's display mode while the next episode is being prepared; back among the browse
        // screens it gets its own mode back at once.
        if (!inPlayback) app.kleer.playback.releaseDisplayMode()
    }
    fun open(type: String, id: String, startAtEpisodes: Boolean = false) {
        quick.cancel()
        if (type == "other" && id.startsWith("kleer-import:")) { pane = "imports"; imports.reopen(id) }
        else {
            // A new TV visit starts with the primary action. Sources return through back(),
            // retaining the episode and scroll state from the current visit.
            if (television) {
                // The previous visit is not composed any more (or is fading out under its own key).
                holder.removeState("details:$id#$visit")
                visit++
            }
            val current = model.state.value
            val from = current.details?.takeIf { pane == "details" && it.id == current.metaId && it.id != id }
            titleTrail = if (from == null) emptyList() else (titleTrail + "${from.type}\n${from.id}").takeLast(12)
            // A fresh request for episodes takes precedence over a phone's last visit to this title.
            if (!television && startAtEpisodes) holder.removeState("details:$id#$visit")
            model.openDetails(type, id, startAtEpisodes)
            pane = "details"
        }
    }
    fun streams(type: String, id: String) { quick.cancel(); model.commitClearProgress(); model.openStreams(type, id); pane = "streams" }
    // A card on the TV home screen's Continue watching row: resume the title once the library has loaded,
    // or open its page when there is nothing left to resume.
    val resumeLibrary by rememberUpdatedState(state.library)
    LaunchedEffect(incomingResume) {
        val (type, id) = incomingResume ?: return@LaunchedEffect
        val entry = kotlinx.coroutines.withTimeoutOrNull(5_000) {
            snapshotFlow { resumeLibrary.firstOrNull { it.id == id && it.type == type } }.filterNotNull().first()
        }
        onResumeConsumed()
        val playingIt = pane == "player" && model.state.value.metaId == id && !imports.hasPlayback
        when {
            playingIt -> Unit
            entry?.canResume == true -> resume(entry)
            else -> open(type, id)
        }
    }
    fun navigate(name: String) {
        userInput()
        quick.cancel()
        // Selecting Search goes straight to the input. A catalog page has to close for that field to exist.
        searchEntryRequested = name == "Search"
        if (television && name != "Addons" && !searchEntryRequested) enterSection = name
        if (searchEntryRequested && state.discovering) model.search("")
        if (name == "Addons") openAddons(fromRail = true)
        else { section = name; if (name == "Home") loadHome() }
    }
    val topInset = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
    val sectionContent: @Composable (String, BrowseUiState) -> Unit = { s, state ->
        when (s) {
            "Home" -> HomeScreen(state, model, ::open, onResume = ::resume,
                onChooseEpisode = { open(it.type, it.id, startAtEpisodes = true) },
                resetFocus = homeRailRequested || railReturn != null, onScrolled = { homeScrolled = it }) { openAddons() }
            "Search" -> SearchScreen(state, model, ::open, onAddons = { openAddons() }, desktop = true,
                entryFocusRequest = searchEntryRequested, onEntryFocusHandled = { searchEntryRequested = false })
            "Library" -> LibraryScreen(state, model, ::open, onResume = ::resume, onClearProgress = ::clearProgress,
                onBrowseHome = { navigate("Home") })
            else -> SettingsScreen(onAddons = { openAddons(); settingsReturn = if (television) "addons" else null },
                onSetup = { openAddons("setup"); if (pane == "addons" && television) settingsReturn = "setup" },
                onImports = { imports.refresh(); settingsReturn = if (television) "imports" else null; pane = "imports" },
                restoreRow = settingsReturn, onFocusRestored = { settingsReturn = null }, playback = player,
                onAccount = { pane = "account" }, accountEmail = accountEmail,
                onProfiles = { openProfiles("settings") },
                profile = currentProfile?.let { RailProfile(it.name, it.color, profilesState.list.profiles.size > 1) })
        }
    }
    // Side and bottom insets belong to the shell. The top inset is per destination, so Home can bleed art under the status bar.
    Box(Modifier.fillMaxSize().background(CinemaBackground)
        .then(if (television) Modifier.onFocusChanged { screenHasFocus = it.hasFocus }
            .desktopNavigation() else Modifier).then(if (pictureInPicture) Modifier
        else Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)))) {
        Column(Modifier.fillMaxSize()) {
            if (!pictureInPicture) PersistenceWarnings(state.errors, playbackWarnings,
                retryProfile = { scope.launch { core.dispatch(CoreCommand.RetryProfilePersistence) } },
                retryLibrary = { scope.launch { core.dispatch(CoreCommand.RetryLibraryPersistence) } },
                retryProgress = player::retryProgress,
                playbackSettings = playbackSettingsState,
                retrySettingsRead = { playbackSettings.retryRead() },
                retrySettingsSave = playbackSettings::retrySave,
                modifier = if (television) Modifier.padding(top = 12.dp) else topInset)
            Box(Modifier.weight(1f).fillMaxWidth()
                .then(if (television) Modifier.onFocusChanged { shellHasFocus = it.hasFocus }.focusGroup() else Modifier)) {
                // Video owns its composition independently of navigation fades. A route change must
                // never retain another PlayerScreen or recreate its surface for an animation.
                if (pane == "player") Box(Modifier.fillMaxSize().then(if (television) Modifier else topInset)) {
                    // The browse model can still hold the previous title during a handoff or an import.
                    val playing by player.nowPlaying.collectAsState()
                    val series = state.details?.takeIf { !imports.hasPlayback && it.type == "series" &&
                        it.id == playing?.metaId && state.videoId == playing?.videoId }
                    PlayerScreen(player, onChooseSource = ::leavePlayerThroughBlack,
                        onRefreshSources = if (imports.hasPlayback || state.details == null || state.videoId == null) null else {
                            { stopPlaybackForSourcePicker(player, model); model.retryStreams(); revealPlayerChange { pane = "streams" } }
                        },
                        onStopPlayback = {
                            if (imports.hasPlayback) { returnImport(); pane = "imports" }
                            else { player.stop(); pane = if (state.details != null) "details" else "root" }
                            app.kleer.account.AccountRuntime.syncSoon(1_500)
                        },
                        television = television, title = if (imports.hasPlayback) "" else state.details?.name.orEmpty(),
                        episodeLabel = if (imports.hasPlayback) null else state.details?.videos?.firstOrNull { it.id == state.videoId }?.let(::episodeLabel),
                        backdrop = if (imports.hasPlayback) null else state.details?.let { it.background ?: it.poster },
                        logo = if (imports.hasPlayback) null else state.details?.logo,
                        skipLookup = series?.let { details ->
                            details.videos.firstOrNull { it.id == state.videoId }?.let { video ->
                                app.kleer.player.SkipLookup.of(details.type, details.id, video.season, video.episode)
                            }
                        },
                        nextEpisodeLabel = nextEpisode(series, state.videoId)?.let(::episodeLabel),
                        onNextEpisode = { nextEpisode(state.details, state.videoId)?.let { video ->
                            state.details?.let { beginQuick(it.type, it.id, video.id, startOver = true, bingeGroup = player.currentBingeGroup) }
                        } }, pictureInPicture = pictureInPicture, onPictureInPicture = onPictureInPicture,
                        episodes = if (imports.hasPlayback) emptyList() else seasonEpisodes(state.details, state.videoId),
                        seasons = if (imports.hasPlayback) emptyList() else playerSeasons(state.details, state.videoId),
                        seasonLabel = if (imports.hasPlayback) null
                            else state.details?.videos?.firstOrNull { it.id == state.videoId }?.season?.let(::seasonLabel),
                        previousEpisodeLabel = if (imports.hasPlayback) null else previousEpisode(state.details, state.videoId)?.let(::episodeLabel),
                        onPlayEpisode = { videoId -> state.details?.let {
                            beginQuick(it.type, it.id, videoId, startOver = true, bingeGroup = player.currentBingeGroup)
                        } },
                        onPreviousEpisode = { previousEpisode(state.details, state.videoId)?.let { video ->
                            state.details?.let { beginQuick(it.type, it.id, video.id, startOver = true, bingeGroup = player.currentBingeGroup) }
                        } })
                    handoff?.let { look ->
                        // The player's own words and its focused Cancel, so the fade shows no second chip or button.
                        PlayerPreparingLayer(look.backdrop, look.logo, look.title, look.episode, LOADING_STATUS, {},
                            interactive = false, pictureInPicture = pictureInPicture,
                            modifier = Modifier.graphicsLayer { alpha = handoffAlpha.value }.inert(true),
                            cancelLooksFocused = television)
                    }
                }
                else PaneHost(pane) { destination ->
                    Box(Modifier.fillMaxSize().then(if (television || destination == "root") Modifier else topInset)) {
                        when (destination) {
                            "preparing" -> {
                                val look = frozenWhileExiting(loadingLook())
                                // Cancel is the screen's only control, so on a TV it is drawn focused from the first frame:
                                // from the player (Next episode) focus lands a frame or two after the screen appears.
                                PlayerPreparingLayer(look.backdrop, look.logo, look.title, look.episode, FINDING_SOURCE_STATUS, ::back,
                                    interactive = !isExiting(), pictureInPicture = pictureInPicture,
                                    cancelLooksFocused = television)
                            }
                            "imports" -> ImportsScreen(imports, ::back)
                            "profiles" -> app.kleer.account.ProfilesScreen(profiles, onChosen = ::profileChosen,
                                beforeSwitch = { quick.cancel(); player.stop() },
                                onLeave = if (profilesGate || profilesState.mustChoose) null else ::leaveProfiles)
                            "account" -> app.kleer.account.AccountScreen(account) { pane = "root" }
                            "addons" -> AddonScreen(core, addonController, television, incomingLink, onLinkConsumed, ::leaveAddons,
                                entry = app.kleer.addons.AddonEntry.from(addonReturnPane), desktop = true,
                                onSignIn = { addonReturnPane = "root"; pane = "account" })
                            "details" -> {
                                val shown = frozenWhileExiting(state)
                                // Read the model directly: the collected state can trail a navigation by one frame.
                                val key = remember { "details:${model.state.value.metaId}#$visit" }
                                holder.SaveableStateProvider(key) { DetailScreen(shown, model, ::back, onClearProgress = ::clearProgress, onQuickPlay = { type, video, over -> state.metaId?.let { beginQuick(type, it, video, over) } }, onStreams = ::streams, onOpenTitle = ::open) }
                            }
                            "streams" -> {
                                val shown = frozenWhileExiting(state)
                                val key = remember { "streams:${model.state.value.videoId}" }
                                holder.SaveableStateProvider(key) { StreamPickerScreen(shown, model, ::back, onSelect = { selection ->
                                    quick.cancel()
                                    selection.stream.addonKey.takeIf { it.matches(Regex("[0-9a-f]{64}")) }?.let { addonKey ->
                                        player.updatePreferences(player.state.value.preferences.copy(preferredAddonKey = addonKey))
                                    }
                                    playbackOrigin = "streams"
                                    imports.clearPlayback(); player.play(selection, playbackMetadata(shown.details, selection), pickedChoice(selection.stream), resuming = true); revealPlayerChange { pane = "player" } }, onSetupProvider = { openAddons("streams") }) }
                            }
                            else -> if (television) Box(Modifier.fillMaxSize()
                                .onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { userInput() }
                                .onPointerEvent(PointerEventType.Scroll, PointerEventPass.Initial) { userInput() }
                                .onPreviewKeyEvent { if (it.type == KeyEventType.KeyDown) userInput(); false }) {
                                // Composed before the content so its initial-focus request runs first and content focus
                                // restoration (Home's featured action, a restored card) can still win; zIndex keeps it on top.
                                TvRail(section, railFocus, ::navigate, onPreviewKey = { name, event ->
                                    if (name == "Search" && section == "Search" && event.key == Key.DirectionRight) {
                                        if (event.type == KeyEventType.KeyDown) searchEntryRequested = true
                                        true
                                    } else false
                                }, onFocusWithin = { railHasFocus = it }, contentFocus = contentFocus, modifier = Modifier.zIndex(1f),
                                    onItemFocused = { name -> if (name != "Home") userNavigated = true })
                                LaunchedEffect(Unit) {
                                    // Focus state left over from the previous visit to this pane says nothing about this one.
                                    contentHasFocus = false
                                    railHasFocus = false
                                    userNavigated = false
                                    val returnTo = railReturn
                                    if (returnTo != null) {
                                        // Back from a screen the rail opened: the rail item that opened it. Home's saved card
                                        // would otherwise take focus as it comes back.
                                        try {
                                            repeat(10) {
                                                if (railHasFocus || userNavigated) return@LaunchedEffect
                                                runCatching { railFocus.getValue(returnTo).requestFocus() }
                                                delay(100)
                                            }
                                        } finally { railReturn = null }
                                    } else if (section == "Home") {
                                        // Cold start (or a return to Home): land on the billboard, not on an expanded rail. Home's
                                        // content may still be loading, so keep offering focus until it takes it, or the user does.
                                        rootEntering = true
                                        try {
                                            // A placeholder may give focus back to the rail when the catalog
                                            // arrives. Sleep while focus is stable, and stop on any user input.
                                            kotlinx.coroutines.withTimeoutOrNull(15_000) {
                                                while (!userNavigated && section == "Home") {
                                                    if (contentHasFocus) {
                                                        snapshotFlow { !contentHasFocus || userNavigated || section != "Home" }.first { it }
                                                    } else {
                                                        runCatching { contentFocus.requestFocus() }
                                                        withFrameNanos { }
                                                        if (!contentHasFocus && !userNavigated && !railHasFocus) {
                                                            runCatching { railFocus.getValue("Home").requestFocus() }
                                                        }
                                                        if (!contentHasFocus && !userNavigated) delay(100)
                                                    }
                                                }
                                            }
                                        } finally { rootEntering = false }
                                        if (!contentHasFocus && !railHasFocus && !userNavigated) runCatching { railFocus.getValue(section).requestFocus() }
                                    } else if (section != "Settings" || settingsReturn == null) railFocus.getValue(section).requestFocus()
                                }
                                Box(Modifier.fillMaxSize().focusProperties {
                                    exit = { direction ->
                                        if (direction == FocusDirection.Left) railFocus.getValue(section) else FocusRequester.Default
                                    }
                                }.focusGroup()) {
                                    // The inner group remembers where focus was, so Right from the rail re-enters there (or at the
                                    // first item) even though the rail overlays the content and geometry alone cannot find the way.
                                    Box(Modifier.fillMaxSize().onFocusChanged { contentHasFocus = it.hasFocus }.focusGroup()) {
                                        SectionHost(section) { s ->
                                            val shown = frozenWhileExiting(state)
                                            val memory = remember { ContentFocusMemory() }
                                            // Home draws its art to the screen edge and keeps clear of the rail itself; other sections are padded.
                                            Box(Modifier.fillMaxSize().focusRequester(sectionFocus.getValue(s))
                                                .focusProperties { enter = { memory.entry() ?: FocusRequester.Default } }.focusGroup()
                                                .then(if (s == "Home") Modifier
                                                else Modifier.padding(start = TvRailCollapsed, end = 28.dp, top = 8.dp, bottom = 8.dp))) {
                                                CompositionLocalProvider(LocalRailInset provides if (s == "Home") TvRailCollapsed else 0.dp,
                                                    LocalSectionRail provides railFocus.getValue(s), LocalContentFocusMemory provides memory) {
                                                    holder.SaveableStateProvider(s) { sectionContent(s, shown) }
                                                }
                                            }
                                        }
                                    }
                                }
                            } else BoxWithConstraints(Modifier.fillMaxSize()) {
                                val compactHeight = maxHeight < 480.dp && maxWidth > 540.dp
                                // Landscape has no logo bar: Addons and the profile are in the side rail instead.
                                val barHeight = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + if (compactHeight) 0.dp else PhoneTopBarContent
                                // The toast must clear the bar, which is gone as soon as another pane replaces the tabs.
                                DisposableEffect(Unit) { onDispose { phoneNavPx = 0 } }
                                Row(Modifier.fillMaxSize()) {
                                    if (compactHeight) Box(Modifier.fillMaxHeight().then(topInset)) {
                                        PhoneNavigation(section, ::navigate, rail = true, onAddons = { navigate("Addons") },
                                            profile = currentProfile?.let { RailProfile(it.name, it.color) }, onProfile = { openProfiles("topbar") })
                                    }
                                    Column(Modifier.weight(1f).fillMaxHeight()) {
                                        Box(Modifier.weight(1f).fillMaxWidth()) {
                                            SectionHost(section) { s ->
                                                val shown = frozenWhileExiting(state)
                                                Box(Modifier.fillMaxSize().padding(top = if (s == "Home") 0.dp else barHeight)) {
                                                    holder.SaveableStateProvider(s) { sectionContent(s, shown) }
                                                }
                                            }
                                            if (!compactHeight) CinemaTopBar(scrolled = section != "Home" || homeScrolled, onAddons = { navigate("Addons") },
                                                profile = currentProfile?.let { RailProfile(it.name, it.color) }, onProfile = { openProfiles("topbar") },
                                                modifier = Modifier.align(Alignment.TopCenter))
                                        }
                                        if (!compactHeight) Box(Modifier.onSizeChanged { phoneNavPx = it.height }) { PhoneNavigation(section, ::navigate) }
                                        else SideEffect { phoneNavPx = 0 }
                                    }
                                }
                            }
                        }
                    }
                }
                // Library removal is a toast over the content: it never shoves layout, and Undo stays reachable.
                val removed = if (!pictureInPicture && pane != "player") state.removedFromLibrary else null
                var undoFocused by remember { mutableStateOf(false) }
                LaunchedEffect(removed, undoFocused) {
                    if (removed != null && !undoFocused) { delay(8_000); model.dismissLibraryUndo() }
                }
                CinemaToast(removed != null, "Removed ${removed?.name.orEmpty()}",
                    Modifier.align(if (television) Alignment.BottomStart else Alignment.BottomCenter)
                        .padding(if (television) PaddingValues(start = TvRailCollapsed + 20.dp, bottom = 27.dp)
                            else PaddingValues(16.dp, 16.dp, 16.dp, 16.dp + with(LocalDensity.current) { phoneNavPx.toDp() }))) {
                    CinemaButton("Undo", { model.undoLibraryRemoval() }, Modifier.onFocusChanged { undoFocused = it.hasFocus },
                        variant = ButtonVariant.Primary, size = ButtonSize.Compact)
                    CinemaIconButton(Icons.Default.Close, "Dismiss", { model.dismissLibraryUndo() }, variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
                }
                // Continue Watching removal has the same Undo; its place is cleared once the toast has gone.
                val cleared = if (!pictureInPicture && pane != "player") state.clearedProgress else null
                var clearUndoFocused by remember { mutableStateOf(false) }
                LaunchedEffect(cleared, clearUndoFocused) {
                    if (cleared != null && !clearUndoFocused) { delay(8_000); model.commitClearProgress() }
                }
                CinemaToast(cleared != null, "Removed ${cleared?.name.orEmpty()} from Continue Watching",
                    Modifier.align(if (television) Alignment.BottomStart else Alignment.BottomCenter)
                        .padding(if (television) PaddingValues(start = TvRailCollapsed + 20.dp, bottom = 27.dp)
                            else PaddingValues(16.dp, 16.dp, 16.dp, 16.dp + with(LocalDensity.current) { phoneNavPx.toDp() }))) {
                    CinemaButton("Undo", { model.undoClearProgress() }, Modifier.onFocusChanged { clearUndoFocused = it.hasFocus }
                        .actionDescription("Put ${cleared?.name.orEmpty()} back in Continue Watching"),
                        variant = ButtonVariant.Primary, size = ButtonSize.Compact)
                    CinemaIconButton(Icons.Default.Close, "Dismiss", { model.commitClearProgress() }, variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
                }
                Box(Modifier.matchParentSize().drawBehind { if (scrim.value > 0f) drawRect(Color.Black, alpha = scrim.value) })
            }
        }
    }
}

/**
 * Title, episode and artwork for the notification, lock screen and TV Now Playing card, and the length the video
 * should roughly have: a film's runtime, or a series' episode runtime for a numbered episode (specials vary too much).
 */
internal fun playbackMetadata(details: MediaItem?, selection: SelectedStream): PlaybackMetadata {
    selection.importedMedia?.let { return PlaybackMetadata(title = it.name) }
    val current = details?.takeIf { it.id == selection.metaId || it.id == selection.videoId || it.videos.any { v -> v.id == selection.videoId } }
    val video = current?.videos?.firstOrNull { it.id == selection.videoId }
    val expected = when {
        current == null -> null
        current.type == "movie" && selection.type == "movie" -> runtimeMs(current.runtime)
        current.type == "series" && (video?.season ?: 0) > 0 -> runtimeMs(current.runtime)
        else -> null
    }
    return PlaybackMetadata(current?.name, video?.let(::episodeLabel), current?.background ?: current?.poster, expected)
}

/**
 * Where Back from the player goes directly, or null for the source picker. Playback started by Resume or Play on Home,
 * Library or a title page returns there; a failed stream still needs the picker, and imports have their own screen.
 */
internal fun playerBackTarget(origin: String, importPlayback: Boolean, failed: Boolean, hasDetails: Boolean): String? = when {
    importPlayback || failed -> null
    origin == "root" -> "root"
    origin == "details" && hasDetails -> "details"
    else -> null
}

/** Terminate playback while returning to the still-open episode source picker. */
internal fun stopPlaybackForSourcePicker(player: PlaybackController, model: BrowseViewModel) {
    val failed = player.state.value.phase == PlaybackPhase.FAILED
    model.resumeAt(player.stopForSourcePicker())
    if (failed) model.retryStreams()
}

/** What the loading screen shows of the title being started. */
internal data class LoadingLook(val backdrop: String?, val logo: String?, val title: String, val episode: String?)

/** How long the shell's loading screen stays over the player's identical one before it fades: a few frames for its artwork. */
private const val HANDOFF_HOLD_MS = 200L
