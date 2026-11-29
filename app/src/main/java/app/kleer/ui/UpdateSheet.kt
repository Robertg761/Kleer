package app.kleer.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.kleer.update.AppUpdater
import app.kleer.update.ReleaseInfo
import app.kleer.update.ReleaseNotes
import app.kleer.update.UpdatePhase
import app.kleer.update.UpdateState
import kotlinx.coroutines.launch

/** The update card: what's new in the release, then Download, its progress, and Install. */
@Composable fun UpdateSheet(updater: AppUpdater, onDismiss: () -> Unit) {
    val state by updater.state.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var launching by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val info = state.available ?: return
    UpdateSheetContent(info, state, launching, error, onDownload = updater::download, onCancel = updater::cancel,
        onInstall = {
            launching = true; error = ""
            scope.launch {
                try { updater.install { context.startActivity(it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) } }
                catch (e: Exception) { error = e.message ?: "Android couldn't open the installer." }
                finally { launching = false }
            }
        }, onDismiss = onDismiss)
}

@Composable internal fun UpdateSheetContent(info: ReleaseInfo, state: UpdateState, launching: Boolean, error: String,
    onDownload: () -> Unit, onCancel: () -> Unit, onInstall: () -> Unit, onDismiss: () -> Unit) {
    val focus = remember { FocusRequester() }
    CinemaSheet("Kleer ${info.version} is available", onDismiss, focus) { dismiss ->
        // The first action changes with the phase; keep TV focus on it as it does.
        LaunchedEffect(state.phase) { withFrameNanos { }; runCatching { focus.requestFocus() } }
        Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CinemaText("Version ${info.version} · ${"%.0f".format(info.size / 1_000_000.0)} MB · you have ${state.installedVersion}",
                style = CinemaStyle.BodyS, color = CinemaColors.TextTertiary)
            if (info.notes.isNotBlank()) ReleaseNotesText(info.notes)
        }
        when (state.phase) {
            UpdatePhase.DOWNLOADING, UpdatePhase.VERIFYING -> {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    CinemaText(if (state.phase == UpdatePhase.VERIFYING) "Checking the download…" else "Downloading… ${(state.progress * 100).toInt()}%",
                        style = CinemaStyle.BodyM)
                    LinearProgressIndicator(progress = { state.progress }, Modifier.fillMaxWidth(),
                        color = CinemaColors.Accent, trackColor = CinemaColors.Surface4)
                }
                SheetRow("Cancel download", onCancel, Modifier.focusRequester(focus))
            }
            UpdatePhase.READY -> SheetRow(if (launching) "Opening the installer…" else "Install update", onInstall,
                Modifier.focusRequester(focus), icon = KleerIcons.Download,
                supporting = "Android asks you to confirm. If it asks to allow installs from Kleer, allow it, come back and press Install again.")
            else -> SheetRow(if (state.phase == UpdatePhase.ERROR) "Try again" else "Download update", onDownload,
                Modifier.focusRequester(focus), icon = KleerIcons.Download,
                supporting = "Your addons, library and progress stay as they are.")
        }
        listOf(state.message, error).filter { it.isNotBlank() }.forEach {
            CinemaText(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = CinemaStyle.BodyS, color = CinemaColors.Error)
        }
        SheetRow("Later", dismiss)
    }
}

/** Release notes with their headings, bullets and bold text, in the app's type. */
@Composable private fun ReleaseNotesText(notes: String) {
    val blocks = remember(notes) { ReleaseNotes.parse(notes) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        blocks.forEach { block ->
            val text = ReleaseNotes.inline(block.text).joinToString("") { it.text }
            when (block.kind) {
                ReleaseNotes.Kind.HEADING -> CinemaText(text, Modifier.padding(top = 4.dp), style = CinemaStyle.TitleS)
                ReleaseNotes.Kind.PARAGRAPH -> CinemaText(text, style = CinemaStyle.BodyM, color = CinemaColors.TextSecondary)
                ReleaseNotes.Kind.BULLET -> Row(Modifier.padding(start = (block.level * 16).dp)) {
                    CinemaText(if (block.level == 0) "•" else "◦", Modifier.width(18.dp), style = CinemaStyle.BodyM, color = CinemaColors.Accent)
                    CinemaText(text, Modifier.weight(1f), style = CinemaStyle.BodyM, color = CinemaColors.TextSecondary)
                }
            }
        }
    }
}

/**
 * The one place the update card is shown, above either shell. It opens by itself once for each new release an automatic
 * check finds, and from Settings; never over the player.
 */
@Composable fun UpdatePrompt(updater: AppUpdater) {
    val state by updater.state.collectAsState()
    val open by updater.sheetOpen.collectAsState()
    val playing by app.kleer.player.PlayerPresence.shown.collectAsState()
    val info = state.available
    LaunchedEffect(info?.version) { if (info != null) updater.promptOnce(info) }
    if (open && info != null && !playing) UpdateSheet(updater, onDismiss = updater::closeSheet)
}
