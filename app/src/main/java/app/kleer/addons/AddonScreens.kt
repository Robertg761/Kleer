package app.kleer.addons

import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.gestures.animateScrollBy
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import app.kleer.core.AddonInfo
import app.kleer.core.CoreCommand
import app.kleer.core.CoreCommandResult
import app.kleer.core.CoreFacade
import app.kleer.core.CoreSnapshot
import app.kleer.ui.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Addon screens share the app theme; this symbol is kept for tests and callers that predate the design system. */
@Composable
fun KleerAddonTheme(television: Boolean, content: @Composable () -> Unit) = KleerTheme(television, content)

@Composable
fun AddonAction(label: String, television: Boolean, enabled: Boolean = true, primary: Boolean = false,
    modifier: Modifier = Modifier, variant: ButtonVariant? = null, icon: ImageVector? = null,
    /** The longer spoken name ("Remove Living room") when the short visible [label] alone would be ambiguous. */
    spokenName: String? = null, size: ButtonSize = ButtonSize.Regular, action: () -> Unit) =
    CinemaButton(safeAddonText(label), action,
        if (spokenName != null) modifier.semantics { contentDescription = safeAddonText(spokenName) } else modifier,
        variant ?: if (primary) ButtonVariant.Primary else ButtonVariant.Secondary, size = size, enabled = enabled, icon = icon)

@Composable
internal fun AddonText(text: String, television: Boolean, heading: Boolean = false,
    modifier: Modifier = Modifier, muted: Boolean = false, style: CinemaStyle? = null, maxLines: Int = Int.MAX_VALUE) {
    // Addon-provided text may contain URLs. Only input and an explicitly requested QR expose credentials.
    CinemaText(safeAddonText(text), modifier, heading = heading, muted = muted, style = style, maxLines = maxLines)
}

/** Maximum reading width of every pane; wide TV and tablet canvases stay calm instead of stretching rows. */
private val PaneWidth = 760.dp

private val PaneModifier = Modifier.widthIn(max = PaneWidth).fillMaxWidth()

enum class AddonEntry {
    Manager, Welcome, Settings, Title;

    companion object {
        fun from(origin: String) = when (origin) {
            "welcome" -> Welcome
            "setup" -> Settings
            "streams" -> Title
            else -> Manager
        }
    }
}

private enum class AddonPage { Manage, Choose, Link, Incoming }

/** Only the page is saved. A setup link can contain an account key and stays in the in-memory controller. */
@Composable
fun AddonScreen(core: CoreFacade, controller: AddonController, television: Boolean,
    incomingLink: String? = null, onLinkConsumed: () -> Unit = {}, onBack: () -> Unit = {},
    entry: AddonEntry = AddonEntry.Manager, desktop: Boolean = false, onSignIn: () -> Unit = {}) {
    val snapshot by core.state.collectAsState()
    val flow = remember(core) { cometSetupFlow(core) }
    AddonWorkspace(snapshot, controller, television, core::dispatchWithResult, { core.configurationUrl(it) },
        flow, entry, desktop, incomingLink, onLinkConsumed, onBack, onSignIn)
}

