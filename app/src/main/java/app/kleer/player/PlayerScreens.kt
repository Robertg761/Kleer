package app.kleer.player

import android.text.format.DateFormat
import android.view.KeyEvent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.media3.ui.PlayerView
import app.kleer.playback.*
import app.kleer.ui.CinemaBackground
import app.kleer.ui.CinemaMint
import app.kleer.ui.CinemaOnDark
import app.kleer.ui.CinemaSurface
import app.kleer.ui.LocalTelevision
import java.util.Date
import kotlinx.coroutines.delay

private enum class PlayerSelector { SPEED, PICTURE, SEEK, TIME }
private val speedPresets = listOf(.5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
private val seekSteps = listOf(5_000L, 10_000L, 20_000L, 30_000L, 60_000L)
private fun PlaybackState.canChooseSpeed(): Boolean =
    phase !in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED) &&
        ((!capabilitiesKnown && phase == PlaybackPhase.RESOLVING) || canSetSpeed)
private fun speedLabel(speed: Float): String = "${speed.toString().removeSuffix(".0")}×"
private fun VideoFit.label(): String = when (this) {
    VideoFit.FIT -> "Fit"
    VideoFit.CROP -> "Crop"
    VideoFit.STRETCH -> "Stretch"
}
private fun TimeDisplay.label(): String = when (this) {
    TimeDisplay.ELAPSED_TOTAL -> "Elapsed/total"
    TimeDisplay.REMAINING -> "Remaining"
    TimeDisplay.FINISH_TIME -> "Finish time"
}

