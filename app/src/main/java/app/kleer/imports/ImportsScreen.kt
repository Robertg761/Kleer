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
import androidx.compose.ui.focus.FocusRequester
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
import kotlinx.coroutines.launch

/** "12s", then "1m 05s": a quiet tabular counter instead of a spoken sentence. */
internal fun formatElapsed(seconds: Int): String {
    val total = seconds.coerceAtLeast(0)
    return if (total < 60) "${total}s" else "${total / 60}m ${(total % 60).toString().padStart(2, '0')}s"
}

private val ImportPaneWidth = 760.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable fun ImportsScreen(controller: ImportController, onBack: () -> Unit) {
    val state by controller.state.collectAsState()
    val tv = LocalTelevision.current
    val motion = LocalMotion.current
    val focus = remember { FocusRequester() }
    val inputFocus = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var pickerUnavailable by remember { mutableStateOf(false) }
    var initialFocusPending by remember { mutableStateOf(true) }
    var inputFocusPending by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { controller.refresh() }
    val document = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { controller.pending(ImportInput.Document(it.toString())) }
    }
    val busy = state.phase == ImportPhase.RESOLVING || state.phase == ImportPhase.SAVING || state.phase == ImportPhase.REMOVING
    LaunchedEffect(inputFocusPending, busy) {
        // Item 0 is the header, item 1 the input card.
        if (inputFocusPending && !busy) listState.scrollToItem(1)
    }
    val pane = Modifier.widthIn(max = ImportPaneWidth).fillMaxWidth()
    val itemFade = motion.tween<Float>(Motion.Medium)
    val itemMove = if (motion.reduced) null else spring<IntOffset>(Spring.DampingRatioNoBouncy, Spring.StiffnessMediumLow, IntOffset.VisibilityThreshold)
    LazyColumn(Modifier.fillMaxSize(), state = listState, horizontalAlignment = Alignment.CenterHorizontally,
        contentPadding = PaddingValues(horizontal = if (tv) 48.dp else 20.dp, vertical = if (tv) 27.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item(key = "header") {
            Row(pane, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                CinemaButton("Back", onBack, Modifier.focusRequester(focus).onGloballyPositioned {
                    // Lazy items attach during layout, after the screen's initial effects can run.
                    if (initialFocusPending) {
                        focus.requestFocus()
                        initialFocusPending = false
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
                    fieldModifier = Modifier.onGloballyPositioned {
                        if (inputFocusPending && !busy) {
                            inputFocus.requestFocus()
                            inputFocusPending = false
                        }
                    }, focusRequester = inputFocus, placeholder = "magnet:?xt=…", leadingIcon = KleerIcons.Link,
                    onClear = { controller.pending(ImportInput.Magnet("")) }, enabled = !busy, singleLine = false,
                    input = FieldInput.Link)
                CinemaListRow("Choose torrent file", Modifier.clip(CinemaShapes.M).background(CinemaColors.Surface2),
                    supporting = "Pick a .torrent from this device", icon = KleerIcons.Folder, enabled = !busy) {
                    pickerUnavailable = false
                    try { document.launch(arrayOf(ImportIntentInput.MIME, "application/octet-stream")) }
                    catch (_: ActivityNotFoundException) { pickerUnavailable = true }
                }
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
                    CinemaButton(if (state.phase == ImportPhase.FAILED) "Retry" else "Open", { controller.open() },
                        variant = ButtonVariant.Primary, icon = Icons.Default.PlayArrow, enabled = ready)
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
                        CinemaButton("Change input", { controller.cancel(); inputFocusPending = true })
                    }
                    if (state.phase != ImportPhase.REMOVING) CinemaButton("Cancel", { controller.cancel() }, variant = ButtonVariant.Ghost)
                }
            }
        }
        state.message?.let { message -> item(key = "message") {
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
                    .clip(CinemaShapes.M).background(CinemaColors.Surface1),
                    supporting = file.detail, icon = KleerIcons.Movie, selected = selected, role = Role.RadioButton,
                    trailing = { RadioMark(selected) }) { controller.choose(file.index) }
            }
            item(key = "choose-actions") { FlowRow(pane, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CinemaButton("Play", { controller.play() }, variant = ButtonVariant.Primary, icon = Icons.Default.PlayArrow,
                    enabled = state.selectedIndex != null)
                CinemaButton("Cancel", { controller.cancel() }, variant = ButtonVariant.Ghost)
            } }
        }
        if (state.entries.isNotEmpty()) {
            item(key = "saved-heading") { SectionHeader("Your imports", pane, supporting = "${state.entries.size} saved") }
            items(state.entries, key = { "saved:${it.id}" }) { entry ->
                val candidate = state.removalCandidate?.id == entry.id
                Column(pane.animateItem(fadeInSpec = itemFade, placementSpec = itemMove, fadeOutSpec = itemFade),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth().clip(CinemaShapes.M).background(CinemaColors.Surface1), verticalAlignment = Alignment.CenterVertically) {
                        CinemaListRow(entry.name, Modifier.weight(1f).semantics { contentDescription = app.kleer.core.SafeDiagnostics.displayText("Open ${entry.name}") },
                            supporting = "Ready to play", icon = KleerIcons.VideoLibrary, enabled = !busy) { controller.reopen(entry) }
                        CinemaIconButton(Icons.Default.Delete, "Remove ${entry.name}", { controller.requestRemoval(entry) },
                            Modifier.padding(end = 8.dp), variant = ButtonVariant.Ghost, size = ButtonSize.Compact, enabled = !busy)
                    }
                    AnimatedVisibility(candidate, enter = expandVertically(motion.tween(Motion.Medium)) + fadeIn(motion.tween(Motion.Medium)),
                        exit = shrinkVertically(motion.tween(Motion.Short)) + fadeOut(motion.tween(Motion.Short))) {
                        Column(Modifier.fillMaxWidth().clip(CinemaShapes.M).background(CinemaColors.Surface3)
                            .border(1.dp, CinemaColors.Error.copy(alpha = .35f), CinemaShapes.M).padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            CinemaText("Remove saved import ${entry.name}?", style = CinemaStyle.TitleS, semanticHeading = true)
                            CinemaText("The original torrent file will stay where it is.", muted = true, style = CinemaStyle.BodyM)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                CinemaButton("Keep import", { controller.cancelRemoval() }, rememberFocusOnAppear(tv))
                                CinemaButton("Remove saved import", { controller.confirmRemoval() }, variant = ButtonVariant.Danger,
                                    icon = Icons.Default.Delete)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Radio indicator for single-choice rows; the row itself carries the RadioButton role and selected state. */
@Composable private fun RadioMark(selected: Boolean) {
    Box(Modifier.size(22.dp).border(2.dp, if (selected) CinemaColors.Accent else CinemaColors.TextTertiary, CinemaShapes.Circle),
        contentAlignment = Alignment.Center) {
        if (selected) Box(Modifier.size(10.dp).clip(CinemaShapes.Circle).background(CinemaColors.Accent))
    }
}
