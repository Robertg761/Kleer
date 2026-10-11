package app.kleer.imports

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.kleer.ui.*
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable fun ImportsScreen(controller: ImportController, onBack: () -> Unit) {
    val state by controller.state.collectAsState()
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
        if (inputFocusPending && !busy) listState.scrollToItem(2)
    }
    LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item { CinemaAction("Back", Modifier.focusRequester(focus).onGloballyPositioned {
            // Lazy items attach during layout, after the screen's initial effects can run.
            if (initialFocusPending) {
                focus.requestFocus()
                initialFocusPending = false
            }
        }, onClick = onBack) }
        item { CinemaText("Open torrent", heading = true); CinemaText("Paste a magnet link or choose a torrent file.", muted = true) }
        item {
            OutlinedTextField(value = (state.input as? ImportInput.Magnet)?.value.orEmpty(),
                onValueChange = { controller.pending(ImportInput.Magnet(it)) }, enabled = !busy,
                label = { Text("Magnet link") }, modifier = Modifier.fillMaxWidth().focusRequester(inputFocus)
                    .onGloballyPositioned {
                        if (inputFocusPending && !busy) {
                            inputFocus.requestFocus()
                            inputFocusPending = false
                        }
                    }, maxLines = 3,
                colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                    disabledTextColor = Color.LightGray, cursorColor = CinemaMint, focusedLabelColor = CinemaMint,
                    unfocusedLabelColor = Color.LightGray, focusedBorderColor = CinemaMint, unfocusedBorderColor = Color.Gray))
        }
        item { CinemaAction("Choose torrent file", enabled = !busy) {
            pickerUnavailable = false
            try { document.launch(arrayOf(ImportIntentInput.MIME, "application/octet-stream")) }
            catch (_: ActivityNotFoundException) { pickerUnavailable = true }
        } }
        if (pickerUnavailable) item {
            CinemaText("This device has no file picker. Paste a magnet link above to open a torrent.", muted = true)
        }
        if (state.input is ImportInput.Document) item { CinemaText("Torrent file selected. Choose Open to find its files.", muted = true) }
        if (state.phase == ImportPhase.INPUT || state.phase == ImportPhase.FAILED) item {
            CinemaAction(if (state.phase == ImportPhase.FAILED) "Retry" else "Open", primary = true,
                enabled = state.input != null) { controller.open() }
        }
        if (busy) item {
            val status = when (state.phase) {
                ImportPhase.RESOLVING -> if (state.metadataWaiting) "Waiting for peers to share the video files…" else "Finding files…"
                ImportPhase.REMOVING -> "Removing saved import…"
                else -> "Opening your video…"
            }
            CinemaText(status, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (state.phase == ImportPhase.RESOLVING) {
                CinemaText("Elapsed: ${state.metadataElapsedSeconds} seconds", muted = true)
                if (state.metadataWaiting) {
                    CinemaText("Peers may be unavailable. You can retry discovery or change the input.", muted = true)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        CinemaAction("Retry finding files") { controller.open() }
                        CinemaAction("Change input") { controller.cancel(); inputFocusPending = true }
                    }
                }
            }
            if (state.phase != ImportPhase.REMOVING) CinemaAction("Cancel") { controller.cancel() }
        }
        state.message?.let { message -> item {
            CinemaText(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, muted = true)
            if (state.capacityReached && state.entries.isNotEmpty()) CinemaAction("Manage saved imports") {
                scope.launch { listState.animateScrollToItem((listState.layoutInfo.totalItemsCount - state.entries.size - 1).coerceAtLeast(0)) }
            }
        } }
        if (state.phase == ImportPhase.CHOOSING) {
            item {
                CinemaText("Choose a file", heading = true)
                CinemaText("${state.files.size} playable video ${if (state.files.size == 1) "file" else "files"} found",
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite }, muted = true)
            }
            items(state.files, key = { "file:${it.index}" }) { file ->
                CinemaAction("${file.name} · ${file.detail}", selected = file.index == state.selectedIndex) { controller.choose(file.index) }
            }
            item { FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                CinemaAction("Play", primary = true, enabled = state.selectedIndex != null) { controller.play() }
                CinemaAction("Cancel") { controller.cancel() }
            } }
        }
        if (state.entries.isNotEmpty()) {
            item { CinemaText("Your imports", heading = true) }
            items(state.entries, key = { "saved:${it.id}" }) { entry ->
                CinemaAction("Open ${entry.name}", enabled = !busy) { controller.reopen(entry) }
                CinemaAction("Remove ${entry.name}", enabled = !busy) { controller.requestRemoval(entry) }
                if (state.removalCandidate?.id == entry.id) {
                    CinemaText("Remove saved import ${entry.name}?", heading = true)
                    CinemaText("The original torrent file will stay where it is.", muted = true)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        CinemaAction("Keep import") { controller.cancelRemoval() }
                        CinemaAction("Remove saved import", primary = true) { controller.confirmRemoval() }
                    }
                }
            }
        }
    }
}