@Composable
internal fun AddonWorkspace(snapshot: CoreSnapshot, controller: AddonController, television: Boolean,
    dispatch: suspend (CoreCommand) -> CoreCommandResult, configurationUrl: suspend (String) -> String?,
    flow: CometSetupFlow, entry: AddonEntry, desktop: Boolean, incomingLink: String?, onLinkConsumed: () -> Unit,
    onBack: () -> Unit, onSignIn: () -> Unit) {
    var page by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(when {
        incomingLink != null -> AddonPage.Incoming
        entry == AddonEntry.Manager && snapshot.addons.isNotEmpty() -> AddonPage.Manage
        else -> AddonPage.Choose
    }) }
    val installer by controller.state.collectAsState()
    fun finish() {
        controller.dismiss()
        if (entry == AddonEntry.Manager && snapshot.addons.isNotEmpty()) page = AddonPage.Manage else onBack()
    }
    // A link opened from a browser always goes straight to review, even during setup.
    val shown = if (incomingLink != null) AddonPage.Incoming else page
    when {
        shown == AddonPage.Choose -> PlaybackSetup(flow, entry, television, desktop,
            cometInstalled = snapshot.addons.any(CometSetup::isComet), onSignIn = onSignIn, onExit = ::finish,
            onReview = { link ->
                if (link != null) { controller.updateInput(link); controller.submitPreview() }
                page = AddonPage.Link
            })
        shown == AddonPage.Link && installer.installed && entry != AddonEntry.Manager ->
            SetupComplete(AddonController.INSTALLED, entry, television, ::finish)
        else -> AddonContent(snapshot, controller, television, dispatch, configurationUrl, incomingLink,
            onLinkConsumed = { page = AddonPage.Incoming; onLinkConsumed() },
            onBack = {
                if (shown == AddonPage.Link && !installer.installed) page = AddonPage.Choose else onBack()
            },
            setupRequested = shown == AddonPage.Link || shown == AddonPage.Incoming,
            onAdd = { controller.dismiss(); page = AddonPage.Choose },
            desktop = desktop)
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
internal fun AddonContent(snapshot: CoreSnapshot, controller: AddonController, television: Boolean,
    dispatch: suspend (CoreCommand) -> CoreCommandResult, configurationUrl: suspend (String) -> String?,
    incomingLink: String? = null, onLinkConsumed: () -> Unit = {}, onBack: () -> Unit = {},
    setupRequested: Boolean = false,
    onAdd: (() -> Unit)? = null, desktop: Boolean = false) {
    val installer by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val motion = LocalMotion.current
    val input = installer.input
    var adding by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(setupRequested || incomingLink != null) }
    val showSetup = adding || (snapshot.addons.isEmpty() && onAdd == null) || input.isNotBlank() || installer.loading || installer.preview != null
    val backFocus = remember { FocusRequester() }
    var initialBackFocusPending by remember(television) { mutableStateOf(television) }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    // The first action of each installed addon's row, to send a remote there by the addon's key.
    val rowFocus = remember { mutableMapOf<String, FocusRequester>() }
    val hasErrorRow = snapshot.errors.any { it.operation == app.kleer.core.CoreOperation.ADDONS || it.operation == app.kleer.core.CoreOperation.INSTALL }
    val addonKeys by rememberUpdatedState(snapshot.addons.map { it.key })
    val errorRows by rememberUpdatedState(if (hasErrorRow) 1 else 0)
    /** Scrolls an installed addon's row onto the screen: a row that moved, or one about to take focus. */
    // A preview that opened shows its "Ready to review" card, with Install, under the Add card: often below the
    // screen's edge, where a phone showed no change at all. The list brings it into view.
    LaunchedEffect(installer.preview != null) {
        // (A TV puts the remote on Install, and focus brings the card in.)
        if (installer.preview == null || television) return@LaunchedEffect
        repeat(6) {
            withFrameNanos { }
            val info = listState.layoutInfo
            val card = info.visibleItemsInfo.firstOrNull { it.key == "review" }
            val over = card?.let { it.offset + it.size - info.viewportEndOffset + info.afterContentPadding }
            when {
                card == null -> listState.animateScrollBy(info.viewportSize.height * .5f)
                over != null && over > 0 -> { listState.animateScrollBy(minOf(over, card.offset - info.viewportStartOffset).toFloat().coerceAtLeast(0f)); return@LaunchedEffect }
                else -> return@LaunchedEffect
            }
        }
    }
    suspend fun reveal(key: String) {
        repeat(4) {
            withFrameNanos { }
            val info = listState.layoutInfo
            val item = info.visibleItemsInfo.firstOrNull { it.key == key }
            val top = info.viewportStartOffset + info.viewportSize.height / 12
            val bottom = info.viewportEndOffset - info.viewportSize.height / 10
            when {
                item == null -> addonKeys.indexOf(key).takeIf { it >= 0 }?.let {
                    runCatching { listState.scrollToItem(info.totalItemsCount - errorRows - addonKeys.size + it, -info.viewportSize.height / 3) }
                }
                item.offset + item.size > bottom -> listState.scrollBy((item.offset + item.size - bottom).toFloat())
                item.offset < top -> listState.scrollBy((item.offset - top).toFloat())
                else -> return
            }
        }
    }
    /** Sends a remote to an installed addon's row. */
    suspend fun land(key: String) {
        reveal(key)
        repeat(10) { withFrameNanos { }; if (runCatching { rowFocus[key]?.requestFocus() }.isSuccess && rowFocus[key] != null) return }
    }
    // With a remote, an addon that was just installed takes focus, and so does the row that takes a removed one's place:
    // both used to leave focus wherever the list's reshuffle dropped it.
    val seenKeys = remember { object { var keys = snapshot.addons.map { it.key }; var added: String? = null } }
    val keysNow = snapshot.addons.map { it.key }
    var removedAt by remember { mutableStateOf<Int?>(null) }
    if (television) LaunchedEffect(keysNow, installer.installed) {
        val before = seenKeys.keys; seenKeys.keys = keysNow
        // The list and the installer's "installed" arrive separately, in either order.
        if (keysNow.size == before.size + 1) seenKeys.added = keysNow.firstOrNull { it !in before }
        val added = seenKeys.added?.takeIf { installer.installed && it in keysNow }
        val gone = removedAt; removedAt = null
        when {
            added != null -> { seenKeys.added = null; land(added) }
            gone != null && keysNow.size < before.size -> (keysNow.getOrNull(gone) ?: keysNow.lastOrNull())?.let { land(it) } ?: runCatching { backFocus.requestFocus() }
        }
    }
    var message by remember { mutableStateOf<String?>(null) }
    var qr by remember { mutableStateOf<Bitmap?>(null) }
    var configurationLoading by remember { mutableStateOf(false) }
    var configurationJob by remember { mutableStateOf<Job?>(null) }
    var configurationGeneration by remember { mutableLongStateOf(0L) }
    var removal by remember { mutableStateOf<AddonInfo?>(null) }
    var editing by remember { mutableStateOf<AddonInfo?>(null) }
    var managementBusy by remember { mutableStateOf(false) }
    var managementMessage by remember { mutableStateOf<String?>(null) }
    var guideOpen by remember { mutableStateOf(false) }
    var submitted by remember { mutableStateOf(false) }
    var showSuccessBanner by remember { mutableStateOf(false) }
    var successJob by remember { mutableStateOf<Job?>(null) }
    SecureAddonInput(input.isNotBlank() || qr != null || configurationLoading)
    LaunchedEffect(installer.loading, installer.preview) {
        if (installer.loading || installer.preview != null) submitted = true
    }
    LaunchedEffect(installer.message) {
        if (installer.installed) {
            adding = false
            showSuccessBanner = true
            successJob?.cancel()
            successJob = scope.launch {
                kotlinx.coroutines.delay(4000)
                showSuccessBanner = false
            }
        }
    }
    fun cancelConfiguration() {
        configurationGeneration++
        configurationJob?.cancel()
        configurationJob = null
        configurationLoading = false
        qr = null
    }
    fun preview(value: String) {
        cancelConfiguration()
        message = null
        controller.updateInput(value)
        controller.submitPreview()
    }
    LaunchedEffect(incomingLink) {
        if (incomingLink != null) { adding = true; preview(incomingLink); onLinkConsumed() }
    }
    fun back() {
        when {
            qr != null || configurationLoading -> cancelConfiguration()
            removal != null || editing != null -> if (!managementBusy) {
                removal = null; editing = null; managementMessage = null
            }
            installer.preview != null || installer.loading -> controller.cancelPreview()
            adding && !setupRequested && snapshot.addons.isNotEmpty() -> { controller.dismiss(); adding = false }
            else -> { cancelConfiguration(); controller.dismiss(); onBack() }
        }
    }
    BackHandler(enabled = !app.kleer.ui.LocalPaneExiting.current, onBack = ::back)
    LaunchedEffect(snapshot.addons) {
        if (removal?.key?.let { key -> snapshot.addons.none { it.key == key } } == true) removal = null
        if (editing?.key?.let { key -> snapshot.addons.none { it.key == key } } == true) editing = null
    }
    fun configure(urlProvider: suspend () -> String?, showQr: Boolean) {
        cancelConfiguration()
        val mine = configurationGeneration
        message = null
        configurationLoading = true
        configurationJob = scope.launch {
            try {
                val url = urlProvider()
                if (mine != configurationGeneration) return@launch
                if (url == null) { message = "This addon has no configuration page."; return@launch }
                if (showQr) {
                    val bitmap = withContext(Dispatchers.Default) { runCatching { configurationQr(url) }.getOrNull() }
                    if (mine != configurationGeneration) return@launch
                    qr = bitmap
                    if (qr == null) message = "The configuration QR could not be created. Try opening a browser."
                } else {
                    try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    catch (_: ActivityNotFoundException) { message = "No browser is available. Use the configuration QR to configure on another device." }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (mine == configurationGeneration) message = "The configuration page is unavailable. Try again."
            } finally {
                if (mine == configurationGeneration) { configurationLoading = false; configurationJob = null }
            }
        }
    }
    val itemFade = motion.tween<Float>(Motion.Medium)
    val itemMove = if (motion.reduced) null else spring<IntOffset>(Spring.DampingRatioNoBouncy, Spring.StiffnessMediumLow, IntOffset.VisibilityThreshold)
    val pane = PaneModifier
    TvEdgeMargins { LazyColumn(Modifier.fillMaxSize().background(CinemaColors.Canvas), state = listState, horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
        // Slack under the last row on a television, so a focused control never sits on the screen's edge.
        contentPadding = PaddingValues(start = if (television) 48.dp else 20.dp, end = if (television) 48.dp else 20.dp,
            top = if (television) 27.dp else 16.dp, bottom = if (television) 54.dp else 16.dp)) {
        pinnedHeader(television) {
            Row(pane, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                CinemaButton("Back", ::back, if (television) Modifier.focusRequester(backFocus)
                    .onGloballyPositioned {
                        if (initialBackFocusPending) {
                            backFocus.requestFocus()
                            initialBackFocusPending = false
                            // A remote starts on the first thing to do here, not on the way out.
                            scope.launch { withFrameNanos { }; focusManager.moveFocus(androidx.compose.ui.focus.FocusDirection.Down) }
                        }
                    } else Modifier, variant = ButtonVariant.Glass, size = ButtonSize.Compact, icon = Icons.AutoMirrored.Filled.ArrowBack)
                Column(Modifier.weight(1f)) {
                    val title = when {
                        !setupRequested || !showSetup -> "Addons"
                        installer.preview != null -> "Review addon"
                        else -> "Add an addon"
                    }
                    AddonText(title, television, heading = true, style = CinemaStyle.Headline)
                    AddonText("Changes to installed addons affect all profiles.", television, muted = true, style = CinemaStyle.BodyM)
                }
            }
        }
        if ((!setupRequested || !showSetup) && (snapshot.addons.isNotEmpty() || onAdd != null) && !installer.loading && installer.preview == null) item(key = "setup-toggle") {
            Box(pane) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    CinemaButton(if (showSetup) "Close setup" else "Add addon", {
                        if (showSetup) { cancelConfiguration(); controller.dismiss(); adding = false }
                        else if (onAdd != null) onAdd() else adding = true
                    }, variant = ButtonVariant.Secondary)
                    if (!showSetup && onAdd != null)
                        AddonText("Connect Real-Debrid or use an addon setup link.", television, muted = true, style = CinemaStyle.BodyS)
                }
            }
        }
        if (showSetup && (!setupRequested || installer.preview == null)) item(key = "add") {
            AddonCard(pane.animateItem(fadeInSpec = itemFade, placementSpec = itemMove, fadeOutSpec = itemFade)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Box(Modifier.size(44.dp).clip(CinemaShapes.Circle).background(CinemaColors.AccentContainer), contentAlignment = Alignment.Center) {
                        Icon(KleerIcons.Extension, null, Modifier.size(22.dp), tint = CinemaColors.Accent)
                    }
                    Column(Modifier.weight(1f)) {
                        AddonText("Use a setup link", television, heading = true)
                        AddonText("Paste the link from the addon’s website. It usually ends in /manifest.json.", television, muted = true, style = CinemaStyle.BodyM)
                    }
                }
                AddonManifestInput(input, { submitted = false; controller.updateInput(it) }, television && !desktop, enabled = !installer.loading,
                    sent = submitted || installer.loading || installer.preview != null || installer.installed,
                    onSubmit = { if (input.isNotBlank() && !installer.loading) preview(input) })
                // A refused link, a preview that didn't open or an install that failed: said here, under the field it
                // is about. As an item of its own after the card it was below the screen's edge, so nothing seemed to happen.
                installer.message?.takeIf { !installer.installed && !installer.loading }?.let { text ->
                    val bring = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
                    LaunchedEffect(text) { withFrameNanos { }; runCatching { bring.bringIntoView() } }
                    InlineBanner(safeAddonText(text), Modifier.bringIntoViewRequester(bring), tone = FeedbackTone.Error)
                }
                if (installer.loading) {
                    val cancelFocus = rememberFocusOnAppear(television)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Spinner()
                        AddonText("Working…", television, modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                            muted = true, style = CinemaStyle.BodyM)
                        CinemaButton("Cancel", { controller.cancelPreview() }, cancelFocus, variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
                    }
                } else {
                    val previewFocus = rememberFocusOnAppear(television && submitted && installer.preview == null)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        AddonAction("Preview addon", television, input.isNotBlank(), primary = true, modifier = previewFocus,
                            icon = KleerIcons.Visibility) { preview(input) }
                        // Typing a long setup link with a remote is slow: a phone can paste it instead (issue #67).
                        if (television && !desktop) SendFromPhoneAction(television,
                            HandoffForm.Link("Add an addon to Kleer", "Paste the addon's setup link and send it to the TV.", "Setup link"),
                            title = "Send a setup link from your phone",
                            noNetwork = "This TV isn't on a home network Kleer can share. Type the link with the remote instead.") { preview(it) }
                        CinemaButton("Setup guide", { guideOpen = !guideOpen }, variant = ButtonVariant.Ghost,
                            trailingIcon = if (guideOpen) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown)
                    }
                }
                AnimatedVisibility(guideOpen, enter = expandVertically(motion.tween(Motion.Medium)) + fadeIn(motion.tween(Motion.Medium)),
                    exit = shrinkVertically(motion.tween(Motion.Short)) + fadeOut(motion.tween(Motion.Short))) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("Open the addon's website in a browser and finish its setup.",
                            "Copy or share the setup link it gives you, then paste it here to preview and install.",
                            "To change an installed addon, use Configure or Show QR on its row, then paste the new setup link here. Keep private links out of local labels.")
                            .forEach { AddonText(it, television, muted = true, style = CinemaStyle.BodyS) }
                    }
                }
            }
        }
        if (showSuccessBanner && installer.installed) {
            item(key = "message") {
                InlineBanner(safeAddonText(installer.message ?: AddonController.INSTALLED), pane.animateItem(fadeInSpec = itemFade, placementSpec = itemMove, fadeOutSpec = itemFade),
                    tone = FeedbackTone.Success)
            }
        } else {
            message?.let { text ->
                item(key = "message") {
                    InlineBanner(safeAddonText(text), pane.animateItem(fadeInSpec = itemFade, placementSpec = itemMove, fadeOutSpec = itemFade),
                        tone = FeedbackTone.Warning)
                }
            }
        }
        if (configurationLoading) item(key = "configuring") {
            Row(pane, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Spinner()
                AddonText("Opening addon configuration…", television, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    muted = true, style = CinemaStyle.BodyM)
            }
        }
        installer.preview?.let { reviewed ->
            val name = safeAddonText(reviewed.name).ifBlank { "addon" }.take(60)
            item(key = "review") {
                AddonCard(pane.animateItem(fadeInSpec = itemFade, placementSpec = itemMove, fadeOutSpec = itemFade), accent = true) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        AddonTile(reviewed.name, 56.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            CinemaBadge("Ready to review", tone = BadgeTone.Accent)
                            AddonText(reviewed.name, television, style = CinemaStyle.TitleL, maxLines = 2)
                        }
                    }
                    if (reviewed.description.isNotBlank()) AddonText(reviewed.description, television, muted = true,
                        style = CinemaStyle.BodyM, maxLines = 4)
                    if (reviewed.resources.isEmpty()) AddonText("No resources declared", television, muted = true, style = CinemaStyle.BodyM)
                    else BadgeGroup("Provides", reviewed.resources.map(::resourceLabel).distinct(), BadgeTone.Accent)
                    if (reviewed.types.isNotEmpty()) BadgeGroup("For", reviewed.types.map(::typeLabel).distinct(), BadgeTone.Outline)
                    if (setupRequested && "stream" !in reviewed.resources)
                        InlineBanner("This addon doesn’t provide playback sources. You can still install it for its other features.", tone = FeedbackTone.Info)
                    else if ("catalog" !in reviewed.resources && !setupRequested)
                        InlineBanner("This addon has no browse catalog. Install a browse addon to discover titles.", tone = FeedbackTone.Info)
                    if (reviewed.requiresConfiguration)
                        InlineBanner("This addon needs setting up first. Configure it, then paste the setup link it gives you.", tone = FeedbackTone.Warning)
                    if (setupRequested) installer.message?.let {
                        InlineBanner(safeAddonText(it), tone = FeedbackTone.Error)
                    }
                    val installFocus = rememberFocusOnAppear(television && !reviewed.requiresConfiguration)
                    val configureFocus = rememberFocusOnAppear(television && reviewed.requiresConfiguration)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        AddonAction("Install", television, !reviewed.requiresConfiguration, primary = true, modifier = installFocus,
                            icon = Icons.Default.Check, spokenName = "Install $name") { controller.submitInstall(reviewed) }
                        if (reviewed.supportsConfiguration) {
                            AddonAction("Configure in browser", television, !configurationLoading, modifier = configureFocus, icon = Icons.Default.Settings,
                                spokenName = "Configure $name in browser") { configure(reviewed.configure, false) }
                            AddonAction("Show QR", television, !configurationLoading, icon = KleerIcons.QrCode,
                                spokenName = "Show configuration QR for $name") { configure(reviewed.configure, true) }
                        }
                        AddonAction("Cancel", television, variant = ButtonVariant.Ghost, spokenName = "Cancel preview of $name") { cancelConfiguration(); controller.cancelPreview() }
                    }
                }
            }
        }
        // During guided setup only the link and its review belong here. Management resumes after installation.
        if (setupRequested && showSetup) return@LazyColumn
        // Always headed, so it is clear where installed addons will appear even before there are any.
        item(key = "installed") {
            val count = snapshot.addons.size
            SectionHeader("Installed", pane, supporting = if (count == 0) "None yet" else "$count ${if (count == 1) "addon" else "addons"}")
        }
        if (snapshot.addons.isEmpty()) item(key = "empty") {
            AddonText(if (onAdd != null) "Nothing installed yet. Choose Add addon to set up playback."
                else "Nothing installed yet. Paste an addon's setup link above to add one.", television, muted = true,
                style = CinemaStyle.BodyM, modifier = pane.fillMaxWidth())
        }
        itemsIndexed(snapshot.addons, key = { _, addon -> addon.key }) { index, addon ->
            val name = safeAddonText(addon.displayName).ifBlank { "addon" }.take(60)
            InstalledAddonRow(addon, name, television, pane.animateItem(fadeInSpec = itemFade, placementSpec = itemMove, fadeOutSpec = itemFade),
                canMoveUp = index > 0, canMoveDown = index < snapshot.addons.lastIndex, configurationBusy = configurationLoading,
                firstAction = rowFocus.getOrPut(addon.key) { FocusRequester() }, index = index, onMoved = { scope.launch { reveal(addon.key) } },
                onToggle = { scope.launch { dispatch(CoreCommand.SetAddonEnabled(addon.key, !addon.enabled)) } },
                onEdit = { cancelConfiguration(); editing = addon; managementMessage = null },
                onConfigure = { configure({ configurationUrl(addon.key) }, false) },
                onQr = { configure({ configurationUrl(addon.key) }, true) },
                onMoveUp = {
                    val order = snapshot.addons.map { it.key }.toMutableList()
                    java.util.Collections.swap(order, index, index - 1)
                    scope.launch { dispatch(CoreCommand.ReorderAddons(order)) }
                },
                onMoveDown = {
                    val order = snapshot.addons.map { it.key }.toMutableList()
                    java.util.Collections.swap(order, index, index + 1)
                    scope.launch { dispatch(CoreCommand.ReorderAddons(order)) }
                },
                onRemove = { cancelConfiguration(); removal = addon; managementMessage = null })
        }
        snapshot.errors.lastOrNull { it.operation == app.kleer.core.CoreOperation.ADDONS || it.operation == app.kleer.core.CoreOperation.INSTALL }?.let {
            item(key = "error") { InlineBanner(safeAddonText(it.message), pane, tone = FeedbackTone.Error) }
        }
    } }
    qr?.let { bitmap ->
        ConfigurationQrDialog(bitmap, television, ::back)
    }
    removal?.let { addon ->
        val name = safeAddonText(addon.displayName).ifBlank { "addon" }.take(60)
        val keepFocus = remember(addon.key) { FocusRequester() }
        var initialKeepFocusPending by remember(addon.key) { mutableStateOf(true) }
        AddonManagementDialog("Remove $name?", television, ::back) {
            AddonText("Its catalogs and sources will no longer be available. You can install it again using your setup link.",
                television, muted = true, style = CinemaStyle.BodyM)
            managementMessage?.let { InlineBanner(it, tone = FeedbackTone.Error) }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AddonAction("Keep", television, !managementBusy, primary = true, spokenName = "Keep $name",
                    modifier = Modifier.fillMaxWidth().focusRequester(keepFocus).onGloballyPositioned {
                        // Dialog content attaches after effects in the parent composition.
                        if (initialKeepFocusPending) {
                            keepFocus.requestFocus()
                            initialKeepFocusPending = false
                        }
                    }, action = ::back)
                AddonAction("Remove", television, !managementBusy, variant = ButtonVariant.Danger,
                    modifier = Modifier.fillMaxWidth(), icon = Icons.Default.Delete, spokenName = "Confirm removal of $name") {
                    managementBusy = true
                    scope.launch {
                        try {
                            val result = dispatch(CoreCommand.RemoveAddon(addon.key))
                            if (removal?.key == addon.key) {
                                if (result == CoreCommandResult.Success) { removedAt = snapshot.addons.indexOfFirst { it.key == addon.key }.takeIf { it >= 0 }; removal = null }
                                else managementMessage = "Could not remove $name. Try again."
                            }
                        } finally { managementBusy = false }
                    }
                }
            }
        }
    }
    editing?.let { addon ->
        val name = safeAddonText(addon.displayName).ifBlank { "addon" }.take(60)
        var label by remember(addon.key) { mutableStateOf(safeAddonLabelInput(addon.localLabel.orEmpty())) }
        AddonManagementDialog("Local label for $name", television, ::back) {
            AddonText("Choose a short name to distinguish this configuration, such as Living room. The label stays on this device. Leave it blank to use the addon name.",
                television, muted = true, style = CinemaStyle.BodyM)
            AddonLabelInput(label, { label = safeAddonLabelInput(it) }, television, enabled = !managementBusy)
            managementMessage?.let { InlineBanner(it, tone = FeedbackTone.Error) }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AddonAction("Save", television, !managementBusy, primary = true, modifier = Modifier.fillMaxWidth(),
                    spokenName = "Save label for $name") {
                    managementBusy = true
                    scope.launch {
                        try {
                            val result = dispatch(CoreCommand.SetAddonLabel(addon.key, label))
                            if (editing?.key == addon.key) {
                                if (result == CoreCommandResult.Success) editing = null
                                else managementMessage = "Could not save this label. Your previous label is unchanged. Try again."
                            }
                        } finally { managementBusy = false }
                    }
                }
                AddonAction("Cancel", television, !managementBusy, variant = ButtonVariant.Ghost,
                    modifier = Modifier.fillMaxWidth(), spokenName = "Cancel label edit for $name", action = ::back)
            }
        }
    }
}

