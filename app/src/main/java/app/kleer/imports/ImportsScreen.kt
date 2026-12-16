package app.kleer.imports

import android.content.ActivityNotFoundException
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kleer.ui.*

@Composable fun ImportsScreen(controller: ImportController, onBack: () -> Unit) {
    val state by controller.state.collectAsState()
    val focus = remember { FocusRequester() }
    var pickerUnavailable by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { controller.refresh(); runCatching { focus.requestFocus() } }
    val document = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { controller.pending(ImportInput.Document(it.toString())) }
    }
    val busy = state.phase == ImportPhase.RESOLVING || state.phase == ImportPhase.SAVING
    BackHandler(state.phase == ImportPhase.CHOOSING || busy) { controller.cancel() }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item { CinemaAction("Back", Modifier.focusRequester(focus), onClick = onBack) }
        item { CinemaText("Open torrent", heading = true); CinemaText("Paste a magnet link or choose a torrent file.", muted = true) }
        item {
            MagnetInputField(
                value = (state.input as? ImportInput.Magnet)?.value.orEmpty(),
                onValueChange = { controller.pending(ImportInput.Magnet(it)) },
                enabled = !busy,
            )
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
            CinemaAction("Open", enabled = state.input != null) { controller.open() }
        }
        if (busy) item {
            CinemaText(if (state.phase == ImportPhase.RESOLVING) "Finding files…" else "Opening your video…")
            CinemaAction("Cancel") { controller.cancel() }
        }
        state.message?.let { message -> item { CinemaText(message, muted = true) } }
        if (state.phase == ImportPhase.CHOOSING) {
            item { CinemaText("Choose a file", heading = true) }
            items(state.files, key = { "file:${it.index}" }) { file ->
                CinemaAction((if (file.index == state.selectedIndex) "✓ " else "") + file.name) { controller.choose(file.index) }
            }
            item { Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                CinemaAction("Play", enabled = state.selectedIndex != null) { controller.play() }
                CinemaAction("Cancel") { controller.cancel() }
            } }
        }
        if (state.entries.isNotEmpty()) {
            item { CinemaText("Your imports", heading = true) }
            items(state.entries, key = { "saved:${it.id}" }) { item ->
                CinemaAction("Open ${item.name}", enabled = !busy) { controller.reopen(item) }
            }
        }
    }
}

@Composable
private fun MagnetInputField(value: String, onValueChange: (String) -> Unit, enabled: Boolean) {
    val label = "Magnet link"
    if (LocalTelevision.current) {
        var focused by remember { mutableStateOf(false) }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CinemaText(label, muted = true)
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                enabled = enabled,
                maxLines = 3,
                textStyle = TextStyle(color = if (enabled) CinemaOnDark else Color.LightGray, fontSize = 18.sp),
                cursorBrush = SolidColor(CinemaMint),
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .semantics { contentDescription = label }
                    .onFocusChanged { focused = it.isFocused }
                    .border(if (focused) 3.dp else 1.dp, if (focused) CinemaMint else Color.Gray, RoundedCornerShape(12.dp))
                    .padding(16.dp),
            )
        }
    } else {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            label = { Text(label) },
            modifier = Modifier.fillMaxWidth(),
            maxLines = 3,
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = CinemaOnDark, unfocusedTextColor = CinemaOnDark,
                disabledTextColor = Color.LightGray, cursorColor = CinemaMint,
                focusedLabelColor = CinemaMint, unfocusedLabelColor = Color.LightGray,
                focusedBorderColor = CinemaMint, unfocusedBorderColor = Color.Gray,
            ),
        )
    }
}
