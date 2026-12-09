package app.kleer.imports

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.kleer.ui.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** "12s", then "1m 05s": a quiet tabular counter instead of a spoken sentence. */
internal fun formatElapsed(seconds: Int): String {
    val total = seconds.coerceAtLeast(0)
    return if (total < 60) "${total}s" else "${total / 60}m ${(total % 60).toString().padStart(2, '0')}s"
}

private val ImportPaneWidth = 760.dp

@OptIn(ExperimentalLayoutApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable fun ImportsScreen(controller: ImportController, onBack: () -> Unit) {
    val state by controller.state.collectAsState()
    val tv = LocalTelevision.current
    val motion = LocalMotion.current
    val focus = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var pickerUnavailable by remember { mutableStateOf(false) }
    var initialFocusPending by remember { mutableStateOf(true) }
    // Where a remote's focus can be sent by name ("input", "open", "cancel", "play", "file:3", "saved:<id>", "bin:<id>",
    // "keep"), and which of them holds it now.
    val places = remember { mutableMapOf<String, FocusRequester>() }
    var focusedPlace by remember { mutableStateOf<String?>(null) }
    fun place(name: String) = Modifier.focusRequester(places.getOrPut(name) { FocusRequester() })
        .onFocusChanged { if (it.isFocused) focusedPlace = name else if (focusedPlace == name) focusedPlace = null }
    LaunchedEffect(Unit) { controller.refresh() }
    val document = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { controller.pending(ImportInput.Document(it.toString())) }
    }
    val busy = state.phase == ImportPhase.RESOLVING || state.phase == ImportPhase.SAVING || state.phase == ImportPhase.REMOVING
    // A failure to open is said beside Retry, and a failure to remove inside the question, not in a banner further down.
    val bannerMessage = state.message?.takeIf { state.phase != ImportPhase.FAILED && state.removalCandidate == null }
    // The list's items in order, to find the one a place lives in when it is not on screen.
    val itemKeys by rememberUpdatedState(buildList {
        add("header"); add("input")
        if (busy) add("status")
        if (bannerMessage != null) add("message")
        if (state.phase == ImportPhase.CHOOSING) { add("choose"); state.files.forEach { add("file:${it.index}") }; add("choose-actions") }
        if (state.entries.isNotEmpty()) { add("saved-heading"); state.entries.forEach { add("saved:${it.id}") } }
    })
    /** Sends a remote's focus to [name]: lazy items attach after layout, so it is asked until it takes. */
    suspend fun land(name: String) {
        val item = when {
            name == "cancel" -> "status"
            name == "open" || name == "input" -> "input"
            name == "play" -> "choose-actions"
            name == "keep" -> state.removalCandidate?.let { "saved:${it.id}" } ?: return
            name.startsWith("bin:") -> "saved:" + name.removePrefix("bin:")
            else -> name
        }
        repeat(15) {
            withFrameNanos { }
            if (focusedPlace == name) return
            if (listState.layoutInfo.visibleItemsInfo.none { it.key == item }) itemKeys.indexOf(item).takeIf { it >= 0 }?.let { runCatching { listState.scrollToItem(it) } }
            runCatching { places[name]?.requestFocus() }
            delay(40)
        }
    }
    // With a remote, every step puts focus on what the viewer will want next. Before this, each step removed or
    // disabled the control that was pressed, focus fell to "Back" at the top, and a second OK left the screen.
    val seen = remember { object { var phase = state.phase; var entries = state.entries.map { it.id }; var candidate: String? = null } }
    var opener by remember { mutableStateOf<String?>(null) }
    val entryIds = state.entries.map { it.id }
    if (tv) LaunchedEffect(state.phase, state.removalCandidate?.id, entryIds) {
        val from = seen.phase; val before = seen.entries; val asked = seen.candidate
        seen.phase = state.phase; seen.entries = entryIds; seen.candidate = state.removalCandidate?.id
        val removed = before.indexOfFirst { it !in entryIds }
        val goal = when {
            state.phase == ImportPhase.RESOLVING || state.phase == ImportPhase.SAVING -> "cancel".takeIf { from != state.phase }
            state.phase == ImportPhase.CHOOSING && from == ImportPhase.SAVING -> "play"
            // A quick answer can skip "finding files" altogether, so any other way in counts.
            state.phase == ImportPhase.CHOOSING && from != ImportPhase.CHOOSING -> "file:${state.selectedIndex ?: state.files.firstOrNull()?.index}"
            state.phase == ImportPhase.FAILED -> "open".takeIf { from != ImportPhase.FAILED }
            state.phase == ImportPhase.REMOVING -> null
            // Removed: the row that took its place, else the one before it, else the field.
            from == ImportPhase.REMOVING && removed >= 0 -> (before.getOrNull(removed + 1) ?: before.getOrNull(removed - 1))?.let { "saved:$it" } ?: "input"
            // A removal that failed leaves focus on the button that was pressed, to try again.
            state.removalCandidate != null -> "keep".takeIf { asked != seen.candidate }
            // "Keep import": back on the button that asked.
            asked != null -> "bin:$asked".takeIf { asked in entryIds }
            from != ImportPhase.INPUT -> opener?.takeIf { it in entryIds }?.let { "saved:$it" } ?: "input"
            else -> null
        } ?: return@LaunchedEffect
        if (state.phase == ImportPhase.INPUT) opener = null
        land(goal)
    }
    val pane = Modifier.widthIn(max = ImportPaneWidth).fillMaxWidth()
    val itemFade = motion.tween<Float>(Motion.Medium)
    val itemMove = if (motion.reduced) null else spring<IntOffset>(Spring.DampingRatioNoBouncy, Spring.StiffnessMediumLow, IntOffset.VisibilityThreshold)
    TvEdgeMargins { LazyColumn(Modifier.fillMaxSize(), state = listState, horizontalAlignment = Alignment.CenterHorizontally,
        // Slack under the last row on a television, so a focused control never sits on the screen's edge.
        contentPadding = PaddingValues(start = if (tv) 48.dp else 20.dp, end = if (tv) 48.dp else 20.dp, top = if (tv) 27.dp else 16.dp,
            bottom = if (tv) 54.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        pinnedHeader(tv) {
            Row(pane, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                CinemaButton("Back", onBack, Modifier.focusRequester(focus).onGloballyPositioned {
                    // Lazy items attach during layout, after the screen's initial effects can run.
                    if (initialFocusPending) {
                        initialFocusPending = false
                        // A remote starts on the field (or on what is already under way), never on Back.
                        if (tv) scope.launch { land(when (state.phase) {
                            ImportPhase.RESOLVING, ImportPhase.SAVING -> "cancel"
                            ImportPhase.CHOOSING -> "file:${state.selectedIndex ?: state.files.firstOrNull()?.index}"
                            ImportPhase.FAILED -> "open"
                            else -> "input"
                        }) } else focus.requestFocus()
                    }
                }, variant = ButtonVariant.Glass, size = ButtonSize.Compact, icon = Icons.AutoMirrored.Filled.ArrowBack)
                Column(Modifier.weight(1f)) {
                    CinemaText("Open torrent", heading = true, style = CinemaStyle.Headline)
                    CinemaText("Paste a magnet link or choose a torrent file.", muted = true, style = CinemaStyle.BodyM)
                }
            }
        }
        item(key = "input") {
            Column(pane.clip(CinemaShapes.L).background(CinemaColors.Surface1).border(1.dp, CinemaColors.Outline, CinemaShapes.L).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                TvSafeTextField(value = (state.input as? ImportInput.Magnet)?.value.orEmpty(),
                    onValueChange = { controller.pending(ImportInput.Magnet(it)) }, label = "Magnet link",
                    fieldModifier = Modifier.onFocusChanged { if (it.isFocused) focusedPlace = "input" else if (focusedPlace == "input") focusedPlace = null },
                    focusRequester = places.getOrPut("input") { FocusRequester() }, placeholder = "magnet:?xt=…", leadingIcon = KleerIcons.Link,
                    onClear = if (busy) null else ({ controller.pending(ImportInput.Magnet("")) }), enabled = !busy, singleLine = false,
                    input = FieldInput.Link)
                CinemaListRow("Choose torrent file", Modifier.clip(CinemaShapes.M).background(CinemaColors.Surface2),
                    supporting = "Pick a .torrent from this device", icon = KleerIcons.Folder, enabled = !busy) {
                    pickerUnavailable = false
                    try { document.launch(arrayOf(ImportIntentInput.MIME, "application/octet-stream")) }
                    catch (_: ActivityNotFoundException) { pickerUnavailable = true }
                }
                // A magnet link is long: on a TV a phone can paste it instead of the remote typing it (issue #67).
                if (tv) app.kleer.addons.SendFromPhoneAction(true,
                    app.kleer.addons.HandoffForm.Link("Open a torrent in Kleer", "Paste a magnet link and send it to the TV.", "Magnet link"),
                    title = "Send a magnet link from your phone",
                    noNetwork = "This TV isn't on a home network Kleer can share. Type the link with the remote instead.",
                    enabled = !busy) { link -> controller.pending(ImportInput.Magnet(link)); controller.open() }
                if (pickerUnavailable) InlineBanner("This device has no file picker. Paste a magnet link above to open a torrent.")
                if (state.input is ImportInput.Document) Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Default.Check, null, Modifier.size(18.dp), tint = CinemaColors.Accent)
                    CinemaText("Torrent file selected. Choose Open to find its files.", muted = true, style = CinemaStyle.BodyM)
                }
                if (state.phase == ImportPhase.INPUT || state.phase == ImportPhase.FAILED) {
                    val ready = when (val input = state.input) {
                        null -> false
                        is ImportInput.Magnet -> input.value.isNotBlank()
                        is ImportInput.Document -> true
                    }
                    CinemaButton(if (state.phase == ImportPhase.FAILED) "Retry" else "Open", { controller.open() }, place("open"),
                        variant = ButtonVariant.Primary, icon = Icons.Default.PlayArrow, enabled = ready)
                    if (state.phase == ImportPhase.FAILED) state.message?.let { InlineBanner(it, tone = FeedbackTone.Error) }
                }
            }
        }
        if (busy) item(key = "status") {
            Column(pane.animateItem(fadeInSpec = itemFade, placementSpec = itemMove, fadeOutSpec = itemFade)
                .clip(CinemaShapes.L).background(CinemaColors.Surface1).border(1.dp, CinemaColors.Outline, CinemaShapes.L).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                val status = when (state.phase) {
                    ImportPhase.RESOLVING -> if (state.metadataWaiting) "Waiting for peers to share the video files…" else "Finding files…"
                    ImportPhase.REMOVING -> "Removing saved import…"
                    else -> "Opening your video…"
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    CircularProgressIndicator(Modifier.size(24.dp), color = CinemaColors.Accent, strokeWidth = 2.5.dp, trackColor = Color.Transparent)
                    CinemaText(status, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, style = CinemaStyle.TitleS)
                    // The running clock is deliberately not a live region: it must never be announced every second.
                    if (state.phase == ImportPhase.RESOLVING) CinemaText(formatElapsed(state.metadataElapsedSeconds),
                        Modifier.testTag("import-elapsed"), style = CinemaStyle.Caption, color = CinemaColors.TextTertiary, tabular = true)
                }
                if (state.phase == ImportPhase.RESOLVING && state.metadataWaiting)
                    CinemaText("Peers may be unavailable. You can retry discovery or change the input.", muted = true, style = CinemaStyle.BodyM)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.phase == ImportPhase.RESOLVING && state.metadataWaiting) {
                        CinemaButton("Retry finding files", { controller.open() })
                        CinemaButton("Change input", { controller.cancel(); scope.launch { land("input") } })
                    }
                    if (state.phase != ImportPhase.REMOVING) CinemaButton("Cancel", { controller.cancel() }, place("cancel"), variant = ButtonVariant.Ghost)
                }
            }
        }
        bannerMessage?.let { message -> item(key = "message") {
            InlineBanner(message, pane.animateItem(fadeInSpec = itemFade, placementSpec = itemMove, fadeOutSpec = itemFade)) {
                if (state.capacityReached && state.entries.isNotEmpty()) CinemaButton("Manage saved imports", {
                    scope.launch { listState.animateScrollToItem((listState.layoutInfo.totalItemsCount - state.entries.size - 1).coerceAtLeast(0)) }
                }, size = ButtonSize.Compact)
            }
        } }
        if (state.phase == ImportPhase.CHOOSING) {
            item(key = "choose") {
                Column(pane, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    CinemaText("Choose a file", heading = true)
                    CinemaText("${state.files.size} playable video ${if (state.files.size == 1) "file" else "files"} found",
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite }, muted = true, style = CinemaStyle.BodyM)
                }
            }
            items(state.files, key = { "file:${it.index}" }) { file ->
                val selected = file.index == state.selectedIndex
                CinemaListRow(file.name, pane.animateItem(fadeInSpec = itemFade, placementSpec = itemMove, fadeOutSpec = itemFade)
                    .clip(CinemaShapes.M).background(CinemaColors.Surface1).then(place("file:${file.index}")),
                    supporting = file.detail, icon = KleerIcons.Movie, selected = selected, role = Role.RadioButton,
                    trailing = { RadioMark(selected) }) { controller.choose(file.index) }
            }
            // Play is the wide one: Down from the last file lands on it, not on Cancel.
            item(key = "choose-actions") { Row(pane, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CinemaButton("Play", { controller.play() }, Modifier.weight(1f).then(place("play")), variant = ButtonVariant.Primary,
                    icon = Icons.Default.PlayArrow, enabled = state.selectedIndex != null)
                CinemaButton("Cancel", { controller.cancel() }, variant = ButtonVariant.Ghost)
            } }
        }
        if (state.entries.isNotEmpty()) {
            item(key = "saved-heading") { SectionHeader("Your imports", pane, supporting = "${state.entries.size} saved") }
            items(state.entries, key = { "saved:${it.id}" }) { entry ->
                val candidate = state.removalCandidate?.id == entry.id
                // The question opens under its row: bring all of it onto the screen, and keep "Keep import" the first
                // stop below the row, so the red button is never the one a blind Down lands on.
                val whole = remember { BringIntoViewRequester() }
                LaunchedEffect(candidate, state.message) { if (candidate) { delay(Motion.Medium.toLong() + 60); runCatching { whole.bringIntoView() } } }
                val toKeep = Modifier.focusProperties { if (candidate) places["keep"]?.let { down = it } }
                Column(pane.animateItem(fadeInSpec = itemFade, placementSpec = itemMove, fadeOutSpec = itemFade).bringIntoViewRequester(whole),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth().clip(CinemaShapes.M).background(CinemaColors.Surface1), verticalAlignment = Alignment.CenterVertically) {
                        CinemaListRow(entry.name, Modifier.weight(1f).then(place("saved:${entry.id}")).then(toKeep)
                            .semantics { contentDescription = app.kleer.core.SafeDiagnostics.displayText("Open ${entry.name}") },
                            supporting = "Ready to play", icon = KleerIcons.VideoLibrary, enabled = !busy) { opener = entry.id; controller.reopen(entry) }
                        CinemaIconButton(Icons.Default.Delete, "Remove ${entry.name}", { controller.requestRemoval(entry) },
                            Modifier.padding(end = 8.dp).then(place("bin:${entry.id}")).then(toKeep), variant = ButtonVariant.Ghost, size = ButtonSize.Compact, enabled = !busy)
                    }
                    AnimatedVisibility(candidate, enter = expandVertically(motion.tween(Motion.Medium)) + fadeIn(motion.tween(Motion.Medium)),
                        exit = shrinkVertically(motion.tween(Motion.Short)) + fadeOut(motion.tween(Motion.Short))) {
                        Column(Modifier.fillMaxWidth().clip(CinemaShapes.M).background(CinemaColors.Surface3)
                            .border(1.dp, CinemaColors.Error.copy(alpha = .35f), CinemaShapes.M).padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            CinemaText("Remove saved import ${entry.name}?", style = CinemaStyle.TitleS, semanticHeading = true)
                            CinemaText("The original torrent file will stay where it is.", muted = true, style = CinemaStyle.BodyM)
                            if (candidate) state.message?.let { InlineBanner(it, tone = FeedbackTone.Error) }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                CinemaButton("Keep import", { controller.cancelRemoval() }, if (candidate) place("keep") else Modifier)
                                CinemaButton(if (state.phase == ImportPhase.REMOVING) "Removing…" else "Remove saved import", { controller.confirmRemoval() },
                                    variant = ButtonVariant.Danger, icon = Icons.Default.Delete, enabled = state.phase != ImportPhase.REMOVING)
                            }
                        }
                    }
                }
            }
        }
    } }
}

/** Radio indicator for single-choice rows; the row itself carries the RadioButton role and selected state. */
@Composable private fun RadioMark(selected: Boolean) {
    Box(Modifier.size(22.dp).border(2.dp, if (selected) CinemaColors.Accent else CinemaColors.TextTertiary, CinemaShapes.Circle),
        contentAlignment = Alignment.Center) {
        if (selected) Box(Modifier.size(10.dp).clip(CinemaShapes.Circle).background(CinemaColors.Accent))
    }
}