@Composable
private fun Spinner() {
    CircularProgressIndicator(Modifier.size(20.dp), color = CinemaColors.Accent, strokeWidth = 2.dp, trackColor = Color.Transparent)
}

@Composable
private fun AddonCard(modifier: Modifier = Modifier, accent: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.clip(CinemaShapes.L).background(CinemaColors.Surface1)
        .border(1.dp, if (accent) CinemaColors.Accent.copy(alpha = .4f) else CinemaColors.Outline, CinemaShapes.L).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp), content = content)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BadgeGroup(title: String, labels: List<String>, tone: BadgeTone) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        CinemaText(title.uppercase(), style = CinemaStyle.LabelS, color = CinemaColors.TextTertiary)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            labels.forEach { CinemaBadge(it, tone = tone) }
        }
    }
}

/**
 * The addon's own logo when its manifest has one, on a neutral plate; otherwise, or while it fails, a deterministic
 * monogram whose tint comes from the provider name.
 */
@Composable
private fun AddonTile(name: String, size: Dp, dimmed: Boolean = false, logo: String? = null) {
    var logoFailed by remember(logo) { mutableStateOf(false) }
    val shape = if (size >= 56.dp) CinemaShapes.L else CinemaShapes.M
    if (logo != null && !logoFailed) {
        Box(Modifier.size(size).graphicsLayer { alpha = if (dimmed) .55f else 1f }.clip(shape).background(CinemaColors.Surface3)
            .border(1.dp, CinemaColors.Outline, shape).padding(size / 8), contentAlignment = Alignment.Center) {
            CinemaArtwork(logo, name, Modifier.fillMaxSize(), shape = RectangleShape, showName = false, fit = true,
                onFailed = { logoFailed = true })
        }
        return
    }
    val hue = addonHue(name)
    val alpha = if (dimmed) .55f else 1f
    Box(Modifier.size(size).clip(shape)
        .background(Brush.linearGradient(listOf(Color.hsv(hue, .50f, .40f).copy(alpha = alpha), Color.hsv((hue + 28f) % 360f, .58f, .24f).copy(alpha = alpha)),
            Offset.Zero, Offset(size.value * 2f, size.value * 2f)))
        .border(1.dp, Color.hsv(hue, .45f, .70f).copy(alpha = .35f * alpha), if (size >= 56.dp) CinemaShapes.L else CinemaShapes.M),
        contentAlignment = Alignment.Center) {
        CinemaText(addonInitial(name), style = CinemaStyle.TitleL, color = Color.hsv(hue, .26f, .98f).copy(alpha = alpha), weight = FontWeight.Bold)
    }
}

