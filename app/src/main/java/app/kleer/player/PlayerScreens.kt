@file:OptIn(ExperimentalLayoutApi::class)

package app.kleer.player

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.os.SystemClock
import android.text.format.DateFormat
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import app.kleer.playback.*
import app.kleer.ui.*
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
@Composable
fun PlayerScreen(controller: PlaybackController, onChooseSource: () -> Unit, modifier: Modifier = Modifier,
    television: Boolean = false, wallClockMs: () -> Long = System::currentTimeMillis, title: String = "",
    nextEpisodeLabel: String? = null, onNextEpisode: () -> Unit = {},
    pictureInPicture: Boolean = false, onPictureInPicture: (() -> Unit)? = null,
    episodeLabel: String? = null, backdrop: String? = null, logo: String? = null, autoLandscape: Boolean = true) {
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
    val cancelFocus = remember { FocusRequester() }
    // First picture of this source. Until then the preparing layer (backdrop, title, status) owns the screen.
    var frameRendered by remember(state.sourceGeneration) { mutableStateOf(false) }
    val preparing = !frameRendered && (state.phase == PlaybackPhase.RESOLVING || state.phase == PlaybackPhase.BUFFERING)
    LaunchedEffect(state.phase) {
        if (state.phase in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED, PlaybackPhase.RESOLVING, PlaybackPhase.PAUSED)) {
            controlsVisible = true; controlsLocked = false
        }
    }
    // Whether focus currently sits in the bottom controls, so a late focus loss while a panel leaves can be repaired.
    val bottomFocus = remember { booleanArrayOf(false) }
    var settle by remember { mutableStateOf<PlayerSelector?>(null) }
    LaunchedEffect(selector, restoreFocus) {
        if (selector == null && controlsVisible && !pictureInPicture) restoreFocus?.let { target ->
            val requester = launcherFocus.getValue(target)
            // The launcher only becomes focusable once the panel stops claiming focus; retry for a few frames.
            var tries = 0
            while (tries++ < 8 && runCatching { requester.requestFocus() }.isFailure) withFrameNanos { }
            settle = target
            restoreFocus = null
        }
    }
    // After the panel's exit animation, focus must be on the opener, never fall back to the top-left Back arrow.
    LaunchedEffect(settle) {
        val target = settle ?: return@LaunchedEffect
        delay(Motion.Medium + 120L)
        if (controlsVisible && selector == null && !bottomFocus[0] && !pictureInPicture)
            runCatching { launcherFocus.getValue(target).requestFocus() }
        settle = null
    }
    fun open(kind: PlayerSelector) {
        input.setSelectorOpen(true) // Synchronous cancellation before the panel is composed.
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
    BackHandler(television && active && controlsVisible && !controlsLocked && selector == null && !pictureInPicture && !preparing) {
        controlsVisible = false
    }
    BackHandler(selector != null && !pictureInPicture) { close() }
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
    // Phones watch in landscape: request it for as long as the player is on screen, then hand the activity back.
    val hostActivity = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull()
    }
    val rotating = autoLandscape && !television && hostActivity != null
    var landscapeWanted by remember { mutableStateOf(true) }
    DisposableEffect(hostActivity, rotating) {
        val previous = hostActivity?.requestedOrientation
        onDispose { if (rotating && previous != null) hostActivity?.requestedOrientation = previous }
    }
    LaunchedEffect(hostActivity, rotating, landscapeWanted) {
        if (rotating) hostActivity?.requestedOrientation =
            if (landscapeWanted) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }
    // Elapsed sits left of the bar; the right label follows the chosen time display.
    val elapsedLabel = formatPlaybackTime(position)
    val trailingLabel = when (state.preferences.timeDisplay) {
        TimeDisplay.ELAPSED_TOTAL -> formatPlaybackTime(duration)
        TimeDisplay.REMAINING -> "${formatPlaybackTime(remainingTimeMs(position, duration))} left"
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
    val headline = remember(title, episodeLabel) {
        if (episodeLabel != null) title to episodeLabel
        else title.substringBefore(" · ") to title.substringAfter(" · ", "").ifBlank { null }
    }
    val backDispatcher = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    CompositionLocalProvider(LocalTelevision provides television) {
        BoxWithConstraints(modifier.fillMaxSize().background(Color.Black)
            .onPreviewKeyEvent { lastInteraction = SystemClock.uptimeMillis(); false }
            // Compose 1.7 turns an unhandled Back into a focus Exit move inside nested focus groups, which swallows
            // the press. The player owns Back: route it to the back handlers (panel, overlay, then leave).
            .onKeyEvent { event ->
                if (event.key != Key.Back) false
                else { if (event.type == KeyEventType.KeyUp) backDispatcher?.onBackPressed(); true }
            }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.any { it.pressed }) lastInteraction = SystemClock.uptimeMillis()
                    }
                }
            }) {
            val motion = LocalMotion.current
            val gutter = playerGutter()
            val panelOpen = selector != null
            AndroidView(factory = { PlayerView(it).apply {
                    useController = false
                    setShutterBackgroundColor(android.graphics.Color.BLACK)
                    setBackgroundColor(android.graphics.Color.BLACK)
                }.also { videoView = it } },
                update = { it.keepScreenOn = state.playWhenReady && state.phase in setOf(
                    PlaybackPhase.RESOLVING, PlaybackPhase.BUFFERING, PlaybackPhase.PLAYING); controller.attachVideo(it) },
                onRelease = { it.keepScreenOn = false; controller.detachVideo(it); if (videoView === it) videoView = null },
                modifier = Modifier.fillMaxSize())
            // First picture: Media3 reports it through the player once the engine has attached; wait for that.
            LaunchedEffect(videoView, state.sourceGeneration) {
                val view = videoView ?: return@LaunchedEffect
                val listener = object : Player.Listener { override fun onRenderedFirstFrame() { frameRendered = true } }
                var attached: Player? = null
                var polls = 0
                try {
                    // Bounded: an unbounded poll never lets the UI go idle (tests hang) when no picture arrives;
                    // the playing/paused phase effect below is the fallback signal.
                    while (!frameRendered && polls++ < 100) {
                        val current = view.player
                        if (current !== attached) { attached?.removeListener(listener); current?.addListener(listener); attached = current }
                        delay(100)
                    }
                } finally { attached?.removeListener(listener) }
            }
            // Without a Media3 player (or if the callback was missed) the playing/paused phase is the signal.
            LaunchedEffect(state.sourceGeneration, state.phase) {
                if (!frameRendered && (state.phase == PlaybackPhase.PLAYING || state.phase == PlaybackPhase.PAUSED)) {
                    delay(if (videoView?.player != null) 1_500 else 0)
                    frameRendered = true
                }
            }
            // Preparing layer: backdrop, title and status until the picture exists, then a crossfade to video.
            val status = preparingStatus(state.phase, state.sourceStatus)
            val heldStatus = rememberHeld(status)
            AnimatedVisibility(!frameRendered && !controlsLocked, Modifier.fillMaxSize(),
                enter = fadeIn(motion.tween(Motion.Medium)), exit = fadeOut(motion.tween(Motion.XLong, easing = Motion.Linear))) {
                PlayerPreparingLayer(backdrop, logo, headline.first, headline.second,
                    if (isExiting()) heldStatus else status, onChooseSource, cancelFocus,
                    interactive = !panelOpen && !isExiting(), pictureInPicture = pictureInPicture,
                    modifier = Modifier.inert(isExiting()))
            }
            // Mid-playback rebuffering keeps the quiet chip; the first start belongs to the preparing layer.
            val busyText = when {
                state.failure != null || !frameRendered -> null
                state.phase in setOf(PlaybackPhase.IDLE, PlaybackPhase.PAUSED, PlaybackPhase.ENDED, PlaybackPhase.FAILED) -> null
                state.sourceStatus == TorrentPlaybackStatus.FINDING_PEERS -> "Finding torrent peers…"
                state.sourceStatus == TorrentPlaybackStatus.STALLED -> "Waiting for torrent peers…"
                state.phase == PlaybackPhase.RESOLVING -> "Resolving source…"
                state.phase == PlaybackPhase.BUFFERING -> "Buffering…"
                else -> null
            }
            val heldBusy = rememberHeld(busyText)
            if (!pictureInPicture) AnimatedVisibility(busyText != null && !controlsLocked, Modifier.align(Alignment.Center),
                enter = fadeIn(motion.tween(Motion.Medium, easing = Motion.Decelerate)) +
                    scaleIn(motion.tween(Motion.Medium, easing = Motion.Decelerate), initialScale = .94f),
                exit = fadeOut(motion.tween(Motion.Short, easing = Motion.Linear))) {
                heldBusy?.let { PlayerBusyChip(it) }
            }

            if (pictureInPicture) {
                // The system owns PiP controls; leave the video unobstructed.
            } else if (controlsLocked) {
                Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, null) {})
                PlayerPill("Unlock controls", Icons.Default.Lock, { controlsLocked = false; controlsVisible = true },
                    Modifier.align(Alignment.TopEnd).padding(16.dp))
            } else {
                // Always-composed reveal target: it owns focus exactly while the controls are hidden.
                // No indication: a focus or press highlight over the video is what used to turn the black grey.
                Box(Modifier.fillMaxSize().focusRequester(revealFocus)
                    .focusProperties { canFocus = !controlsVisible }
                    .onPreviewKeyEvent { event ->
                        // Hidden overlay: any D-pad key brings it back; Left/Right also step-seek like a streaming remote.
                        if (controlsVisible || event.type != KeyEventType.KeyDown) false else when (event.key) {
                            Key.DirectionLeft, Key.DirectionRight -> {
                                if (event.nativeKeyEvent.repeatCount == 0) input.seekStep(event.key == Key.DirectionRight)
                                controlsVisible = true; true
                            }
                            Key.DirectionUp, Key.DirectionDown, Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                                controlsVisible = true; true
                            }
                            else -> false
                        }
                    }
                    .clickable(remember { MutableInteractionSource() }, null, enabled = !controlsVisible, role = Role.Button,
                        onClickLabel = "Show controls") { controlsVisible = true }
                    .semantics { if (!controlsVisible) contentDescription = "Show controls" })
                LaunchedEffect(controlsVisible) { if (!controlsVisible) runCatching { revealFocus.requestFocus() } }
                // Land on the primary control whenever the overlay appears or the screen changes kind.
                LaunchedEffect(controlsVisible, active, state.phase == PlaybackPhase.ENDED, preparing) {
                    if (controlsVisible && selector == null) runCatching { (if (preparing) cancelFocus else sourceFocus).requestFocus() }
                }

                val enter = fadeIn(motion.tween(Motion.Medium, easing = Motion.Decelerate))
                val exit = fadeOut(motion.tween(Motion.Short, easing = Motion.Linear))
                AnimatedVisibility(controlsVisible, Modifier.align(Alignment.TopCenter),
                    enter = enter + slideInVertically(motion.tween(Motion.Medium, easing = Motion.Decelerate)) { -it / 3 },
                    exit = exit + slideOutVertically(motion.tween(Motion.Short, easing = Motion.Accelerate)) { -it / 4 }) {
                    PlayerTopBar(headline.first, headline.second,
                        sleepRemaining?.let { "Sleep in ${(it + 59_999) / 60_000} min" }, onBack = onChooseSource,
                        onPictureInPicture = onPictureInPicture?.takeIf { active && state.phase != PlaybackPhase.RESOLVING }
                            ?.let { pip -> { closeAll(false); pip() } },
                        onHide = { controlsVisible = false },
                        modifier = Modifier.focusProperties { canFocus = !panelOpen }.inert(isExiting()),
                        showTitle = frameRendered,
                        rotateLabel = if (landscapeWanted) "Rotate to portrait" else "Rotate to landscape",
                        onRotate = if (rotating) { { landscapeWanted = !landscapeWanted } } else null)
                }

                // Failure, stopped and ended states: a bounded card centered between the top bar and the bottom edge.
                val failureMessage = state.failure?.message
                val compactHeight = maxHeight < 480.dp
                AnimatedVisibility(controlsVisible && (!active || failureMessage != null),
                    Modifier.fillMaxSize().padding(top = 72.dp, bottom = 16.dp, start = gutter, end = gutter),
                    enter = enter + scaleIn(motion.tween(Motion.Medium, easing = Motion.Decelerate), initialScale = .96f), exit = exit) {
                    val live = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    PlayerCenterCard(Modifier.focusProperties { canFocus = !panelOpen }.inert(isExiting()), compact = compactHeight) {
                        when {
                            failureMessage != null -> {
                                Icon(Icons.Default.Warning, null, Modifier.size(32.dp), tint = CinemaColors.Warning)
                                CinemaText(failureMessage, live, style = CinemaStyle.TitleM, textAlign = TextAlign.Center)
                                PlayerPill("Choose another source", KleerIcons.VideoLibrary, onChooseSource,
                                    Modifier.focusRequester(sourceFocus), primary = true)
                            }
                            state.phase == PlaybackPhase.ENDED -> {
                                CinemaText("Playback ended", live, style = if (compactHeight) CinemaStyle.TitleM else CinemaStyle.TitleL,
                                    textAlign = TextAlign.Center)
                                if (nextEpisodeLabel != null) UpNextCard(nextEpisodeLabel, compact = compactHeight)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    val size = if (compactHeight) ButtonSize.Compact else ButtonSize.Regular
                                    if (nextEpisodeLabel != null) {
                                        PlayerPill("Next episode", KleerIcons.SkipNext, onNextEpisode,
                                            Modifier.focusRequester(sourceFocus), primary = true, size = size)
                                        PlayerPill("Replay from beginning", KleerIcons.Replay, { controller.replay() }, size = size)
                                    } else PlayerPill("Replay from beginning", KleerIcons.Replay, { controller.replay() },
                                        Modifier.focusRequester(sourceFocus), primary = true, size = size)
                                    PlayerPill("Choose another source", KleerIcons.VideoLibrary, onChooseSource, quiet = true, size = size)
                                }
                            }
                            else -> {
                                CinemaText("Playback stopped", live, style = CinemaStyle.TitleM, textAlign = TextAlign.Center)
                                PlayerPill("Choose another source", KleerIcons.VideoLibrary, onChooseSource,
                                    Modifier.focusRequester(sourceFocus), primary = true)
                            }
                        }
                    }
                    }
                }

                // The scrubber and buttons give way to the ended/failed card instead of competing with it.
                AnimatedVisibility(controlsVisible && active, Modifier.align(Alignment.BottomCenter),
                    enter = enter + slideInVertically(motion.tween(Motion.Medium, easing = Motion.Decelerate)) { it / 5 },
                    exit = exit + slideOutVertically(motion.tween(Motion.Short, easing = Motion.Accelerate)) { it / 8 }) {
                    val narrow = maxWidth < 760.dp
                    Column(Modifier.fillMaxWidth().focusProperties { canFocus = !panelOpen }.inert(isExiting())
                        .onFocusChanged { bottomFocus[0] = it.hasFocus }
                        .background(CinemaScrims.playerBottom).heightIn(max = maxHeight * .85f)
                        .verticalScroll(rememberScrollState())
                        .padding(start = gutter, end = gutter, top = 56.dp, bottom = if (television) 27.dp else 16.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        SeekControl(input, state, Modifier.graphicsLayer { alpha = if (preparing) .4f else 1f })
                        SeekTimes(elapsedLabel, trailingLabel, input.gesture.previewMs != null,
                            Modifier.graphicsLayer { alpha = if (preparing) .4f else 1f })
                        Spacer(Modifier.height(10.dp))
                        FlowRow(Modifier.fillMaxWidth(),
                            horizontalArrangement = if (narrow) Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally) else Arrangement.SpaceBetween,
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (active) PlayerTransport(state.playWhenReady, state.preferences.seekStepMs / 1000, state.canSeekRelative(),
                                onToggle = { if (controller.state.value.playWhenReady) controller.pause() else controller.resume() },
                                onRewind = { input.seekStep(false) }, onForward = { input.seekStep(true) },
                                playModifier = Modifier.focusRequester(sourceFocus), modifier = Modifier.align(Alignment.CenterVertically),
                                loading = preparing)
                            FlowRow(Modifier.align(Alignment.CenterVertically),
                                horizontalArrangement = Arrangement.spacedBy(10.dp, if (narrow) Alignment.CenterHorizontally else Alignment.End),
                                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                // The preparing layer owns the only Cancel until the first picture arrives.
                                if (frameRendered && state.phase == PlaybackPhase.BUFFERING)
                                    PlayerPill("Cancel", Icons.Default.Close, onChooseSource, quiet = true)
                                PlayerPill("Audio & subtitles", KleerIcons.Subtitles, { open(PlayerSelector.TRACKS) },
                                    Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.TRACKS)))
                                PlayerPill("Playback settings", KleerIcons.Tune, { open(PlayerSelector.SETTINGS) },
                                    Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.SETTINGS)))
                                if (nextEpisodeLabel != null && state.phase != PlaybackPhase.ENDED)
                                    PlayerPill("Next episode", KleerIcons.SkipNext, onNextEpisode)
                            }
                        }
                    }
                }
            }

            if (!pictureInPicture) {
                val held = rememberHeld(selector)
                val side = television || maxWidth > maxHeight
                // Dim and dismiss layer. Pointer-only, so it never joins focus traversal.
                AnimatedVisibility(selector != null, enter = fadeIn(motion.tween(Motion.Medium)), exit = fadeOut(motion.tween(Motion.Short))) {
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .55f))
                        .pointerInput(Unit) { detectTapGestures { close() } })
                }
                val wide = side && held == PlayerSelector.TRACKS && maxWidth >= 900.dp
                val panelWidth = if (wide) minOf(maxWidth - 96.dp, 780.dp) else minOf(420.dp, maxWidth - 48.dp)
                AnimatedVisibility(selector != null,
                    Modifier.align(if (side) Alignment.CenterEnd else Alignment.BottomCenter),
                    enter = fadeIn(motion.tween(Motion.Medium, easing = Motion.Decelerate)) + (if (side)
                        slideInHorizontally(motion.tween(Motion.Medium, easing = Motion.Decelerate)) { it / 2 }
                    else slideInVertically(motion.tween(Motion.Medium, easing = Motion.Decelerate)) { it / 2 }),
                    exit = fadeOut(motion.tween(Motion.Short, easing = Motion.Linear)) + (if (side)
                        slideOutHorizontally(motion.tween(Motion.Short, easing = Motion.Accelerate)) { it / 2 }
                    else slideOutVertically(motion.tween(Motion.Short, easing = Motion.Accelerate)) { it / 2 })) {
                    val exiting = isExiting()
                    PlayerPanelSurface(side, Modifier.inert(exiting).then(if (side) Modifier.fillMaxHeight().width(panelWidth)
                        else Modifier.widthIn(max = 640.dp).fillMaxWidth().heightIn(max = maxHeight * .9f))) {
                        AnimatedContent(held, Modifier.then(if (side) Modifier.fillMaxSize() else Modifier.fillMaxWidth()),
                            transitionSpec = {
                                val forward = targetState != PlayerSelector.SETTINGS
                                (fadeIn(motion.tween(Motion.Medium, Motion.Micro, Motion.Decelerate)) +
                                    slideInHorizontally(motion.tween(Motion.Medium, easing = Motion.Decelerate)) { if (forward) it / 4 else -it / 4 }) togetherWith
                                    (fadeOut(motion.tween(Motion.Short, easing = Motion.Linear)) +
                                        slideOutHorizontally(motion.tween(Motion.Short, easing = Motion.Accelerate)) { if (forward) -it / 4 else it / 4 }) using
                                    SizeTransform(clip = true)
                            }, label = "player panel page") { kind ->
                            if (kind != null) Box(Modifier.inert(isExiting())) {
                                PlayerPanelBody(kind, controller, state, side, wide, speedAvailable, active, sleepRemaining,
                                    launcherFocus, restoreFocus, { restoreFocus = null }, television, onPictureInPicture,
                                    onChooseSource, onOpen = ::open, onClose = ::close, onCloseAll = ::closeAll, onAccept = ::accept,
                                    onLock = { closeAll(false); controlsLocked = true; controlsVisible = false })
                            }
                        }
                    }
                }
            }
        }
    }
}