/** Attach video only. The application/service controller retains all playback lifecycle ownership. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlayerScreen(controller: PlaybackController, onChooseSource: () -> Unit, modifier: Modifier = Modifier,
    television: Boolean = false, wallClockMs: () -> Long = System::currentTimeMillis) {
    val state by controller.state.collectAsState()
    val input = rememberSeekInputOwner(controller)
    val sourceFocus = remember { FocusRequester() }
    val launcherFocus = remember { PlayerSelector.entries.associateWith { FocusRequester() } }
    var selector by remember { mutableStateOf<PlayerSelector?>(null) }
    var restoreFocus by remember { mutableStateOf<PlayerSelector?>(null) }
    var controlsVisible by rememberSaveable { mutableStateOf(true) }
    val active = state.phase !in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED)
    val showControls = controlsVisible || state.phase == PlaybackPhase.FAILED || state.phase == PlaybackPhase.ENDED
    LaunchedEffect(showControls) { if (showControls) runCatching { sourceFocus.requestFocus() } }
    LaunchedEffect(selector, restoreFocus) {
        if (selector == null) restoreFocus?.let {
            runCatching { launcherFocus.getValue(it).requestFocus() }
            restoreFocus = null
        }
    }
    fun open(kind: PlayerSelector) {
        input.setSelectorOpen(true) // Synchronous cancellation before the dialog is composed.
        restoreFocus = kind
        selector = kind
    }
    fun close() {
        selector = null
        input.setSelectorOpen(false)
    }
    fun accept(update: (PlaybackPreferences) -> PlaybackPreferences) {
        controller.updatePreferences(update(controller.state.value.preferences))
        close()
    }
    val speedAvailable = state.canChooseSpeed()
    val position = input.gesture.previewMs ?: state.positionMs
    val duration = state.knownDuration()
    val latestClock by rememberUpdatedState(wallClockMs)
    var now by remember { mutableLongStateOf(wallClockMs()) }
    val runningFinish = state.preferences.timeDisplay == TimeDisplay.FINISH_TIME &&
        state.phase == PlaybackPhase.PLAYING && state.playWhenReady && duration != null
    LaunchedEffect(runningFinish) {
        if (runningFinish) while (true) {
            now = latestClock()
            delay(500)
        }
    }
    val context = LocalContext.current
    val time = when (state.preferences.timeDisplay) {
        TimeDisplay.ELAPSED_TOTAL -> "${formatPlaybackTime(position)} / ${formatPlaybackTime(duration)}"
        TimeDisplay.REMAINING -> "Remaining ${formatPlaybackTime(remainingTimeMs(position, duration))}"
        TimeDisplay.FINISH_TIME -> {
            val finish = finishTimeEpochMs(position, duration, state.effectiveSpeed,
                state.phase == PlaybackPhase.PLAYING && state.playWhenReady) { now }
            "Finishes ${finish?.let { DateFormat.getTimeFormat(context).format(Date(it)) } ?: "--:--"}"
        }
    }
    CompositionLocalProvider(LocalTelevision provides television) {
        Box(modifier.fillMaxSize().background(CinemaBackground).onPreviewKeyEvent { event ->
            val native = event.nativeKeyEvent
            if (selector != null || !active || native.action != KeyEvent.ACTION_DOWN || native.repeatCount > 0) return@onPreviewKeyEvent false
            when (native.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> {
                    if (controller.state.value.playWhenReady) controller.pause() else controller.resume()
                    true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { controller.resume(); true }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { controller.pause(); true }
                else -> false
            }
        }) {
            if (state.phase != PlaybackPhase.FAILED) {
                Box(Modifier.fillMaxSize().clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = { controlsVisible = !controlsVisible },
                )) {
                    AndroidView(factory = { PlayerView(it).apply { useController = false } },
                        update = { controller.attachVideo(it) }, onRelease = { controller.detachVideo(it) },
                        modifier = Modifier.fillMaxSize())
                }
            }
            if (showControls) {
                Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .background(CinemaBackground.copy(alpha = 0.88f))
                    .safeDrawingPadding()
                    .heightIn(max = 300.dp).verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val status = state.failure?.message ?: when {
                        state.phase == PlaybackPhase.PAUSED -> "Paused"
                        state.phase == PlaybackPhase.ENDED -> "Playback ended"
                        state.sourceStatus == TorrentPlaybackStatus.FINDING_PEERS -> "Finding torrent peers…"
                        state.sourceStatus == TorrentPlaybackStatus.STALLED -> "Waiting for torrent peers…"
                        state.phase == PlaybackPhase.RESOLVING -> "Resolving source…"
                        state.phase == PlaybackPhase.BUFFERING -> "Buffering…"
                        else -> null
                    }
                    status?.let { PlayerText(it) }
                    PlayerText(time)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PlayerAction(if (state.phase == PlaybackPhase.RESOLVING || state.phase == PlaybackPhase.BUFFERING) "Cancel" else "Choose another source",
                            onChooseSource, Modifier.focusRequester(sourceFocus))
                        if (active) {
                            PlayerAction(if (state.playWhenReady) "Pause" else "Play", {
                                if (controller.state.value.playWhenReady) controller.pause() else controller.resume()
                            })
                            PlayerAction("−${state.preferences.seekStepMs / 1000}s", { input.seekStep(false) }, enabled = state.canSeekRelative())
                            PlayerAction("+${state.preferences.seekStepMs / 1000}s", { input.seekStep(true) }, enabled = state.canSeekRelative())
                            PlayerAction("Hide controls", { controlsVisible = false })
                        }
                    }
                    SeekControl(input, state)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PlayerAction("Speed · ${speedLabel(state.preferences.options.speed)}", { open(PlayerSelector.SPEED) },
                            Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.SPEED)).semantics {
                                if (!speedAvailable) stateDescription = "Unavailable for this source"
                            }, enabled = speedAvailable)
                        PlayerAction("Picture · ${state.preferences.options.videoFit.label()}", { open(PlayerSelector.PICTURE) },
                            Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.PICTURE)))
                        PlayerAction("Seek · ${state.preferences.seekStepMs / 1000}s", { open(PlayerSelector.SEEK) },
                            Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.SEEK)))
                        PlayerAction("Time · ${state.preferences.timeDisplay.label()}", { open(PlayerSelector.TIME) },
                            Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.TIME)))
                    }
                    if (active && state.audio.isNotEmpty()) {
                        PlayerText("Audio")
                        state.audio.forEach { track -> PlayerAction((if (track.selected) "✓ " else "") + track.label, { controller.selectAudio(track.id) }) }
                    }
                    if (active && state.subtitles.isNotEmpty()) {
                        PlayerText("Subtitles")
                        val subtitlesOff = state.subtitles.none { it.selected }
                        PlayerAction((if (subtitlesOff) "✓ " else "") + "Off", { controller.selectSubtitle(null) })
                        state.subtitles.forEach { track -> PlayerAction((if (track.selected) "✓ " else "") + track.label, { controller.selectSubtitle(track.id) }) }
                    }
                }
            } else {
                PlayerAction("Show controls", { controlsVisible = true },
                    Modifier.align(Alignment.BottomEnd).safeDrawingPadding().padding(16.dp))
            }
        }
        selector?.let { kind ->
            Dialog(onDismissRequest = ::close) {
                Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(CinemaSurface)) {
                    Column(Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        PlayerText(when (kind) {
                            PlayerSelector.SPEED -> "Playback speed"
                            PlayerSelector.PICTURE -> "Picture size"
                            PlayerSelector.SEEK -> "Seeking"
                            PlayerSelector.TIME -> "Time display"
                        })
                        when (kind) {
                            PlayerSelector.SPEED -> {
                                speedPresets.forEach { speed ->
                                    SelectorOptionRow(speedLabel(speed), state.preferences.options.speed == speed, enabled = speedAvailable) {
                                        if (controller.state.value.canChooseSpeed()) accept { it.copy(options = it.options.copy(speed = speed)) }
                                    }
                                }
                                val custom = state.preferences.options.speed
                                if (custom !in speedPresets) SelectorOptionRow("${speedLabel(custom)} (current)", true, enabled = speedAvailable) {
                                    if (controller.state.value.canChooseSpeed()) accept { it.copy(options = it.options.copy(speed = custom)) }
                                }
                            }
                            PlayerSelector.PICTURE -> VideoFit.entries.forEach { fit ->
                                SelectorOptionRow(fit.label(), state.preferences.options.videoFit == fit) {
                                    accept { it.copy(options = it.options.copy(videoFit = fit)) }
                                }
                            }
                            PlayerSelector.SEEK -> {
                                seekSteps.forEach { step ->
                                    SelectorOptionRow("${step / 1000}s", state.preferences.seekStepMs == step) {
                                        accept { it.copy(seekStepMs = step) }
                                    }
                                }
                                // A separate toggle stays in this selector until a step is chosen.
                                var toggleFocused by remember { mutableStateOf(false) }
                                Row(Modifier.fillMaxWidth()
                                    .onFocusChanged { toggleFocused = it.isFocused }
                                    .border(3.dp, if (toggleFocused) CinemaMint else Color.Transparent, RoundedCornerShape(10.dp))
                                    .toggleable(value = state.preferences.progressiveSeeking, role = Role.Switch,
                                        onValueChange = { value ->
                                            val current = controller.state.value.preferences
                                            controller.updatePreferences(current.copy(progressiveSeeking = value))
                                        }).padding(8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically) {
                                    PlayerText("Progressive seeking")
                                    if (television) {
                                        PlayerText(if (state.preferences.progressiveSeeking) "On" else "Off",
                                            color = if (state.preferences.progressiveSeeking) CinemaMint else CinemaOnDark)
                                    } else {
                                        Switch(checked = state.preferences.progressiveSeeking, onCheckedChange = null,
                                            colors = SwitchDefaults.colors(checkedThumbColor = CinemaBackground, checkedTrackColor = CinemaMint))
                                    }
                                }
                            }
                            PlayerSelector.TIME -> TimeDisplay.entries.forEach { display ->
                                SelectorOptionRow(display.label(), state.preferences.timeDisplay == display) {
                                    accept { it.copy(timeDisplay = display) }
                                }
                            }
                        }
                        PlayerAction("Close", ::close)
                    }
                }
            }
        }
    }
}

@Composable
private fun SelectorOptionRow(label: String, isSelected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PlayerAction(label, onClick, Modifier.semantics { selected = isSelected }, enabled = enabled)
        if (isSelected) PlayerText("✓", color = CinemaMint)
    }
}

@Composable
private fun PlayerText(text: String, color: Color = CinemaOnDark) {
    if (LocalTelevision.current) androidx.tv.material3.Text(text, color = color) else Text(text, color = color)
}

@Composable
private fun PlayerAction(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    if (LocalTelevision.current) {
        androidx.tv.material3.Button(onClick = onClick, modifier = modifier, enabled = enabled) { androidx.tv.material3.Text(label) }
        return
    }
    var focused by remember { mutableStateOf(false) }
    Button(onClick = onClick, modifier = modifier.onFocusChanged { focused = it.isFocused }, enabled = enabled,
        border = BorderStroke(3.dp, if (focused) CinemaMint else Color.Transparent)) { Text(label) }
}