@OptIn(ExperimentalLayoutApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun InstalledAddonRow(addon: AddonInfo, name: String, television: Boolean, modifier: Modifier,
    canMoveUp: Boolean, canMoveDown: Boolean, configurationBusy: Boolean, onToggle: () -> Unit, onEdit: () -> Unit,
    onConfigure: () -> Unit, onQr: () -> Unit, onMoveUp: () -> Unit, onMoveDown: () -> Unit, onRemove: () -> Unit,
    firstAction: FocusRequester = remember { FocusRequester() }, index: Int = 0, onMoved: () -> Unit = {}) {
    var hint by remember { mutableStateOf<String?>(null) }
    var moreOpen by remember { mutableStateOf(false) }
    // A remote follows the addon it is moving: the row is scrolled back under the focused arrow, and at either end of
    // the list, where that arrow has nothing left to do, focus steps to the other one.
    val upFocus = remember { FocusRequester() }
    val downFocus = remember { FocusRequester() }
    val switchFocus = remember { FocusRequester() }
    var arrow by remember { mutableStateOf<String?>(null) }
    var seenIndex by remember { mutableStateOf(index) }
    if (television) LaunchedEffect(index, canMoveUp, canMoveDown) {
        if (index != seenIndex) { seenIndex = index; if (arrow != null) onMoved() }
        if (arrow == "down" && !canMoveDown && canMoveUp) runCatching { upFocus.requestFocus() }
        if (arrow == "up" && !canMoveUp && canMoveDown) runCatching { downFocus.requestFocus() }
    }
    val focusHint: (String, Boolean) -> Unit = { text, focused -> if (focused) hint = text else if (hint == text) hint = null }
    val motion = LocalMotion.current
    val actions = buildList {
        add(RowActionSpec(Icons.Default.Edit, "Edit label for $name", "Edit label", onClick = onEdit))
        if (addon.supportsConfiguration) {
            add(RowActionSpec(Icons.Default.Settings, "Configure $name in browser", "Configure", enabled = !configurationBusy, onClick = onConfigure))
            add(RowActionSpec(KleerIcons.QrCode, "Show configuration QR for $name", "Show QR", enabled = !configurationBusy, onClick = onQr))
        }
        // With one addon there is no order to change: the arrows are left out rather than shown dead.
        if (canMoveUp || canMoveDown) {
            add(RowActionSpec(KleerIcons.ArrowUpward, "Move $name up", "Move up", enabled = canMoveUp, onClick = onMoveUp,
                modifier = Modifier.focusRequester(upFocus).onFocusChanged { if (it.hasFocus) arrow = "up" else if (arrow == "up") arrow = null }))
            add(RowActionSpec(KleerIcons.ArrowDownward, "Move $name down", "Move down", enabled = canMoveDown, onClick = onMoveDown,
                modifier = Modifier.focusRequester(downFocus).onFocusChanged { if (it.hasFocus) arrow = "down" else if (arrow == "down") arrow = null }))
        }
        if (addon.manifestId != "com.linvo.cinemeta") add(RowActionSpec(Icons.Default.Delete, "Remove $name", "Remove", dangerous = true, onClick = onRemove))
    }
    // The switch is at the far right. Distance alone takes Down from Add addon straight to Remove.
    val row = if (television) modifier.focusProperties {
        enter = { direction ->
            when (direction) {
                FocusDirection.Down -> switchFocus
                FocusDirection.Up -> firstAction
                else -> FocusRequester.Default
            }
        }
    }.focusGroup() else modifier
    Column(row.clip(CinemaShapes.L).background(CinemaColors.Surface1).border(1.dp, CinemaColors.Outline, CinemaShapes.L)
        .padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = if (television) 8.dp else 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            AddonTile(addon.name, 52.dp, dimmed = !addon.enabled, logo = addon.logo)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                AddonText(addon.displayName, television, style = CinemaStyle.TitleM, maxLines = 1,
                    modifier = Modifier)
                if (addon.localLabel != null) AddonText("${addon.name}", television, muted = true,
                    style = CinemaStyle.Caption, maxLines = 1)
                // One quiet line: the switch already shows on or off, so the state is spelled out only when off.
                CinemaText(addonSummary(addon.enabled, addon.catalogs.size, addon.types), style = CinemaStyle.BodyS,
                    color = if (addon.enabled) CinemaColors.TextTertiary else CinemaColors.Warning, maxLines = 1)
            }
            // Down from the switch goes to the row's first action: by distance alone it landed on "Remove".
            AddonSwitch(addon.enabled, "${if (addon.enabled) "Disable" else "Enable"} $name", onToggle,
                if (television) Modifier.focusRequester(switchFocus).focusProperties { down = firstAction } else Modifier)
            // Touch: the switch and one "More" button; every other action is a row in its sheet, so a row never
            // wraps six buttons raggedly across two lines.
            if (!television) CinemaIconButton(Icons.Default.MoreVert, "More actions for $name", { moreOpen = true },
                variant = ButtonVariant.Ghost)
        }
        // And Up from the actions returns to the row's own switch, so the two are a pair in both directions.
        if (television) Row(Modifier.focusProperties { up = switchFocus }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            // A remote moves through compact icons; the focused one's name shows beside them.
            actions.forEachIndexed { at, it ->
                RowAction(it.icon, it.description, it.label, focusHint, enabled = it.enabled, isDangerous = it.dangerous, onClick = it.onClick,
                    modifier = if (at == 0) it.modifier.focusRequester(firstAction) else it.modifier)
            }
            Crossfade(hint, Modifier.weight(1f).padding(start = 12.dp), animationSpec = motion.tween(Motion.Short), label = "action hint") { text ->
                if (text != null) CinemaText(text, style = CinemaStyle.Caption, color = CinemaColors.TextTertiary, maxLines = 1)
            }
        }
    }
    // Touch: every action as a worded row; ones that can't run now (a reorder at the list's end) are left out.
    if (!television && moreOpen) CinemaSheet(name, { moreOpen = false }) { dismiss ->
        actions.filter { it.enabled }.forEach {
            SheetRow(it.label, { it.onClick(); dismiss() }, description = it.description, icon = it.icon, danger = it.dangerous)
        }
    }
}

