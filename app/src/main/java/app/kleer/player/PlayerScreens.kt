package app.kleer.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.ui.PlayerView
import app.kleer.playback.*

/** Attach video only. The application/service controller retains all playback lifecycle ownership. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlayerScreen(controller: PlaybackController, onChooseSource: () -> Unit, modifier: Modifier = Modifier, television: Boolean = false) {
    val state by controller.state.collectAsState()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    CompositionLocalProvider(LocalTelevision provides television) {
    Column(modifier.fillMaxSize()) {
        if (state.phase != PlaybackPhase.FAILED) {
            AndroidView(factory = { PlayerView(it).apply { useController = false } },
                update = { controller.attachVideo(it) }, onRelease = { controller.detachVideo(it) },
                modifier = Modifier.fillMaxWidth().weight(1f))
        }
        Column(Modifier.fillMaxWidth().heightIn(max = 300.dp).verticalScroll(rememberScrollState()).padding(16.dp)) {
            PlayerText(state.failure?.message ?: when {
                state.phase == PlaybackPhase.PAUSED -> "Paused · ${state.positionMs / 1000}s"
                state.phase == PlaybackPhase.ENDED -> "Playback ended"
                state.sourceStatus == TorrentPlaybackStatus.FINDING_PEERS -> "Finding torrent peers…"
                state.sourceStatus == TorrentPlaybackStatus.STALLED -> "Waiting for torrent peers…"
                state.phase == PlaybackPhase.RESOLVING -> "Resolving source…"
                state.phase == PlaybackPhase.BUFFERING -> "Buffering…"
                else -> "${state.positionMs / 1000}s / ${state.durationMs / 1000}s"
            })
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PlayerAction(if (state.phase == PlaybackPhase.RESOLVING || state.phase == PlaybackPhase.BUFFERING) "Cancel" else "Choose another source",
                    onChooseSource, Modifier.focusRequester(focus))
                if (state.phase !in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED)) {
                    PlayerAction(if (state.playWhenReady) "Pause" else "Play", {
                        if (state.playWhenReady) controller.pause() else controller.resume()
                    })
                    PlayerAction("−10s", { controller.seekTo((state.positionMs - 10_000).coerceAtLeast(0)) })
                    PlayerAction("+10s", { controller.seekTo(state.positionMs + 10_000) })
                }
                PlayerAction("Stop", onChooseSource)
            }
            val canSelectTracks = state.phase !in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED)
            if (canSelectTracks && state.audio.isNotEmpty()) {
                PlayerText("Audio")
                state.audio.forEach { track -> PlayerAction((if (track.selected) "✓ " else "") + track.label, { controller.selectAudio(track.id) }) }
            }
            if (canSelectTracks && state.subtitles.isNotEmpty()) {
                PlayerText("Subtitles")
                PlayerAction("Off", { controller.selectSubtitle(null) })
                state.subtitles.forEach { track -> PlayerAction((if (track.selected) "✓ " else "") + track.label, { controller.selectSubtitle(track.id) }) }
            }
        }
    }
    }
}

private val LocalTelevision = staticCompositionLocalOf { false }

@Composable
private fun PlayerText(text: String) {
    if (LocalTelevision.current) androidx.tv.material3.Text(text) else Text(text)
}

@Composable
private fun PlayerAction(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    if (LocalTelevision.current) {
        androidx.tv.material3.Button(onClick = onClick, modifier = modifier) { androidx.tv.material3.Text(label) }
        return
    }
    var focused by remember { mutableStateOf(false) }
    Button(onClick = onClick, modifier = modifier.onFocusChanged { focused = it.isFocused },
        border = BorderStroke(3.dp, if (focused) MaterialTheme.colorScheme.onSurface else Color.Transparent)) { Text(label) }
}
