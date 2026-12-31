package app.kleer.ui

import androidx.activity.compose.BackHandler
import app.kleer.settings.collectAsState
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
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.ime
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.compose.viewModel
import app.kleer.addons.*
import app.kleer.browse.*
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
import app.kleer.features.FeatureToast

internal val PhoneShortcut = mutableStateOf<String?>(null)

@Composable fun PhoneShell(core: CoreFacade, incomingLink: String?, onLinkConsumed: () -> Unit,
    incomingImport: ImportInput? = null, onImportConsumed: () -> Unit = {}, openPlayerRequest: Int = 0,
    pictureInPicture: Boolean = false, onPictureInPicture: (() -> Unit)? = null) = BrowseShell(core, false, incomingLink, onLinkConsumed, incomingImport, onImportConsumed, openPlayerRequest, pictureInPicture, onPictureInPicture)

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable internal fun BrowseShell(core: CoreFacade, television: Boolean, incomingLink: String?, onLinkConsumed: () -> Unit,
    incomingImport: ImportInput? = null, onImportConsumed: () -> Unit = {}, openPlayerRequest: Int = 0, pictureInPicture: Boolean = false, onPictureInPicture: (() -> Unit)? = null,
    incomingResume: Pair<String, String>? = null, onResumeConsumed: () -> Unit = {}) {
    val recentSearchContext = LocalContext.current.applicationContext
    val model: BrowseViewModel = viewModel(factory = remember(core) { object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
            BrowseViewModel(core, extras.createSavedStateHandle(), PreferencesRecentSearchStore(recentSearchContext), recentSearchContext) as T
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
        @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T = AddonController(core) as T
    } })
    var section by rememberSaveable { mutableStateOf("Home") }
    val accountSync = remember(core) { app.kleer.account.AccountRuntime.sync(core) }
    // Like the big streaming apps: an account with several profiles asks who's watching when the app starts.
    val welcome = remember(core) {
        app.kleer.addons.AddonRuntime.takeFirstLaunch(core) && core.accountEmail.value == null &&
            incomingLink == null && incomingImport == null && incomingResume == null && openPlayerRequest == 0 &&
            PhoneShortcut.value == null && app.kleer.account.AccountRuntime.pendingTvCode.value == null
    }
    var pane by rememberSaveable { mutableStateOf(when {
        accountSync.profiles.value.profiles.size > 1 -> "profiles"
        welcome -> "addons"
        else -> "root"
    }) }
    var preparationBack by rememberSaveable { mutableStateOf("root") }
    // Where Back leads from the sources page. A Play that found nothing to start shows that page in place of the
    // player: Back then returns to the card that was pressed, not to a title page that was never opened.
    var streamsBack by rememberSaveable { mutableStateOf("details") }
    // Where the current playback was started from, so Back returns there instead of walking through screens never opened.
    var playbackOrigin by rememberSaveable { mutableStateOf("streams") }
    // Titles left behind by opening a related title ("type\nid"), so Back returns to each in turn.
    var titleTrail by rememberSaveable { mutableStateOf(listOf<String>()) }
    var addonReturnPane by rememberSaveable { mutableStateOf(if (welcome && pane == "addons") "welcome" else "root") }
    // Fresh TV title visits get a new saved-state key, so they start at the primary action while a return
    // from sources keeps the visit (and its episode focus and scroll). Phones keep one key per title.
    var visit by rememberSaveable { mutableIntStateOf(0) }
    val holder = rememberSaveableStateHolder()
    // The rail's sections, and the profile entry above them ("Profile").
    val railFocus = remember { (RailItems.map { it.name } + "Profile").associateWith { FocusRequester() } }
    // Home opens on its content (the rail stays collapsed); every other section opens on the rail.
    var railHasFocus by remember { mutableStateOf(!television || section != "Home") }
    // The rail entry the remote is on (an item's name, or "Profile").
    var railItem by remember { mutableStateOf<String?>(null) }
    var contentHasFocus by remember { mutableStateOf(false) }
    var userKeyed by remember { mutableStateOf(false) }
    var shellHasFocus by remember { mutableStateOf(false) }
    // Focus anywhere on screen, including the toasts drawn over the panes.
    var screenHasFocus by remember { mutableStateOf(false) }
    // True while Home's own entry loop is still placing the first focus.
    var rootEntering by remember { mutableStateOf(false) }
    val contentFocus = remember { FocusRequester() }
    val contentMemory = remember { ContentFocusMemory() }
    val focusManager = LocalFocusManager.current
    var phoneNavPx by remember { mutableIntStateOf(0) }
    var homeRailRequested by remember { mutableStateOf(false) }
    var searchEntryRequested by remember { mutableStateOf(false) }
    // Counts presses of Search on the rail or tab bar: each one opens a fresh search page (empty field at the top).
    var searchVisit by remember { mutableIntStateOf(0) }
    // A person's search opened from a cast name: where to go back to ("section\nquery\ntype\nid": the section the
    // title page was opened in, the title, and that section's search), the titles behind it, and the query whose first
    // result a remote lands on.
    var personReturn by rememberSaveable { mutableStateOf<String?>(null) }
    var personTrail by rememberSaveable { mutableStateOf(listOf<String>()) }
    // Set while the title pages a cast search returned to are showing: the section (and its search) they were opened
    // from, which Back from the last of them goes back to ("section\nquery").
    var titleOrigin by rememberSaveable { mutableStateOf<String?>(null) }
    var personLanding by remember { mutableStateOf<String?>(null) }
    // The Settings row that opened a full screen (Manage addons, Open torrent), focused again when Back returns there.
    var settingsReturn by rememberSaveable { mutableStateOf<String?>(null) }
    // Where Back from each open feature page goes (app.kleer.features), newest last: see FeatureReturn.
    var featureTrail by rememberSaveable { mutableStateOf(listOf<String>()) }
    val accountScope = rememberCoroutineScope()
    val account = remember(core) {
        app.kleer.account.AccountController(accountScope, app.kleer.account.AccountRuntime.sync(core), television)
    }
    val accountEmail by core.accountEmail.collectAsState()
    val profilesScope = rememberCoroutineScope()
    val profiles = remember(core) { app.kleer.account.ProfilesController(profilesScope, accountSync, app.kleer.features.kids.ProfileGuardRuntime.lock(context)) }
    val profilesState by profiles.state.collectAsState()
    val currentProfile = profilesState.list.currentProfile
    val accountState by account.state.collectAsState()
    // "Who's watching?" asked before anything else, when the app starts: there is nothing behind it, so Back leaves the app.
    var profilesGate by rememberSaveable { mutableStateOf(pane == "profiles") }
    // What opened it from inside the app ("rail", "settings"), so leaving it puts focus back on that control.
    var profilesOpener by rememberSaveable { mutableStateOf<String?>(null) }
    fun openProfiles(opener: String? = null) {
        if (pane == "player" || pane == "preparing") return
        profilesGate = false
        profilesOpener = opener
        profiles.open()
        pane = "profiles"
    }
    LaunchedEffect(Unit) { if (pane == "profiles") profiles.open(gate = profilesGate) }
    // A protected profile used last asks its PIN at start even when "Who's watching?" is skipped (app.kleer.features.kids).
    LaunchedEffect(Unit) {
        if (pane != "profiles" && app.kleer.features.kids.ProfileGuardRuntime.lockedAtStart(context, currentProfile?.id)) {
            profilesGate = true; profiles.open(gate = true); pane = "profiles"
        }
    }
    // Signed in just now to an account several people use.
    LaunchedEffect(accountState.askWhoIsWatching) {
        if (accountState.askWhoIsWatching) { account.whoIsWatchingShown(); openProfiles() }
    }
    // This device's profile was deleted on another device: it has to choose again before it records anything more.
    LaunchedEffect(profilesState.mustChoose, pane) {
        if (profilesState.mustChoose && pane != "profiles" && pane != "player" && pane != "preparing") openProfiles()
    }
    // A TV's sign-in QR code scanned with this phone opens Account at "Sign in this TV?".
    LaunchedEffect(account) {
        app.kleer.account.AccountRuntime.pendingTvCode.collect { code ->
            if (code != null) {
                app.kleer.account.AccountRuntime.pendingTvCode.value = null
                account.openTvLink(code)
                if (pane == "player" || pane == "preparing") return@collect
                section = "Settings"; pane = "account"
            }
        }
    }
    // The rail item that opened a full screen (Addons), focused again when Back returns there.
    var railReturn by rememberSaveable { mutableStateOf<String?>(null) }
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
    // Read the live gate again after any suspended lookup. Discard requests received while locked.
    fun profilesLocked() = pane == "profiles" || profiles.state.value.mustChoose
    LaunchedEffect(incomingLink) { if (incomingLink != null) {
        // An addon link installs for everyone on the account: never from a kids profile.
        if (profilesLocked()) { onLinkConsumed(); return@LaunchedEffect }
        app.kleer.features.kids.KidsGate.awaitReady()
        if (profilesLocked() || app.kleer.features.kids.KidsGate.refusesTool()) { onLinkConsumed(); return@LaunchedEffect }
        quick.cancel()
        if (imports.hasPlayback) returnImport() else player.stop()
        imports.cancel(); imports.clearPlayback()
        if (pane != "addons") addonReturnPane = if (pane == "streams") "streams" else "root"
        pane = "addons"
    } }
    LaunchedEffect(incomingImport) { incomingImport?.let { input ->
        // A shared link, magnet or torrent has no age rating: a kids profile never opens one.
        if (profilesLocked()) { onImportConsumed(); return@let }
        app.kleer.features.kids.KidsGate.awaitReady()
        if (profilesLocked() || app.kleer.features.kids.KidsGate.refusesTool()) { onImportConsumed(); return@let }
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
        // A feature page restored from an older run whose module is gone.
        if (pane in app.kleer.features.FeaturePaneRoutes && app.kleer.features.FeatureRegistry.paneForRoute(pane) == null) pane = "root"
    }
    LaunchedEffect(openPlayerRequest) {
        if (openPlayerRequest > 0 && player.state.value.phase !in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED)) pane = "player"
    }
    // Where a catalog or genre page was opened from, for Back: Home's "See all", or Search itself.
    var catalogFrom by rememberSaveable { mutableStateOf("Search") }
    LaunchedEffect(state.discovering) { if (state.discovering) { catalogFrom = section; section = "Search" } }
    LaunchedEffect(state.addons, section, pane, state.discovering) {
        if (pane == "root" && section == "Home" && !state.discovering) model.openHome()
    }
    var handoffPosition by rememberSaveable { mutableStateOf<Long?>(null) }
    LaunchedEffect(quickState.result) {
        quickState.result?.let { result ->
            if (pane == "preparing" && quick.consume(result)) {
                model.adoptPlaybackTarget(result)
                val selection = handoffPosition?.let { result.selection?.withResume(it) } ?: result.selection
                handoffPosition = null
                if (selection != null) {
                    val look = loadingLook()
                    imports.clearPlayback(); player.play(selection, playbackMetadata(model.state.value.details, selection), SourceChoice.AUTOMATIC, resuming = true)
                    handOver(look) { pane = "player" }
                }
                else if (model.state.value.details != null) { streamsBack = if (preparationBack == "root" || preparationBack in app.kleer.features.FeaturePaneRoutes) preparationBack else "details"; pane = "streams" }
                else { if (preparationBack in app.kleer.features.FeaturePaneRoutes) titleOrigin = preparationBack; pane = "details" }
            }
        }
    }
    fun beginQuick(type: String, metaId: String, videoId: String, startOver: Boolean = false, bingeGroup: String? = null, at: Long? = null) {
        // Every quick play (Continue watching, a feature page, the next episode) passes the kids gate too.
        if (app.kleer.features.kids.KidsGate.refuses(type, metaId)) return
        // A place taken out of Continue Watching is cleared before anything plays, never while it plays.
        model.commitClearProgress()
        // A request that replaces one still being prepared (another card on the TV home row) keeps where Back
        // returns to; otherwise Back would lead to the preparing page itself.
        if (pane != "preparing") {
            preparationBack = if (pane == "player") "details" else pane
            // A next episode started inside the player keeps the origin of the first one.
            if (pane != "player") playbackOrigin = pane
        }
        handoffPosition = at
        preparingId = metaId
        preparingVideo = videoId
        pane = "preparing"
        quick.prepare(type, metaId, videoId, startOver, bingeGroup) {
            player.stop()
            player.awaitStopped() == CoreCommandResult.Success
        }
    }
    fun resume(entry: LibraryEntry) {
        if (entry.type == "other" && entry.id.startsWith("kleer-import:")) {
            if (app.kleer.features.kids.KidsGate.refusesTool()) return
            pane = "imports"; imports.reopen(entry.id)
        }
        else beginQuick(entry.type, entry.id, entry.videoId ?: entry.id)
    }
    fun clearProgress(entry: LibraryEntry) {
        scope.launch {
            player.stop()
            if (player.awaitStopped() == CoreCommandResult.Success) model.clearProgress(entry)
        }
    }
    /** A feature's direct source (FeaturePaneEnv.playDirect): the player over the page; Back or Stop returns to it. */
    fun beginDirect(source: app.kleer.playback.DirectSource) {
        if (pane == "player" || pane == "preparing" || pane == "profiles") return
        quick.cancel()
        if (imports.hasPlayback) returnImport()
        imports.clearPlayback()
        playbackOrigin = pane
        player.playDirect(source)
        revealPlayerChange { pane = "player" }
    }
    fun leavePlayer() {
        if (player.directSource.value != null) { player.stop(); pane = directBackTarget(playbackOrigin); return }
        if (imports.hasPlayback) { returnImport(); pane = "imports" }
        else if (state.details != null && state.videoId != null) {
            // A dead link usually means every cached link from that addon is stale: fetch fresh ones.
            val stale = player.state.value.failure in setOf(PlaybackFailure.EXPIRED, PlaybackFailure.NOT_MEDIA)
            stopPlaybackForSourcePicker(player, model, refresh = stale)
            // Started from a feature page (FeaturePaneEnv.play): Back from the sources goes to that page.
            if (playbackOrigin in app.kleer.features.FeaturePaneRoutes) streamsBack = playbackOrigin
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
        if (app.kleer.features.kids.KidsGate.refusesTool()) return
        addonReturnPane = returnPane
        railReturn = if (television && fromRail && returnPane == "root") "Addons" else null
        pane = "addons"
    }
    /** Leaves "Who's watching?" with nothing switched: back to what opened it, with focus on the control that did. */
    fun leaveProfiles() {
        if (pane != "profiles") return
        if (television && profilesOpener == "rail") railReturn = "Profile"
        if (profilesOpener != "settings") settingsReturn = null
        profilesOpener = null
        pane = "root"
    }
    fun profileChosen(switched: Boolean) {
        // A switch can end after the viewer was taken elsewhere (a title opened from the TV's home screen): leave them there.
        if (pane != "profiles") return
        if (!switched && !profilesGate) { leaveProfiles(); return }
        // Someone else's Home (or the first screen of this run): nothing of the last place in the app carries over.
        profilesGate = false; profilesOpener = null; settingsReturn = null; railReturn = null
        section = "Home"; model.openHome(); pane = "root"
    }
    /**
     * Opens a feature page (app.kleer.features) over whatever shows; Back returns there. Does nothing for an unknown
     * id, over the player, "finding a source" or "Who's watching?", or when that page with that argument already shows.
     */
    fun openFeaturePane(id: String, argument: String? = null): Boolean {
        if (pane == "player" || pane == "preparing" || pane == "profiles" || app.kleer.features.FeatureRegistry.pane(id) == null) return false
        val base = app.kleer.features.featurePaneRoute(id, argument)
        if (pane in app.kleer.features.FeaturePaneRoutes && app.kleer.features.featurePaneBase(pane) == base) return true
        quick.cancel()
        val shown = model.state.value.details?.takeIf { pane == "details" && it.id == model.state.value.metaId }
        // A title still loading: keep the title it is, so Back comes to it and to what was behind it.
        val loading = model.state.value.metaId?.takeIf { pane == "details" && shown == null }
        val from = when {
            shown != null -> FeatureReturn(pane, shown.type, shown.id, visit, titleOrigin, titleTrail)
            loading != null -> FeatureReturn(pane, model.state.value.details?.type ?: model.openingType, loading, visit, titleOrigin, titleTrail)
            else -> FeatureReturn(pane, section = section.takeIf { pane == "root" })
        }
        // The same page opened again deeper in the trail (also through a title it opened) is its own visit, with its
        // own saved state: one past the highest visit of that page still behind.
        val behind = featureTrail.map(FeatureReturn::decode).flatMap { listOf(it.pane, it.titleOrigin) } + pane + titleOrigin
        val earlier = behind.filter { it != null && it in app.kleer.features.FeaturePaneRoutes && app.kleer.features.featurePaneBase(it) == base }
            .maxOfOrNull { it!!.substringAfter('#', "0").toIntOrNull()?.plus(1) ?: 1 } ?: 0
        featureTrail = (featureTrail + from.encode()).takeLast(12)
        val route = app.kleer.features.featurePaneRoute(id, argument, earlier)
        // A fresh visit starts at the top; a return from a title it opened keeps the page as it was.
        holder.removeState(route)
        pane = route
        return true
    }
    fun leaveFeaturePane() {
        // Left for good: its saved state (scroll, focus) is dropped.
        holder.removeState(pane)
        val to = featureTrail.lastOrNull()?.let(FeatureReturn::decode)
        featureTrail = featureTrail.dropLast(1)
        when {
            to == null -> pane = "root"
            to.pane == "details" -> {
                titleTrail = to.titleTrail; titleOrigin = to.titleOrigin
                if (to.type != null && to.id != null) {
                    if (television && to.visit != null) visit = to.visit
                    if (model.state.value.metaId != to.id) model.openDetails(to.type, to.id)
                }
                pane = "details"
            }
            to.pane in app.kleer.features.FeaturePaneRoutes && app.kleer.features.FeatureRegistry.paneForRoute(to.pane) == null -> pane = "root"
            else -> {
                // The section the page was opened from (a cast search in between moved to Search).
                if (to.pane == "root" && to.section != null && to.section != section) {
                    section = to.section
                    if (to.section == "Home") model.openHome()
                }
                pane = to.pane
            }
        }
    }
    fun back() {
        quick.cancel()
        when (pane) {
            "preparing" -> pane = preparationBack
            "player" -> {
                val target = if (player.directSource.value != null) directBackTarget(playbackOrigin) else playerBackTarget(playbackOrigin, imports.hasPlayback, player.state.value.phase == PlaybackPhase.FAILED,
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
            in app.kleer.features.FeaturePaneRoutes -> leaveFeaturePane()
            "streams" -> { player.stop(); pane = streamsBack; streamsBack = "details" }
            "details" -> {
                // A later View details should open the full title, not the shortcut's saved episode list.
                if (!television && model.state.value.startAtEpisodes) holder.removeState("details:${model.state.value.metaId}#$visit")
                val previous = titleTrail.lastOrNull()?.split('\n')?.takeIf { it.size >= 2 }
                if (previous == null) {
                    titleTrail = emptyList()
                    // A title a feature page opened: Back returns to that page.
                    val featureOrigin = titleOrigin?.takeIf { it in app.kleer.features.FeaturePaneRoutes }
                    titleOrigin?.split('\n')?.takeIf { it.size == 2 }?.let { (from, query) ->
                        when (from) {
                            "Home" -> { section = "Home"; model.openHome() }
                            "Search" -> model.search(query, remember = false)
                            else -> section = from
                        }
                    }
                    titleOrigin = null
                    pane = featureOrigin ?: "root"
                }
                else {
                    titleTrail = titleTrail.dropLast(1)
                    if (television) {
                        // Back to the title this one was opened from, as it was left: on the card that was pressed,
                        // not at the top of the page on Play. The page being left is forgotten.
                        holder.removeState("details:${model.state.value.metaId}#$visit")
                        val left = previous.getOrNull(2)?.toIntOrNull()
                        if (left != null) visit = left else { holder.removeState("details:${previous[1]}#$visit"); visit++ }
                    }
                    model.openDetails(previous[0], previous[1])
                }
            }
            else -> pane = "root"
        }
    }
    // A phone tab root goes to Home before Back may leave the app.
    // "Who's watching?" at start (or after this device's profile was deleted) has nothing behind it: Back is left to the
    // system there and leaves the app, as on the big streaming apps.
    // Raised to send a remote's focus into the page: the page a catalog was opened from takes focus back (its own
    // memory picks the tile or the card), and OK on a rail item enters its page.
    var catalogReturn by remember { mutableIntStateOf(0) }
    val backLeavesProfiles = pane == "profiles" && profilesState.backLeavesApp
    // Television: on Home's rail, Back leaves the app only from Home's own entry. On another entry (Addons or the profile
    // after Back from their screens, or one the remote moved to) it goes to Home's entry first.
    val homeRailElsewhere = television && section == "Home" && railHasFocus && railItem != null && railItem != "Home"
    BackHandler(!backLeavesProfiles && (pane != "root" || (television && (section != "Home" || !railHasFocus)) || homeRailElsewhere ||
        (!television && section != "Home"))) {
        if (pane != "root") back()
        else if (section == "Search" && personReturn != null && state.query.isNotBlank() && (!television || !railHasFocus)) {
            // Back to the title page, in the section it was opened in, with the titles behind it: Back from that page
            // used to land on the person's results again instead of where the title came from.
            personReturn?.split('\n')?.takeIf { it.size == 4 }?.let { (from, query, type, id) ->
                titleOrigin = if (from in app.kleer.features.FeaturePaneRoutes) from else "$from\n$query"
                titleTrail = personTrail
                model.openDetails(type, id); pane = "details"
            }
            personReturn = null; personTrail = emptyList()
        }
        // Close Discover before applying the phone's section-level Back behavior.
        else if (section == "Search" && state.discovering && (!television || !railHasFocus)) {
            if (catalogFrom == "Home") { section = "Home"; model.openHome() } else model.search("")
            catalogReturn++
        }
        else if (!television) { section = "Home"; model.openHome() }
        else {
            // A system Back can arrive without a preview key. Stop both the cold-start and section
            // entry attempts here, or a pending retry takes focus straight back off the rail.
            userKeyed = true
            catalogReturn = 0
            when {
                homeRailElsewhere -> runCatching { railFocus.getValue("Home").requestFocus() }
                section != "Home" && !railHasFocus -> runCatching { railFocus.getValue(section).requestFocus() }
                else -> {
                    if (section != "Home") { section = "Home"; model.openHome() }
                    homeRailRequested = true
                }
            }
        }
    }
    LaunchedEffect(catalogReturn) {
        if (catalogReturn > 0) repeat(12) { withFrameNanos { }; if (!contentHasFocus) runCatching { contentFocus.requestFocus() }; delay(60) }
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
        if (profilesLocked()) return
        // A kids profile refuses titles it may not show, whoever asked (app.kleer.features.kids.KidsGate).
        if (app.kleer.features.kids.KidsGate.refuses(type, id)) return
        quick.cancel()
        if (type == "other" && id.startsWith("kleer-import:")) { pane = "imports"; imports.reopen(id) }
        else {
            // A new TV visit starts with the primary action. Sources return through back(),
            // retaining the episode and scroll state from the current visit.
            val current = model.state.value
            val from = current.details?.takeIf { pane == "details" && it.id == current.metaId && it.id != id }
            // A title left for a related one keeps its visit, so Back finds the page as it was (see back()).
            titleTrail = if (from == null) emptyList() else (titleTrail + "${from.type}\n${from.id}\n$visit").takeLast(12)
            if (from == null) titleOrigin = null
            if (television) {
                // The previous visit is not composed any more (or is fading out under its own key).
                holder.removeState("details:$id#$visit")
                visit++
                holder.removeState("details:$id#$visit")
            }
            // A fresh request for episodes takes precedence over a phone's last visit to this title.
            if (!television && startAtEpisodes) holder.removeState("details:$id#$visit")
            model.openDetails(type, id, startAtEpisodes)
            pane = "details"
        }
    }
    fun streams(type: String, id: String) { if (app.kleer.features.kids.KidsGate.refuses(type, id)) return; quick.cancel(); model.commitClearProgress(); model.openStreams(type, id); streamsBack = "details"; pane = "streams" }
    // A card on the TV home screen's Continue watching row: resume the title once the library has loaded,
    // or open its page when there is nothing left to resume.
    val resumeLibrary by rememberUpdatedState(state.library)
    LaunchedEffect(incomingResume) {
        val (type, id) = incomingResume ?: return@LaunchedEffect
        if (profilesLocked()) { onResumeConsumed(); return@LaunchedEffect }
        app.kleer.features.kids.KidsGate.awaitReady()
        if (profilesLocked() || app.kleer.features.kids.KidsGate.refuses(type, id)) { onResumeConsumed(); return@LaunchedEffect }
        val entry = kotlinx.coroutines.withTimeoutOrNull(5_000) {
            snapshotFlow { resumeLibrary.firstOrNull { it.id == id && it.type == type } }.filterNotNull().first()
        }
        onResumeConsumed()
        if (profilesLocked()) return@LaunchedEffect
        val playingIt = pane == "player" && model.state.value.metaId == id && !imports.hasPlayback
        when {
            playingIt -> Unit
            entry?.canResume == true -> resume(entry)
            else -> open(type, id)
        }
    }
    /**
     * A cast name pressed on a title's page: Search for that person (their movies, then series). Back from those
     * results returns to the title's page, on the name that was pressed.
     */
    fun searchPerson(name: String) {
        quick.cancel()
        val current = model.state.value
        // A catalog page under Search is not restored: Back from the title then lands on Search itself.
        // A title already reached back through a cast search keeps the place it first came from.
        val fromPage = titleOrigin?.takeIf { it in app.kleer.features.FeaturePaneRoutes }
        val origin = when {
            // A title a feature page opened: Back from the results returns to the title, and Back again to the page.
            fromPage != null -> "$fromPage\n"
            else -> titleOrigin ?: "$section\n${if (section == "Search" && !current.discovering) current.query else ""}"
        }
        personReturn = current.details?.let { "$origin\n${it.type}\n${it.id}" }?.takeIf { it.split('\n').size == 4 }
        personTrail = titleTrail
        section = "Search"
        model.search(name)
        if (television) { personLanding = name.trim(); contentMemory.last = null }
        pane = "root"
    }
    // Asked from outside the app: a result chosen in the TV's own search, or "search for / play X on Kleer". A title
    // opens as from the TV's Continue watching row; "play X" shows Search for X, then the title X names (Back returns
    // to those results). See app.kleer.platform.
    LaunchedEffect(Unit) { app.kleer.platform.receivePlatformRequests { request ->
        if (profilesLocked()) return@receivePlatformRequests
        if (request is app.kleer.platform.PlatformRequest.OpenTitle && pane == "player" && !imports.hasPlayback &&
            model.state.value.metaId == request.id) return@receivePlatformRequests
        quick.cancel()
        if (pane == "player" || pane == "preparing") { if (imports.hasPlayback) returnImport() else player.stop() }
        personReturn = null; personTrail = emptyList()
        when (request) {
            is app.kleer.platform.PlatformRequest.OpenTitle -> open(request.type, request.id)
            is app.kleer.platform.PlatformRequest.Search, is app.kleer.platform.PlatformRequest.PlayBest -> {
                val query = (request as? app.kleer.platform.PlatformRequest.Search)?.query
                    ?: (request as app.kleer.platform.PlatformRequest.PlayBest).query
                titleOrigin = null; titleTrail = emptyList()
                section = "Search"
                model.search(query)
                if (television) { personLanding = query; contentMemory.last = null }
                pane = "root"
                if (request is app.kleer.platform.PlatformRequest.PlayBest) {
                    val match = app.kleer.platform.awaitPlayMatch(query, model.state)
                    if (match != null && section == "Search" && pane == "root" && model.state.value.query == query) {
                        open(match.type, match.id)
                        titleOrigin = "Search\n$query"
                    }
                }
            }
        }
    } }
    var quickSettings by remember(pane) { mutableStateOf(false) }
    fun navigate(name: String) {
        if (name == "Settings" && section == name && pane == "root") { quickSettings = true; return }
        quick.cancel()
        personReturn = null; titleOrigin = null
        if (name == "Addons") openAddons(fromRail = true)
        else {
            section = name
            if (name == "Home") model.openHome()
            if (name == "Search") {
                // Search always lands on the search page itself: a catalog or genre page left open, or an old query,
                // gives way to an empty field at the top, and on a TV focus moves into it so the rail folds away.
                if (state.discovering || state.query.isNotEmpty()) model.search("")
                searchVisit++
                // The field, not a chip or button the remote last sat on in this page.
                if (television) { searchEntryRequested = true; contentMemory.last = null }
            }
            // OK on a rail item enters its page, whichever it is. Library, Settings and a Home that was already
            // showing used to leave focus on the open rail, where Search and Home from elsewhere moved into the page.
            if (television && name != "Search") catalogReturn++
        }
    }
    // The feature modules' way into the shell (app.kleer.features): their pages, Settings cards and title buttons.
    val featureHost = remember(core, model) { app.kleer.features.FeatureHost(television, core, context.applicationContext, player, model) }
    featureHost.openPane = { id, argument -> openFeaturePane(id, argument) }
    featureHost.openPaneFromSettings = { slot, id, argument ->
        val before = settingsReturn
        settingsReturn = if (television) app.kleer.features.settingsReturnKey(slot, id) else null
        if (!openFeaturePane(id, argument)) settingsReturn = before
    }
    featureHost.back = ::back
    LaunchedEffect(featureHost) { app.kleer.features.kids.KidsGate.messages.collect { featureHost.env.showMessage(it) } }
    // A page asked for from outside the shell (app.kleer.features.FeatureInbox): taken once the shell may leave what shows.
    LaunchedEffect(featureHost) {
        if (app.kleer.features.FeatureRegistry.modules.all { it.panes.isEmpty() }) return@LaunchedEffect
        kotlinx.coroutines.flow.combine(androidx.compose.runtime.snapshotFlow { pane }, app.kleer.features.FeatureInbox.pending) { _, request -> request }.collect { request ->
            if (request != null && request.expired()) app.kleer.features.FeatureInbox.taken(request)
            // Waits on the sources page too: a page opened over it would come back to sources for a title no longer loaded.
            else if (request != null && pane != "player" && pane != "preparing" && pane != "profiles" && pane != "streams") {
                app.kleer.features.FeatureInbox.taken(request)
                openFeaturePane(request.id, request.argument)
            }
        }
    }
    featureHost.openTitle = { type, id -> val from = pane; open(type, id); if (from in app.kleer.features.FeaturePaneRoutes && pane == "details") titleOrigin = from }
    featureHost.play = { type, metaId, videoId -> beginQuick(type, metaId, videoId) }
    featureHost.handoff = { type, id, video, at -> beginQuick(type, id, video, at = at) }
    featureHost.playDirect = ::beginDirect
    LaunchedEffect(player) {
        player.state.map { it.phase }.distinctUntilChanged().collect {
            if (it == PlaybackPhase.PAUSED) {
                player.awaitPauseReport()
                app.kleer.account.AccountRuntime.syncSoon(0)
            }
        }
    }
    featureHost.state = { state }
    app.kleer.features.TrackDevice(featureHost.env)
    if (pane == "player" && !pictureInPicture) app.kleer.features.OfferOnPause(featureHost.env)
    featureHost.TrackTitles(state.details?.takeIf { pane == "details" && it.id == state.metaId })
    LaunchedEffect(PhoneShortcut.value, pane, state.library, state.catalogLoading) {
        val target = PhoneShortcut.value ?: return@LaunchedEffect
        if (television || pane == "profiles") return@LaunchedEffect
        if (pane in listOf("player", "preparing", "streams")) {
            PhoneShortcut.value = null
            return@LaunchedEffect
        }
        if (target == "downloads") {
            PhoneShortcut.value = null
            openFeaturePane(app.kleer.features.DownloadsPane.id)
        } else {
            if (state.library.isEmpty() && state.catalogLoading) return@LaunchedEffect
            PhoneShortcut.value = null
            pane = "root"
            navigate("Home")
            val entry = state.library.filter { it.canResume && app.kleer.features.kids.KidsGate.shows(it.type, it.id) }.maxByOrNull { it.modifiedAt }
            if (entry != null) resume(entry) else featureHost.env.showMessage("Nothing to resume yet")
        }
    }
    val topInset = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
    // A kids profile's Continue watching and Library show only titles it may open (certifications asked for here,
    // since these rows are not browse lists); everything else shows them all.
    var kidsLookups by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { app.kleer.features.kids.KidsGate.lookupChanges.collect { kidsLookups++ } }
    LaunchedEffect(state.library, currentProfile?.id) { app.kleer.features.kids.KidsGate.want(state.library.map { it.type to it.id }) }
    val sectionContent: @Composable (String, BrowseUiState) -> Unit = { s, shown ->
        val state = app.kleer.features.kids.KidsGate.library(shown, kidsLookups)
        when (s) {
            "Home" -> HomeScreen(state, model, ::open, onResume = ::resume, onClearProgress = ::clearProgress,
                onChooseEpisode = { open(it.type, it.id, startAtEpisodes = true) },
                resetFocus = homeRailRequested || railReturn != null, onScrolled = { homeScrolled = it }) { openAddons() }
            "Search" -> SearchScreen(state, model, ::open, onAddons = { openAddons() },
                entryFocusRequest = searchEntryRequested, onEntryFocusHandled = { searchEntryRequested = false }, freshVisit = searchVisit,
                landOnResultsFor = personLanding, onLanded = { personLanding = null })
            "Library" -> LibraryScreen(state, model, ::open, onResume = ::resume, onClearProgress = ::clearProgress,
                onBrowseHome = { navigate("Home"); if (television) catalogReturn++ })
            // A kids profile can see Settings but not use imports, addons or the account (sign-in, Real-Debrid).
            else -> SettingsScreen(onAddons = { openAddons(); if (pane == "addons") settingsReturn = if (television) "addons" else null },
                onSetup = { openAddons("setup"); if (pane == "addons" && television) settingsReturn = "setup" },
                onImports = { if (!app.kleer.features.kids.KidsGate.refusesTool()) { imports.refresh(); settingsReturn = if (television) "imports" else null; pane = "imports" } },
                onAccount = { if (!app.kleer.features.kids.KidsGate.refusesTool()) { settingsReturn = if (television) "account" else null; pane = "account" } }, accountEmail = accountEmail,
                onProfiles = { settingsReturn = if (television) "profiles" else null; openProfiles("settings") },
                profile = currentProfile?.let { RailProfile(it.name, it.color, profilesState.list.profiles.size > 1) },
                restoreRow = settingsReturn, onFocusRestored = { settingsReturn = null }, playback = player)
        }
    }
    var warningsShown by remember { mutableStateOf(false) }
    // TV: whether the arrow being pressed is held down (repeating), and when the last one was let through.
    val heldArrow = remember { booleanArrayOf(false) }
    val lastArrowAt = remember { longArrayOf(0L) }
    val warningsFocus = remember { FocusRequester() }
    // Side and bottom insets belong to the shell. The top inset is per destination, so Home can bleed art under the status bar.
    CompositionLocalProvider(app.kleer.features.LocalFeatureHost provides featureHost) {
    if (quickSettings) CinemaSheet("Quick settings", { quickSettings = false }) { dismiss ->
        if (!television) {
            SheetRow("Downloads", { dismiss(); openFeaturePane(app.kleer.features.DownloadsPane.id) })
            if (accountEmail != null) SheetRow("Profiles", { dismiss(); openProfiles("settings") })
            SheetRow("Addons", { dismiss(); navigate("Addons") })
        }
        app.kleer.features.ComfortSettings(featureHost.env)
    }
    val safeMargin = if (television && pane != "player")
        featureHost.settings.collectAsState(app.kleer.features.Comfort.margin, 0).value.coerceIn(0,36) else 0
    Box(Modifier.fillMaxSize().background(CinemaBackground).padding(safeMargin.dp)
        .then(if (television) Modifier.onFocusChanged { screenHasFocus = it.hasFocus }.onPreviewKeyEvent { event ->
            // A held arrow repeats about twenty times a second, faster than a page can scroll to each new place, so
            // focus drifted to the screen's edges. Repeats are let through at a pace the scrolling keeps up with.
            val arrow = event.key == Key.DirectionUp || event.key == Key.DirectionDown || event.key == Key.DirectionLeft || event.key == Key.DirectionRight
            // The player's own seeking wants every repeat.
            if (!arrow || event.type != KeyEventType.KeyDown || pane == "player") false
            else {
                val repeat = event.nativeKeyEvent.repeatCount > 0
                heldArrow[0] = repeat
                val now = event.nativeKeyEvent.eventTime
                if (repeat && now - lastArrowAt[0] < HeldArrowStepMs) true else { lastArrowAt[0] = now; false }
            }
        }.onKeyEvent { event ->
            // Continue watching and Library handle Menu on the focused title first.
            if (pane == "root" && (event.key == Key.Menu || event.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_SETTINGS)) {
                if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) quickSettings = true
                true
            } else false
        } else Modifier).then(if (pictureInPicture) Modifier
        else Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)))) {
        Column(Modifier.fillMaxSize()) {
            if (!pictureInPicture && !television) PersistenceWarnings(state.errors, playbackWarnings,
                retryProfile = { scope.launch { core.dispatch(CoreCommand.RetryProfilePersistence) } },
                retryLibrary = { scope.launch { core.dispatch(CoreCommand.RetryLibraryPersistence) } },
                retryProgress = player::retryProgress,
                playbackSettings = playbackSettingsState,
                retrySettingsRead = { playbackSettings.retryRead() },
                retrySettingsSave = playbackSettings::retrySave,
                modifier = topInset)
            Box(Modifier.weight(1f).fillMaxWidth()
                .then(if (television) Modifier.onFocusChanged { shellHasFocus = it.hasFocus }
                    // The save warnings float over the top of the page: Up off the page's top reaches them.
                    .focusProperties { exit = { if (it == FocusDirection.Up && warningsShown) warningsFocus else FocusRequester.Default } }
                    .focusGroup() else Modifier)) {
                // Video owns its composition independently of navigation fades. A route change must
                // never retain another PlayerScreen or recreate its surface for an animation.
                // Every season of the series that is playing, for the player's episode picker. Kept between recompositions:
                // a long-running series is a thousand rows, each with a formatted air date.
                // A direct source (FeaturePaneEnv.playDirect) or an import: nothing of a catalog title shows in the player.
                val directPlaying by player.directSource.collectAsState()
                val noCatalog = imports.hasPlayback || directPlaying != null
                val pickerSeasons = remember(state.details, state.videoId, noCatalog) {
                    if (noCatalog) emptyList() else playerSeasons(state.details, state.videoId)
                }
                if (pane == "player") Box(Modifier.fillMaxSize().then(if (television) Modifier else topInset)) {
                    PlayerScreen(player, onChooseSource = ::leavePlayerThroughBlack, onBack = ::back,
                        onRefreshSources = if (noCatalog || state.details == null || state.videoId == null) null else {
                            { stopPlaybackForSourcePicker(player, model, refresh = true); revealPlayerChange { pane = "streams" } }
                        },
                        onStopPlayback = {
                            if (player.directSource.value != null) { player.stop(); pane = directBackTarget(playbackOrigin) }
                            else if (imports.hasPlayback) { returnImport(); pane = "imports" }
                            else { player.stop(); pane = if (state.details != null) "details" else "root" }
                            app.kleer.account.AccountRuntime.syncSoon(1_500)
                        },
                        television = television, title = directPlaying?.title ?: if (noCatalog) "" else state.details?.name.orEmpty(),
                        episodeLabel = if (noCatalog) directPlaying?.subtitle else state.details?.videos?.firstOrNull { it.id == state.videoId }?.let(::episodeLabel),
                        backdrop = if (noCatalog) null else state.details?.let { it.background ?: it.poster },
                        logo = if (noCatalog) null else state.details?.logo,
                        nextEpisodeLabel = if (noCatalog) null else nextEpisode(state.details, state.videoId)?.let(::episodeLabel),
                        onNextEpisode = { nextEpisode(state.details, state.videoId)?.let { video ->
                            state.details?.let { beginQuick(it.type, it.id, video.id, startOver = true, bingeGroup = player.currentBingeGroup) }
                        } }, pictureInPicture = pictureInPicture, onPictureInPicture = onPictureInPicture,
                        seasons = pickerSeasons,
                        skipLookup = if (noCatalog) null else state.details?.let { details ->
                            details.videos.firstOrNull { it.id == state.videoId }?.let { video ->
                                app.kleer.player.SkipLookup.of(details.type, details.id, video.season, video.episode)
                            }
                        },
                        previousEpisodeLabel = if (noCatalog) null else previousEpisode(state.details, state.videoId)?.let(::episodeLabel),
                        onPlayEpisode = { videoId -> state.details?.let {
                            beginQuick(it.type, it.id, videoId, startOver = true, bingeGroup = player.currentBingeGroup)
                        } },
                        onPreviousEpisode = { previousEpisode(state.details, state.videoId)?.let { video ->
                            state.details?.let { beginQuick(it.type, it.id, video.id, startOver = true, bingeGroup = player.currentBingeGroup) }
                        } })
                    NextEpisodePrefetchEffect(quick.nextEpisode, player, state.details, state.videoId, enabled = !imports.hasPlayback)
                    handoff?.let { look ->
                        // The player's own words and its focused Cancel, so the fade shows no second chip or button.
                        PlayerPreparingLayer(look.backdrop, look.logo, look.title, look.episode, LOADING_STATUS, {},
                            remember { FocusRequester() }, interactive = false, pictureInPicture = pictureInPicture,
                            modifier = Modifier.graphicsLayer { alpha = handoffAlpha.value }.inert(true),
                            cancelLooksFocused = television)
                    }
                }
                else PaneHost(pane) { destination ->
                    Box(Modifier.fillMaxSize().then(if (television || destination == "root") Modifier else topInset)) {
                        when (destination) {
                            "preparing" -> {
                                val look = frozenWhileExiting(loadingLook())
                                val cancelFocus = remember { FocusRequester() }
                                LaunchedEffect(Unit) { if (television) runCatching { cancelFocus.requestFocus() } }
                                // Cancel is the screen's only control, so on a TV it is drawn focused from the first frame:
                                // from the player (Next episode) focus lands a frame or two after the screen appears.
                                PlayerPreparingLayer(look.backdrop, look.logo, look.title, look.episode, if (quickState.prepared) LOADING_STATUS else FINDING_SOURCE_STATUS, ::back,
                                    cancelFocus, interactive = !isExiting(), pictureInPicture = pictureInPicture,
                                    cancelLooksFocused = television)
                            }
                            "imports" -> ImportsScreen(imports, ::back)
                            "profiles" -> app.kleer.account.ProfilesScreen(profiles, onChosen = ::profileChosen,
                                beforeSwitch = { quick.cancel(); player.stop() },
                                onLeave = if (profilesGate || profilesState.mustChoose) null else ::leaveProfiles)
                            "account" -> app.kleer.account.AccountScreen(account) { pane = "root" }
                            "addons" -> AddonScreen(core, addonController, television, incomingLink, onLinkConsumed, ::leaveAddons,
                                entry = app.kleer.addons.AddonEntry.from(addonReturnPane),
                                onSignIn = { if (!app.kleer.features.kids.KidsGate.refusesTool()) { addonReturnPane = "root"; pane = "account" } })
                            in app.kleer.features.FeaturePaneRoutes -> holder.SaveableStateProvider(destination) {
                                app.kleer.features.FeaturePaneContent(destination, featureHost) { if (pane == destination) pane = "root" }
                            }
                            "details" -> {
                                val shown = frozenWhileExiting(state)
                                // Read the model directly: the collected state can trail a navigation by one frame.
                                // The key follows the title shown, so a title left for a related one keeps its own
                                // saved page (focus, scroll, season) for Back to return to; one key for the whole pane
                                // started the first title over at the top.
                                val key = remember(shown.metaId) { "details:${model.state.value.metaId}#$visit" }
                                key(key) { holder.SaveableStateProvider(key) { DetailScreen(shown, model, ::back, onClearProgress = ::clearProgress, onQuickPlay = { type, video, over -> state.metaId?.let { beginQuick(type, it, video, over) } }, onStreams = ::streams, onOpenTitle = ::open, onPerson = ::searchPerson) } }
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
                                    imports.clearPlayback(); player.play(selection, playbackMetadata(shown.details, selection), pickedChoice(selection.stream), resuming = true); revealPlayerChange { pane = "player" } }, onSetupProvider = { openAddons("streams") },
                                    backLabel = if (frozenWhileExiting(streamsBack).let { it == "root" || it in app.kleer.features.FeaturePaneRoutes }) "Back" else "Back to details") }
                            }
                            else -> if (television) Box(Modifier.fillMaxSize().onPreviewKeyEvent { userKeyed = true; false }) {
                                // Composed before the content so its initial-focus request runs first and content focus
                                // restoration (Home's featured action, a restored card) can still win; zIndex keeps it on top.
                                TvRail(section, railFocus, ::navigate,
                                    profile = currentProfile?.let { RailProfile(it.name, it.color, profilesState.list.profiles.size > 1) },
                                    onProfile = { openProfiles("rail") }, profileFocus = railFocus.getValue("Profile"), onPreviewKey = { name, event ->
                                    if (name == "Search" && section == "Search" && event.key == Key.DirectionRight) {
                                        if (event.type == KeyEventType.KeyDown) searchEntryRequested = true
                                        true
                                    } else false
                                }, onFocusWithin = { railHasFocus = it }, contentFocus = contentFocus, modifier = Modifier.zIndex(1f),
                                    onItemFocused = { name -> railItem = name; if (name != "Home" && name != "Profile") userKeyed = true })
                                // Home's landing below stops once this pane is leaving: the leaving copy is inert, and a
                                // request into it took focus off the page that opened (a title opened from outside Kleer).
                                val leaving by rememberUpdatedState(LocalPaneExiting.current)
                                LaunchedEffect(Unit) {
                                    // Focus state left over from the previous visit to this pane says nothing about this one.
                                    contentHasFocus = false
                                    railHasFocus = false
                                    val returnTo = railReturn
                                    if (returnTo != null) {
                                        // Back from a screen the rail opened: the rail item that opened it. Home's saved card
                                        // would otherwise take focus as it comes back.
                                        try {
                                            repeat(10) { if (!railHasFocus) runCatching { railFocus.getValue(returnTo).requestFocus() }; delay(100) }
                                        } finally { railReturn = null }
                                    } else if (section == "Home") {
                                        // Cold start (or a return to Home): land on the billboard, not on an expanded rail. Home's
                                        // content may still be loading, so keep offering focus until it takes it, or the user does.
                                        var attempts = 0
                                        rootEntering = true
                                        // The window grants the first focusable (the rail) default focus; only a real key
                                        // press means the user chose the rail.
                                        userKeyed = false
                                        // Keep watching after the first success: focus taken while Home is still loading sits
                                        // on a placeholder, and when the loaded hero replaces it the window hands focus to
                                        // the first focusable, the rail.
                                        try {
                                            while (attempts++ < 150 && !userKeyed && !leaving) {
                                                if (!contentHasFocus) runCatching { contentFocus.requestFocus() }
                                                delay(100)
                                            }
                                        } finally { rootEntering = false }
                                        if (!contentHasFocus && !railHasFocus && !userKeyed && !leaving) runCatching { railFocus.getValue(section).requestFocus() }
                                    } else if (section != "Settings" || settingsReturn == null) railFocus.getValue(section).requestFocus()
                                }
                                Box(Modifier.fillMaxSize().focusProperties {
                                    exit = { direction ->
                                        // A held Left stops at the page's first column; a fresh press opens the rail.
                                        if (direction == FocusDirection.Left) { if (heldArrow[0]) FocusRequester.Cancel else railFocus.getValue(section) }
                                        else FocusRequester.Default
                                    }
                                }.focusGroup()) {
                                    // The inner group remembers where focus was, so Right from the rail re-enters there (or at the
                                    // first item) even though the rail overlays the content and geometry alone cannot find the way.
                                    Box(Modifier.fillMaxSize().focusRequester(contentFocus)
                                        .focusProperties { enter = { contentMemory.entry() ?: FocusRequester.Default } }
                                        .onFocusChanged { contentHasFocus = it.hasFocus }.focusGroup()) {
                                        CompositionLocalProvider(LocalContentFocusMemory provides contentMemory) { SectionHost(section) { s ->
                                            val shown = frozenWhileExiting(state)
                                            // Home draws its art to the screen edge and keeps clear of the rail itself; other sections are padded.
                                            Box(Modifier.fillMaxSize().then(if (s == "Home") Modifier
                                                else Modifier.padding(start = TvRailCollapsed, end = 28.dp, top = 8.dp, bottom = 8.dp))) {
                                                CompositionLocalProvider(LocalRailInset provides if (s == "Home") TvRailCollapsed else 0.dp,
                                                    LocalSectionRail provides railFocus.getValue(s)) {
                                                    holder.SaveableStateProvider(s) { sectionContent(s, shown) }
                                                }
                                            }
                                        } }
                                    }
                                }
                            } else BoxWithConstraints(Modifier.fillMaxSize()) {
                                val compactHeight = maxHeight < 480.dp && maxWidth > 540.dp
                                // While the keyboard is up the tab bar and the logo bar make way for what is being typed
                                // into (Search kept about 70dp of results on a small phone, none in landscape).
                                // isImeVisible alone reads true until the window first reports its insets, so the keyboard must
                                // also take up room.
                                val typing = WindowInsets.isImeVisible && WindowInsets.ime.getBottom(LocalDensity.current) > 0
                                // Landscape has no logo bar: Addons and the profile are in the side rail instead.
                                val showTopBar = !compactHeight && !typing
                                val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
                                val barHeight = if (showTopBar) statusTop + PhoneTopBarContent else statusTop
                                // The toast must clear the bar, which is gone as soon as another pane replaces the tabs.
                                DisposableEffect(Unit) { onDispose { phoneNavPx = 0 } }
                                Row(Modifier.fillMaxSize()) {
                                    if (compactHeight && !typing) Box(Modifier.fillMaxHeight().then(topInset)) {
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
                                            if (showTopBar) CinemaTopBar(scrolled = section != "Home" || homeScrolled, onAddons = { navigate("Addons") },
                                                profile = currentProfile?.let { RailProfile(it.name, it.color) }, onProfile = { openProfiles("topbar") },
                                                modifier = Modifier.align(Alignment.TopCenter))
                                        }
                                        if (!compactHeight && !typing) Box(Modifier.onSizeChanged { phoneNavPx = it.height }) { PhoneNavigation(section, ::navigate) }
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
                    // A television's toast holds focus the whole time it shows, so there the clock runs regardless.
                    if (removed != null && (television || !undoFocused)) { delay(8_000); model.dismissLibraryUndo() }
                }
                CinemaToast(removed != null, "Removed ${removed?.name.orEmpty()}",
                    toastPlace(phonePadding = PaddingValues(16.dp, 16.dp, 16.dp, 16.dp + with(LocalDensity.current) { phoneNavPx.toDp() }))) {
                    CinemaButton("Undo", { model.undoLibraryRemoval() }, Modifier.onFocusChanged { undoFocused = it.hasFocus },
                        variant = ButtonVariant.Primary, size = ButtonSize.Compact)
                    CinemaIconButton(Icons.Default.Close, "Dismiss", { model.dismissLibraryUndo() }, variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
                }
                // Continue Watching removal has the same Undo; its place is cleared once the toast has gone.
                val cleared = if (!pictureInPicture && pane != "player") state.clearedProgress else null
                var clearUndoFocused by remember { mutableStateOf(false) }
                LaunchedEffect(cleared, clearUndoFocused) {
                    if (cleared != null && (television || !clearUndoFocused)) { delay(8_000); model.commitClearProgress() }
                }
                CinemaToast(cleared != null, "Removed ${cleared?.name.orEmpty()} from Continue Watching",
                    toastPlace(phonePadding = PaddingValues(16.dp, 16.dp, 16.dp, 16.dp + with(LocalDensity.current) { phoneNavPx.toDp() }))) {
                    CinemaButton("Undo", { model.undoClearProgress() }, Modifier.onFocusChanged { clearUndoFocused = it.hasFocus }
                        .actionDescription("Put ${cleared?.name.orEmpty()} back in Continue Watching"),
                        variant = ButtonVariant.Primary, size = ButtonSize.Compact)
                    CinemaIconButton(Icons.Default.Close, "Dismiss", { model.commitClearProgress() }, variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
                }
                // A feature's message (FeatureEnv.showMessage), the same toast.
                FeatureToast(featureHost, hidden = pictureInPicture || pane == "player",
                    PaddingValues(16.dp, 16.dp, 16.dp, 16.dp + with(LocalDensity.current) { phoneNavPx.toDp() }))
                Box(Modifier.matchParentSize().drawBehind { if (scrim.value > 0f) drawRect(Color.Black, alpha = scrim.value) })
            }
        }
        // TV: the warnings float over the top of the screen instead of pushing the whole shell down.
        if (!pictureInPicture && television) PersistenceWarnings(state.errors, playbackWarnings,
            retryProfile = { scope.launch { core.dispatch(CoreCommand.RetryProfilePersistence) } },
            retryLibrary = { scope.launch { core.dispatch(CoreCommand.RetryLibraryPersistence) } },
            retryProgress = player::retryProgress,
            playbackSettings = playbackSettingsState,
            retrySettingsRead = { playbackSettings.retryRead() },
            retrySettingsSave = playbackSettings::retrySave,
            onShown = { warningsShown = it },
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp).zIndex(2f).focusRequester(warningsFocus).focusGroup())
    }
    }
}

/** The shortest gap between two repeats of a held arrow key that the TV shell acts on. */
private const val HeldArrowStepMs = 110L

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
/** Where Back or Stop from a direct source goes: the feature page that started it, or Home when it is gone. */
internal fun directBackTarget(origin: String): String =
    origin.takeIf { it in app.kleer.features.FeaturePaneRoutes && app.kleer.features.FeatureRegistry.paneForRoute(it) != null } ?: "root"

internal fun playerBackTarget(origin: String, importPlayback: Boolean, failed: Boolean, hasDetails: Boolean): String? = when {
    importPlayback || failed -> null
    origin == "root" -> "root"
    origin == "details" && hasDetails -> "details"
    origin in app.kleer.features.FeaturePaneRoutes -> origin
    else -> null
}

/** Terminate playback while returning to the still-open episode source picker. */
internal fun stopPlaybackForSourcePicker(player: PlaybackController, model: BrowseViewModel, refresh: Boolean = false) {
    val failed = player.state.value.phase == PlaybackPhase.FAILED
    model.resumeSourcePicker(player.stopForSourcePicker(), refresh || failed)
}

/** What the loading screen shows of the title being started. */
internal data class LoadingLook(val backdrop: String?, val logo: String?, val title: String, val episode: String?)

/** How long the shell's loading screen stays over the player's identical one before it fades: a few frames for its artwork. */
private const val HANDOFF_HOLD_MS = 200L