private class RowActionSpec(val icon: ImageVector, val description: String, val label: String, val enabled: Boolean = true,
    val dangerous: Boolean = false, val modifier: Modifier = Modifier, val onClick: () -> Unit)

@Composable
private fun RowAction(icon: ImageVector, description: String, hint: String, onFocusHint: (String, Boolean) -> Unit,
    enabled: Boolean = true, variant: ButtonVariant = ButtonVariant.Ghost, isDangerous: Boolean = false,
    modifier: Modifier = Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(modifier.onFocusChanged { focused = it.hasFocus; onFocusHint(hint, it.hasFocus) }) {
        CinemaIconButton(icon, description, onClick, variant = if (isDangerous && focused) ButtonVariant.Danger else variant,
            size = ButtonSize.Compact, enabled = enabled)
    }
}

/** Enable/disable switch whose spoken name is the action ("Disable Living room"). */
@Composable
private fun AddonSwitch(checked: Boolean, description: String, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    val tv = LocalTelevision.current
    val motion = LocalMotion.current
    val state = rememberControlState()
    val focusedTv = state.focused && tv
    val thumb by animateDpAsState(if (checked) 20.dp else 0.dp, motion.tween(Motion.Short), label = "switch thumb")
    val track by animateColorAsState(if (checked) CinemaColors.Accent else CinemaColors.Surface4, motion.tween(Motion.Short), label = "switch track")
    Box(modifier.size(width = 64.dp, height = if (tv) 40.dp else 48.dp)
        .cinemaControl(state, CinemaShapes.Pill, if (focusedTv) CinemaColors.FocusFill else Color.Transparent, null, true, Role.Switch, null, onToggle, focusScale = 1.08f)
        .semantics { contentDescription = description; stateDescription = if (checked) "On" else "Off" },
        contentAlignment = Alignment.Center) {
        Box(Modifier.size(width = 46.dp, height = 26.dp).clip(CinemaShapes.Pill).background(track)
            .border(1.dp, if (checked) Color.Transparent else CinemaColors.OutlineStrong, CinemaShapes.Pill).padding(3.dp)) {
            Box(Modifier.offset(x = thumb).size(20.dp).clip(CinemaShapes.Circle)
                .background(if (checked) CinemaColors.OnAccent else CinemaColors.TextSecondary))
        }
    }
}