/** One page of the playback menu. Pure function of player state, so pages can slide past each other. */
@Composable
private fun PlayerPanelBody(kind: PlayerSelector, controller: PlaybackController, state: PlaybackState, side: Boolean,
    wide: Boolean, speedAvailable: Boolean, active: Boolean, sleepRemaining: Long?,
    launcherFocus: Map<PlayerSelector, FocusRequester>, restoreFocus: PlayerSelector?, clearRestore: () -> Unit,
    television: Boolean, onPictureInPicture: (() -> Unit)?, onChooseSource: () -> Unit,
    onOpen: (PlayerSelector) -> Unit, onClose: () -> Unit, onCloseAll: (Boolean) -> Unit,
    onAccept: ((PlaybackPreferences) -> PlaybackPreferences) -> Unit, onLock: () -> Unit) {
    val currentChoiceFocus = remember(kind) { FocusRequester() }
    val pendingRestore by rememberUpdatedState(restoreFocus)
    // Keyed on the page only: clearing the restore request must not re-run this and move focus to the default row.
    LaunchedEffect(kind) {
        when {
            kind == PlayerSelector.SETTINGS -> {
                val target = pendingRestore ?: if (speedAvailable) PlayerSelector.SPEED else PlayerSelector.PICTURE
                runCatching { launcherFocus.getValue(target).requestFocus() }
                clearRestore()
            }
            kind != PlayerSelector.SLEEP -> runCatching { currentChoiceFocus.requestFocus() }
        }
    }
    fun focusCurrent(selected: Boolean): Modifier = if (selected) Modifier.focusRequester(currentChoiceFocus) else Modifier
    val options = state.preferences.options
    val title = when (kind) {
        PlayerSelector.SETTINGS -> "Playback settings"
        PlayerSelector.TRACKS -> "Audio & subtitles"
        PlayerSelector.SLEEP -> "Sleep timer"
        PlayerSelector.SPEED -> "Playback speed"
        PlayerSelector.PICTURE -> "Picture size"
        PlayerSelector.SEEK -> "Seeking"
        PlayerSelector.TIME -> "Time display"
    }
    PlayerPanelPage(title, if (kind == PlayerSelector.SETTINGS || kind == PlayerSelector.TRACKS) "Close" else "Back to settings",
        onClose, fill = side, modifier = if (side) Modifier.fillMaxSize() else Modifier.fillMaxWidth()) {
        when (kind) {
            PlayerSelector.SETTINGS -> {
                PanelRow("Speed · ${speedLabel(options.speed)}", { onOpen(PlayerSelector.SPEED) },
                    Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.SPEED)).semantics {
                        if (!speedAvailable) stateDescription = "Unavailable for this source"
                    }, icon = KleerIcons.Speed, enabled = speedAvailable)
                PanelRow("Picture · ${options.videoFit.label()}", { onOpen(PlayerSelector.PICTURE) },
                    Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.PICTURE)), icon = KleerIcons.AspectRatio)
                PanelRow("Seek · ${state.preferences.seekStepMs / 1000}s", { onOpen(PlayerSelector.SEEK) },
                    Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.SEEK)), icon = KleerIcons.FastForward)
                PanelRow("Time · ${state.preferences.timeDisplay.label()}", { onOpen(PlayerSelector.TIME) },
                    Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.TIME)), icon = KleerIcons.Timer)
                PanelRow("Sleep timer · ${sleepRemaining?.let { "${(it + 59_999) / 60_000} min" } ?: "Off"}", { onOpen(PlayerSelector.SLEEP) },
                    Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.SLEEP)), icon = KleerIcons.Bedtime, enabled = active)
                if (!television && active) PanelRow("Lock controls", onLock, icon = Icons.Default.Lock)
                if (onPictureInPicture != null && active) PanelRow("Picture in picture", { onCloseAll(false); onPictureInPicture() },
                    icon = KleerIcons.PictureInPicture, enabled = state.phase != PlaybackPhase.RESOLVING)
                PanelRow("Choose another source", { onCloseAll(false); onChooseSource() }, icon = KleerIcons.VideoLibrary)
                PanelRow("Stop playback", { onCloseAll(false); onChooseSource() }, icon = Icons.Default.Close)
            }
            PlayerSelector.TRACKS -> TracksPage(controller, state, wide, ::focusCurrent, onCloseAll)
            PlayerSelector.SLEEP -> {
                CinemaText("Pause playback after a while. Stopping or changing videos clears this timer.",
                    Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = CinemaStyle.BodyM, color = CinemaColors.TextSecondary)
                for (minutes in listOf(15, 30, 60, 90)) PanelRow("$minutes minutes", {
                    controller.sleepTimer.schedule(minutes * 60_000L); onClose()
                }, icon = KleerIcons.Timer)
                PanelRow("Turn timer off", { controller.sleepTimer.schedule(null); onClose() })
            }
            PlayerSelector.SPEED -> {
                speedPresets.forEach { speed ->
                    PanelRow(speedLabel(speed), {
                        if (controller.state.value.canChooseSpeed()) onAccept { it.copy(options = it.options.copy(speed = speed)) }
                    }, focusCurrent(options.speed == speed), selected = options.speed == speed, enabled = speedAvailable)
                }
                val custom = options.speed
                if (custom !in speedPresets) PanelRow("${speedLabel(custom)} (current)", {
                    if (controller.state.value.canChooseSpeed()) onAccept { it.copy(options = it.options.copy(speed = custom)) }
                }, focusCurrent(true), selected = true, enabled = speedAvailable)
            }
            PlayerSelector.PICTURE -> VideoFit.entries.forEach { fit ->
                val selected = options.videoFit == fit
                PanelRow(fit.label(), { onAccept { it.copy(options = it.options.copy(videoFit = fit)) } },
                    focusCurrent(selected), selected = selected)
            }
            PlayerSelector.SEEK -> {
                seekSteps.forEach { step ->
                    val selected = state.preferences.seekStepMs == step
                    PanelRow("${step / 1000}s", { onAccept { it.copy(seekStepMs = step) } }, focusCurrent(selected), selected = selected)
                }
                // A separate toggle stays on this page until a step is chosen.
                val progressive = state.preferences.progressiveSeeking
                PanelRow("Progressive seeking", {
                    val current = controller.state.value.preferences
                    controller.updatePreferences(current.copy(progressiveSeeking = !current.progressiveSeeking))
                }, Modifier.semantics { toggleableState = if (progressive) ToggleableState.On else ToggleableState.Off },
                    role = Role.Switch, supporting = "Hold left or right to speed up",
                    trailing = {
                        Switch(checked = progressive, onCheckedChange = null, colors = SwitchDefaults.colors(
                            checkedThumbColor = CinemaColors.OnAccent, checkedTrackColor = CinemaColors.Accent,
                            checkedBorderColor = CinemaColors.Accent, uncheckedThumbColor = CinemaColors.TextSecondary,
                            uncheckedTrackColor = CinemaColors.Surface2, uncheckedBorderColor = CinemaColors.OutlineStrong))
                    })
            }
            PlayerSelector.TIME -> TimeDisplay.entries.forEach { display ->
                val selected = state.preferences.timeDisplay == display
                PanelRow(display.label(), { onAccept { it.copy(timeDisplay = display) } }, focusCurrent(selected), selected = selected)
            }
        }
    }
}

