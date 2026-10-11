package app.kleer.player

import android.text.format.DateFormat
import android.app.Activity
import android.content.ContextWrapper
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import app.kleer.ui.CinemaAction
import app.kleer.ui.CinemaText
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.media3.ui.PlayerView
import app.kleer.playback.*
import java.util.Date
import kotlinx.coroutines.delay

private enum class PlayerSelector { SETTINGS, TRACKS, SLEEP, SPEED, PICTURE, SEEK, TIME }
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
    television: Boolean = false, wallClockMs: () -> Long = System::currentTimeMillis, title: String = "",
    nextEpisodeLabel: String? = null, onNextEpisode: () -> Unit = {},
    pictureInPicture: Boolean = false, onPictureInPicture: (() -> Unit)? = null) {
    val state by controller.state.collectAsState()
    val input = rememberSeekInputOwner(controller)
    val sourceFocus = remember { FocusRequester() }
    val launcherFocus = remember { PlayerSelector.entries.associateWith { FocusRequester() } }
    var selector by remember { mutableStateOf<PlayerSelector?>(null) }
    var restoreFocus by remember { mutableStateOf<PlayerSelector?>(null) }
    var controlsVisible by remember { mutableStateOf(true) }
    var controlsLocked by remember { mutableStateOf(false) }
    val sleepRemaining by controller.sleepTimer.remainingMs.collectAsState()
    var lastInteraction by remember { mutableLongStateOf(SystemClock.uptimeMillis()) }
    var videoView by remember { mutableStateOf<PlayerView?>(null) }
    val revealFocus = remember { FocusRequester() }
    LaunchedEffect(state.phase) {
        if (state.phase in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED, PlaybackPhase.RESOLVING, PlaybackPhase.PAUSED)) {
            controlsVisible = true; controlsLocked = false
        }
    }
    LaunchedEffect(selector, restoreFocus) {
        if (selector == null && controlsVisible && !pictureInPicture) restoreFocus?.let {
            launcherFocus.getValue(it).requestFocus()
            restoreFocus = null
        }
    }
    fun open(kind: PlayerSelector) {
        input.setSelectorOpen(true) // Synchronous cancellation before the dialog is composed.
        restoreFocus = null
        selector = kind
    }
    fun closeAll(restore: Boolean = true) {
        restoreFocus = if (restore) when (selector) {
            PlayerSelector.TRACKS -> PlayerSelector.TRACKS
            else -> PlayerSelector.SETTINGS
        } else null
        selector = null
        input.setSelectorOpen(false)
    }
    fun close() {
        val closing = selector
        if (closing in setOf(PlayerSelector.SPEED, PlayerSelector.PICTURE, PlayerSelector.SEEK, PlayerSelector.TIME, PlayerSelector.SLEEP)) {
            selector = PlayerSelector.SETTINGS
            restoreFocus = closing
        } else closeAll()
    }
    LaunchedEffect(pictureInPicture) {
        if (pictureInPicture) { closeAll(false); controlsLocked = false }
        else controlsVisible = true
    }
    fun accept(update: (PlaybackPreferences) -> PlaybackPreferences) {
        controller.updatePreferences(update(controller.state.value.preferences))
        close()
    }
    val active = state.phase !in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED)
    BackHandler(television && active && controlsVisible && !controlsLocked && selector == null && !pictureInPicture) {
        controlsVisible = false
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
    DisposableEffect(context) {
        val activity = generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>().firstOrNull()
        val bars = activity?.window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        val oldBehavior = bars?.systemBarsBehavior
        bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            bars?.show(WindowInsetsCompat.Type.systemBars())
            oldBehavior?.let { bars.systemBarsBehavior = it }
        }
    }
    val time = when (state.preferences.timeDisplay) {
        TimeDisplay.ELAPSED_TOTAL -> "${formatPlaybackTime(position)} / ${formatPlaybackTime(duration)}"
        TimeDisplay.REMAINING -> "Remaining ${formatPlaybackTime(remainingTimeMs(position, duration))}"
        TimeDisplay.FINISH_TIME -> {
            val finish = finishTimeEpochMs(position, duration, state.effectiveSpeed,
                state.phase == PlaybackPhase.PLAYING && state.playWhenReady) { now }
            "Finishes ${finish?.let { DateFormat.getTimeFormat(context).format(Date(it)) } ?: "--:--"}"
        }
    }
    val inputMode = LocalInputModeManager.current.inputMode
    val accessibility = remember(context) { context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager }
    // Inactivity hides the TV overlay too; each remote press restarts its clock.
    LaunchedEffect(controlsVisible, state.phase, selector, lastInteraction, input.focused, input.gesture.previewMs, inputMode) {
        if (controlsVisible && (television || inputMode == InputMode.Touch && !input.focused) &&
            !accessibility.isEnabled && selector == null && input.gesture.previewMs == null && state.phase == PlaybackPhase.PLAYING) {
            delay(5_000)
            controlsVisible = false
        }
    }
    CompositionLocalProvider(LocalTelevision provides television, app.kleer.ui.LocalTelevision provides television) {
        BoxWithConstraints(modifier.fillMaxSize().background(Color.Black)
            .onPreviewKeyEvent { lastInteraction = SystemClock.uptimeMillis(); false }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.any { it.pressed }) lastInteraction = SystemClock.uptimeMillis()
                    }
                }
            }) {
            AndroidView(factory = { PlayerView(it).apply { useController = false }.also { videoView = it } },
                update = { it.keepScreenOn = state.playWhenReady && state.phase in setOf(
                    PlaybackPhase.RESOLVING, PlaybackPhase.BUFFERING, PlaybackPhase.PLAYING); controller.attachVideo(it) },
                onRelease = { it.keepScreenOn = false; controller.detachVideo(it); if (videoView === it) videoView = null },
                modifier = Modifier.fillMaxSize())
            if (pictureInPicture) {
                // The system owns PiP controls; leave the video unobstructed.
            } else if (controlsLocked) {
                Box(Modifier.fillMaxSize().clickable {})
                PlayerAction("Unlock controls", { controlsLocked = false; controlsVisible = true },
                    Modifier.align(Alignment.TopEnd).padding(16.dp))
            } else if (!controlsVisible) {
                LaunchedEffect(Unit) { revealFocus.requestFocus() }
                Box(Modifier.fillMaxSize().focusRequester(revealFocus)
                    .clickable(role = Role.Button, onClickLabel = "Show controls") { controlsVisible = true }
                    .semantics { contentDescription = "Show controls" })
            } else {
                LaunchedEffect(Unit) { sourceFocus.requestFocus() }
                Row(Modifier.align(Alignment.TopCenter).fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = .85f), Color.Transparent)))
                    .padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CinemaText(title.ifBlank { "Now playing" }, Modifier.weight(1f), maxLines = 1)
                    PlayerAction("Hide controls", { controlsVisible = false })
                }
                Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .heightIn(max = maxHeight * .72f)
                    .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = .72f), Color.Black.copy(alpha = .96f))))
                    .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val status = state.failure?.message ?: when {
                        state.phase == PlaybackPhase.IDLE -> "Playback stopped"
                        state.phase == PlaybackPhase.PAUSED -> "Paused"
                        state.phase == PlaybackPhase.ENDED -> "Playback ended"
                        state.sourceStatus == TorrentPlaybackStatus.FINDING_PEERS -> "Finding torrent peers…"
                        state.sourceStatus == TorrentPlaybackStatus.STALLED -> "Waiting for torrent peers…"
                        state.phase == PlaybackPhase.RESOLVING -> "Resolving source…"
                        state.phase == PlaybackPhase.BUFFERING -> "Buffering…"
                        else -> null
                    }
                    status?.let { message -> PlayerText(message, if (state.failure != null ||
                        state.phase == PlaybackPhase.ENDED || state.sourceStatus == TorrentPlaybackStatus.STALLED)
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier) }
                    PlayerText(time)
                    SeekControl(input, state)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (active) {
                            PlayerAction(if (state.playWhenReady) "Pause" else "Play", {
                                if (controller.state.value.playWhenReady) controller.pause() else controller.resume()
                            }, Modifier.focusRequester(sourceFocus), primary = true)
                            PlayerAction("−${state.preferences.seekStepMs / 1000}s", { input.seekStep(false) }, enabled = state.canSeekRelative())
                            PlayerAction("+${state.preferences.seekStepMs / 1000}s", { input.seekStep(true) }, enabled = state.canSeekRelative())
                        }
                        if (!active) PlayerAction("Choose another source", onChooseSource, Modifier.focusRequester(sourceFocus))
                        if (state.phase == PlaybackPhase.ENDED) PlayerAction("Replay from beginning", { controller.replay() }, primary = true)
                        if (state.phase in setOf(PlaybackPhase.RESOLVING, PlaybackPhase.BUFFERING)) PlayerAction("Cancel", onChooseSource)
                        if (nextEpisodeLabel != null) PlayerAction("Next episode", onNextEpisode, primary = state.phase == PlaybackPhase.ENDED)
                        PlayerAction("Playback settings", { open(PlayerSelector.SETTINGS) },
                            Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.SETTINGS)))
                        PlayerAction("Audio & subtitles", { open(PlayerSelector.TRACKS) },
                            Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.TRACKS)))
                    }
                    if (state.phase == PlaybackPhase.ENDED && nextEpisodeLabel != null) PlayerText("Up next · $nextEpisodeLabel")
                    sleepRemaining?.let { PlayerText("Sleep timer · ${(it + 59_999) / 60_000} min remaining") }

                }
            }
        }
        if (!pictureInPicture) selector?.let { kind ->
            Dialog(onDismissRequest = ::close) {
                val currentChoiceFocus = remember(kind) { FocusRequester() }
                LaunchedEffect(kind) {
                    if (kind in setOf(PlayerSelector.TRACKS, PlayerSelector.SPEED, PlayerSelector.PICTURE,
                            PlayerSelector.SEEK, PlayerSelector.TIME)) currentChoiceFocus.requestFocus()
                }
                fun focusCurrent(selected: Boolean): Modifier =
                    if (selected) Modifier.focusRequester(currentChoiceFocus) else Modifier
                Surface(shape = RoundedCornerShape(20.dp),
                    color = if (television) androidx.tv.material3.MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surface) {
                    Column(Modifier.fillMaxWidth().heightIn(max = 480.dp).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            LaunchedEffect(kind, restoreFocus) {
                                if (kind == PlayerSelector.SETTINGS) restoreFocus?.let {
                                    launcherFocus.getValue(it).requestFocus(); restoreFocus = null
                                }
                            }
                            PlayerText(when (kind) {
                                PlayerSelector.SETTINGS -> "Playback settings"
                                PlayerSelector.TRACKS -> "Audio & subtitles"
                                PlayerSelector.SLEEP -> "Sleep timer"
                                PlayerSelector.SPEED -> "Playback speed"
                                PlayerSelector.PICTURE -> "Picture size"
                                PlayerSelector.SEEK -> "Seeking"
                                PlayerSelector.TIME -> "Time display"
                            })
                            when (kind) {
                                PlayerSelector.SETTINGS -> {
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
                                    PlayerAction("Sleep timer · ${sleepRemaining?.let { "${(it + 59_999) / 60_000} min" } ?: "Off"}", { open(PlayerSelector.SLEEP) },
                                        Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.SLEEP)), enabled = active)
                                    if (!television && active) PlayerAction("Lock controls", {
                                        closeAll(false); controlsLocked = true; controlsVisible = false
                                    })
                                    if (onPictureInPicture != null && active) PlayerAction("Picture in picture", {
                                        closeAll(false); onPictureInPicture()
                                    }, enabled = state.phase != PlaybackPhase.RESOLVING)
                                    PlayerAction("Choose another source", { closeAll(false); onChooseSource() })
                                    PlayerAction("Stop playback", { closeAll(false); onChooseSource() })
                                }
                                PlayerSelector.TRACKS -> {
                                    PlayerText("Audio")
                                    PlayerAction("Use system audio language", {
                                        controller.selectAudioAutomatically()
                                    }, focusCurrent(state.audio.none { it.selected }),
                                        selected = state.audio.none { it.selected })
                                    if (state.audio.isEmpty()) PlayerText("No audio tracks available yet.")
                                    state.audio.forEach { track -> PlayerAction(track.label, {
                                        controller.selectAudio(track.id); closeAll()
                                    }, focusCurrent(track.selected), selected = track.selected) }
                                    PlayerText("Subtitles")
                                    PlayerAction("Off", { controller.selectSubtitle(null); closeAll() },
                                        selected = !state.preferences.options.subtitlesEnabled)
                                    PlayerAction("Automatic subtitles", {
                                        controller.selectSubtitleAutomatically()
                                    }, selected = state.preferences.options.subtitlesEnabled && state.subtitles.none { it.selected })
                                    state.subtitles.forEach { track -> PlayerAction(track.label, {
                                        controller.selectSubtitle(track.id); closeAll()
                                    }, selected = track.selected) }
                                    PlayerText("Subtitle size")
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        SubtitleSize.entries.forEach { size -> PlayerAction(size.name.lowercase().replaceFirstChar { it.uppercase() }, {
                                            val current = controller.state.value.preferences
                                            controller.updatePreferences(current.copy(options = current.options.copy(subtitleSize = size)))
                                        }, selected = state.preferences.options.subtitleSize == size) }
                                    }
                                    PlayerText("Subtitle appearance")
                                    SubtitleStyle.entries.forEach { style -> PlayerAction(style.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }, {
                                        val current = controller.state.value.preferences
                                        controller.updatePreferences(current.copy(options = current.options.copy(subtitleStyle = style)))
                                    }, selected = state.preferences.options.subtitleStyle == style) }
                                    PlayerText("Language choices are remembered for future videos when matching tracks are available.")
                                }
                                PlayerSelector.SLEEP -> {
                                    PlayerText("Pause playback after a while. Stopping or changing videos clears this timer.")
                                    for (minutes in listOf(15, 30, 60, 90)) PlayerAction("$minutes minutes", {
                                        controller.sleepTimer.schedule(minutes * 60_000L); close()
                                    })
                                    PlayerAction("Turn timer off", { controller.sleepTimer.schedule(null); close() })
                                }
                                PlayerSelector.SPEED -> {
                                    speedPresets.forEach { speed ->
                                        PlayerAction(speedLabel(speed), {
                                            if (controller.state.value.canChooseSpeed()) accept { it.copy(options = it.options.copy(speed = speed)) }
                                        }, focusCurrent(state.preferences.options.speed == speed), enabled = speedAvailable,
                                            selected = state.preferences.options.speed == speed)
                                    }
                                    val custom = state.preferences.options.speed
                                    if (custom !in speedPresets) PlayerAction("${speedLabel(custom)} (current)", {
                                        if (controller.state.value.canChooseSpeed()) accept { it.copy(options = it.options.copy(speed = custom)) }
                                    }, focusCurrent(true), enabled = speedAvailable, selected = true)
                                }
                                PlayerSelector.PICTURE -> VideoFit.entries.forEach { fit ->
                                    val selected = state.preferences.options.videoFit == fit
                                    PlayerAction(fit.label(), { accept { it.copy(options = it.options.copy(videoFit = fit)) } },
                                        focusCurrent(selected), selected = selected)
                                }
                                PlayerSelector.SEEK -> {
                                    seekSteps.forEach { step ->
                                        val selected = state.preferences.seekStepMs == step
                                        PlayerAction("${step / 1000}s", { accept { it.copy(seekStepMs = step) } },
                                            focusCurrent(selected), selected = selected)
                                    }
                                    // A separate toggle stays in this selector until a step is chosen.
                                    var toggleFocused by remember { mutableStateOf(false) }
                                    Row(Modifier.fillMaxWidth()
                                        .onFocusChanged { toggleFocused = it.isFocused }
                                        .border(3.dp, if (toggleFocused) Color.White else Color.Transparent)
                                        .toggleable(value = state.preferences.progressiveSeeking, role = Role.Switch,
                                            onValueChange = { value ->
                                                val current = controller.state.value.preferences
                                                controller.updatePreferences(current.copy(progressiveSeeking = value))
                                            }).padding(8.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween) {
                                        PlayerText("Progressive seeking")
                                        Switch(checked = state.preferences.progressiveSeeking, onCheckedChange = null)
                                    }
                                }
                                PlayerSelector.TIME -> TimeDisplay.entries.forEach { display ->
                                    val selected = state.preferences.timeDisplay == display
                                    PlayerAction(display.label(), { accept { it.copy(timeDisplay = display) } },
                                        focusCurrent(selected), selected = selected)
                                }
                            }
                        }
                        HorizontalDivider(color = Color.White.copy(alpha = .12f))
                        PlayerAction(if (kind in setOf(PlayerSelector.SETTINGS, PlayerSelector.TRACKS)) "Close" else "Back to settings", ::close, Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

private val LocalTelevision = staticCompositionLocalOf { false }

@Composable
private fun PlayerText(text: String, modifier: Modifier = Modifier) = CinemaText(text, modifier)

@Composable
private fun PlayerAction(label: String, onClick: () -> Unit, modifier: Modifier = Modifier,
    enabled: Boolean = true, primary: Boolean = false, selected: Boolean? = null) {
    CinemaAction(label, if (selected != null) modifier.semantics { role = Role.RadioButton } else modifier,
        enabled = enabled, primary = primary, selected = selected, onClick = onClick)
}