@Composable
private fun AddonManagementDialog(title: String, television: Boolean, onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().desktopNavigation()
            // Compose 1.7 spends an unhandled Back on a focus Exit from the focused field; Back must dismiss the dialog.
            .onKeyEvent { event ->
                if (event.key != Key.Back) false else { if (event.type == KeyEventType.KeyUp) onDismiss(); true }
            }
            .shadow(CinemaElevation.Overlay, CinemaShapes.Xl).clip(CinemaShapes.Xl)
            .background(CinemaColors.Surface3).border(1.dp, CinemaColors.Outline, CinemaShapes.Xl).padding(24.dp)
            .verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            AddonText(title, television, heading = true)
            content()
        }
    }
}

@Composable
private fun AddonLabelInput(value: String, onValueChange: (String) -> Unit, television: Boolean, enabled: Boolean) {
    val requester = remember { FocusRequester() }
    CompositionLocalProvider(LocalTelevision provides television) {
        TvSafeTextField(value, onValueChange, "Local label", Modifier, Modifier.testTag("addon-label-input"), requester,
            placeholder = "Up to 60 characters", enabled = enabled)
    }
    LaunchedEffect(Unit) { requester.requestFocus() }
}

@Composable
internal fun ConfigurationQrDialog(bitmap: Bitmap, television: Boolean, onDismiss: () -> Unit) {
    val closeFocus = remember { FocusRequester() }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Column(Modifier.fillMaxWidth().shadow(CinemaElevation.Overlay, CinemaShapes.Xl).clip(CinemaShapes.Xl)
            .background(CinemaColors.Surface3).border(1.dp, CinemaColors.Outline, CinemaShapes.Xl).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            // The unweighted close action is measured first and always retains its height.
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                AddonText("Setup QR code", television, heading = true)
                AddonText("Scan this QR with another device to configure the addon. Close when finished.", television,
                    muted = true, style = CinemaStyle.BodyM)
                QrCode(bitmap, "Addon configuration QR code", Modifier.widthIn(max = 300.dp).fillMaxWidth())
            }
            AddonAction("Close QR", television, primary = true, modifier = Modifier.fillMaxWidth().focusRequester(closeFocus), action = onDismiss)
        }
        LaunchedEffect(Unit) { closeFocus.requestFocus() }
    }
}