/** Audio and subtitle choices with real language names; two columns when the panel is wide enough. */
@Composable
private fun ColumnScope.TracksPage(controller: PlaybackController, state: PlaybackState, wide: Boolean,
    focusCurrent: (Boolean) -> Modifier, onCloseAll: (Boolean) -> Unit) {
    val options = state.preferences.options
    val audioRows = remember(state.audio) { LanguageNames.rows(state.audio) }
    val subtitleRows = remember(state.subtitles) { LanguageNames.rows(state.subtitles) }
    val audio: @Composable ColumnScope.() -> Unit = {
        PanelSection("Audio")
        PanelRow("Use system audio language", { controller.selectAudioAutomatically() },
            focusCurrent(state.audio.none { it.selected }), selected = state.audio.none { it.selected })
        if (state.audio.isEmpty()) CinemaText("Audio tracks appear once the video is playing.",
            Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = CinemaStyle.BodyM, color = CinemaColors.TextTertiary)
        audioRows.forEach { row ->
            PanelRow(row.title, { controller.selectAudio(row.track.id); onCloseAll(true) },
                focusCurrent(row.track.selected), selected = row.track.selected)
        }
    }
    val subtitles: @Composable ColumnScope.() -> Unit = {
        PanelSection("Subtitles")
        PanelRow("Off", { controller.selectSubtitle(null); onCloseAll(true) }, selected = !options.subtitlesEnabled)
        PanelRow("Automatic subtitles", { controller.selectSubtitleAutomatically() },
            selected = options.subtitlesEnabled && state.subtitles.none { it.selected })
        subtitleRows.forEach { row ->
            PanelRow(row.title, { controller.selectSubtitle(row.track.id); onCloseAll(true) }, selected = row.track.selected)
        }
    }
    if (wide) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp), content = audio)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp), content = subtitles)
    } else {
        audio()
        subtitles()
    }
    PanelSection("Subtitle size")
    FlowRow(Modifier.padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SubtitleSize.entries.forEach { size ->
            CinemaChip(size.name.lowercase().replaceFirstChar { it.uppercase() }, options.subtitleSize == size, {
                val current = controller.state.value.preferences
                controller.updatePreferences(current.copy(options = current.options.copy(subtitleSize = size)))
            }, role = Role.RadioButton)
        }
    }
    PanelSection("Subtitle appearance")
    FlowRow(Modifier.padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SubtitleStyle.entries.forEach { style ->
            CinemaChip(style.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }, options.subtitleStyle == style, {
                val current = controller.state.value.preferences
                controller.updatePreferences(current.copy(options = current.options.copy(subtitleStyle = style)))
            }, role = Role.RadioButton)
        }
    }
    CinemaText("Language choices are remembered for future videos when matching tracks are available.",
        Modifier.padding(horizontal = 8.dp, vertical = 12.dp), style = CinemaStyle.BodyS, color = CinemaColors.TextTertiary)
}