internal fun configurationQr(url: String): Bitmap {
    val matrix = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 600, 600)
    return Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.ARGB_8888).apply {
        val pixels = IntArray(matrix.width * matrix.height) { index -> if (matrix[index % matrix.width, index / matrix.width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
        setPixels(pixels, 0, matrix.width, 0, 0, matrix.width, matrix.height)
    }
}

internal fun safeAddonText(text: String): String = text.replace(Regex("(?i)(?:https?|stremio)://\\S+"), "[private link]").take(1200)

@Composable internal fun SecureAddonInput(active: Boolean) {
    val context = LocalContext.current
    DisposableEffect(context, active) {
        val window = context.activity()?.window
        val alreadySecure = window?.attributes?.flags?.and(WindowManager.LayoutParams.FLAG_SECURE) != 0
        if (active) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if (active && !alreadySecure) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

private tailrec fun Context.activity(): Activity? = when (this) { is Activity -> this; is ContextWrapper -> baseContext.activity(); else -> null }

/**
 * The raw value remains transient. A setup link is visible for review until submitted. A private API token is
 * masked from the first character. Only pressing Paste reads the clipboard, and Connect or Preview is separate.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun AddonManifestInput(value: String, onValueChange: (String) -> Unit, television: Boolean, enabled: Boolean = true,
    label: String = "Setup link", tag: String = "addon-manifest-input", autoFocus: Boolean = true,
    placeholder: String = "Paste or type a link", focusRequester: FocusRequester? = null, onSubmit: () -> Unit = {},
    /** True once the value has been sent on (previewed, installed): it is masked from then on. */
    sent: Boolean = false, privateToken: Boolean = false) {
    var revealed by remember { mutableStateOf(!privateToken && !sent) }
    var pasteFailed by remember { mutableStateOf(false) }
    LaunchedEffect(sent) { if (sent) revealed = false }
    val show = remember { FocusRequester() }
    CompositionLocalProvider(LocalTelevision provides television) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            // Down from the field is the control under it: by distance alone a remote skipped "Show" and the main button.
            TvSafeTextField(value, { typed ->
                pasteFailed = false
                if (typed != value && !privateToken) revealed = true
                if (typed.isEmpty() && privateToken) revealed = false
                onValueChange(typed)
            }, label, Modifier, Modifier.testTag(tag).focusProperties { if (television && value.isNotEmpty()) down = show },
                placeholder = placeholder, leadingIcon = KleerIcons.Link, onClear = { revealed = !privateToken; onValueChange("") },
                focusRequester = focusRequester,
                enabled = enabled, imeAction = ImeAction.Go, onImeAction = { revealed = false; onSubmit() },
                visualTransformation = if (revealed) VisualTransformation.None else PasswordVisualTransformation(),
                input = if (privateToken) FieldInput.Token else FieldInput.Link)
            if (!television && value.isEmpty()) {
                val clipboard = LocalClipboardManager.current
                CinemaButton(if (privateToken) "Paste token" else "Paste link", {
                    val paste = runCatching { clipboard.getText()?.text?.trim() }.getOrNull()
                    pasteFailed = paste.isNullOrEmpty()
                    if (!paste.isNullOrEmpty()) {
                        revealed = !privateToken
                        onValueChange(paste)
                    }
                }, enabled = enabled, size = ButtonSize.Compact)
                if (pasteFailed) InlineBanner(if (privateToken) "Copy your API token from Real-Debrid first."
                    else "Copy your setup link from the addon’s website first.", tone = FeedbackTone.Info)
            }
            if (value.isNotEmpty()) CinemaButton(if (revealed) "Hide" else "Show", { revealed = !revealed },
                Modifier.focusRequester(show).semantics { contentDescription = "${if (revealed) "Hide" else "Show"} $label" },
                variant = ButtonVariant.Ghost, size = ButtonSize.Compact,
                icon = if (revealed) KleerIcons.VisibilityOff else KleerIcons.Visibility)
        }
    }
}
