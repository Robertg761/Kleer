package app.kleer.player

import android.text.format.DateFormat
import android.app.Activity
import android.content.ContextWrapper
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.content.Context
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.onClick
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.media3.ui.PlayerView
import app.kleer.playback.*
import java.util.Date
import kotlinx.coroutines.delay

private enum class PlayerSelector { SETTINGS, TRACKS, SUBTITLE_LANGUAGE, SLEEP, SPEED, PICTURE, SEEK, TIME, SYNC }
private val speedPresets = listOf(.5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
private val seekSteps = listOf(5_000L, 10_000L, 20_000L, 30_000L, 60_000L)
private fun PlaybackState.canChooseSpeed(): Boolean =
    phase !in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED) &&
        ((!capabilitiesKnown && phase == PlaybackPhase.RESOLVING) || canSetSpeed)
private fun speedLabel(speed: Float): String = "${speed.toString().removeSuffix(".0")}×"
private val mint = Color(0xFF77E2BB)
/** Live playback this far behind the edge offers "Go live". */
private const val BEHIND_LIVE_MS = 30_000L
private const val NEXT_EPISODE_COUNTDOWN_S = 10
private const val MAX_UNATTENDED_AUTOPLAYS = 3
private val playerMediaKeys = setOf(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
    KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND,
    KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD,
    KeyEvent.KEYCODE_MEDIA_STEP_FORWARD, KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD)
/** True while a player screen is composed; auto-enter picture-in-picture is only armed then. */
object PlayerPresence { val shown = kotlinx.coroutines.flow.MutableStateFlow(false) }
internal fun subtitleDelayLabel(delayMs: Long): String = when {
    delayMs == 0L -> "In sync"
    else -> String.format(java.util.Locale.ROOT, "%+.2f s %s", delayMs / 1000.0, if (delayMs > 0) "later" else "earlier")
}
internal fun formatRate(bytesPerSecond: Long): String = when {
    bytesPerSecond >= 1_000_000 -> String.format(java.util.Locale.ROOT, "%.1f MB/s", bytesPerSecond / 1_000_000.0)
    else -> "${(bytesPerSecond / 1_000).coerceAtLeast(0)} KB/s"
}
/** What the loading indicator says; null when nothing is loading. */
internal fun PlaybackState.swarmSummary(): String? = torrentPeers?.let { peers ->
    listOfNotNull("$peers ${if (peers == 1) "peer" else "peers"}", torrentRateBps?.takeIf { it > 0 }?.let(::formatRate)).joinToString(" · ")
}
internal fun PlaybackState.busyStatus(swarmEmpty: Boolean = false, includeSwarm: Boolean = true): String? {
    if (failure != null || phase !in setOf(PlaybackPhase.RESOLVING, PlaybackPhase.BUFFERING)) return null
    val swarm = if (includeSwarm) swarmSummary() else null
    fun withSwarm(text: String) = swarm?.let { "$text · $it" } ?: text
    return when {
        reconnecting -> "Connection interrupted — reconnecting…"
        swarmEmpty -> "Nobody is sharing this torrent right now. You can keep waiting or choose another source."
        sourceStatus == TorrentPlaybackStatus.FINDING_PEERS -> withSwarm("Finding torrent peers…")
        sourceStatus == TorrentPlaybackStatus.STALLED -> withSwarm("Waiting for torrent peers…")
        phase == PlaybackPhase.RESOLVING -> "Starting playback…"
        else -> withSwarm("Buffering…")
    }
}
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
    pictureInPicture: Boolean = false, onPictureInPicture: (() -> Unit)? = null,
    onRefreshSources: (() -> Unit)? = null, onStopPlayback: (() -> Unit)? = null) {
    val state by controller.state.collectAsState()
    val input = rememberSeekInputOwner(controller)
    DisposableEffect(Unit) {
        PlayerPresence.shown.value = true
        onDispose { PlayerPresence.shown.value = false }
    }
    val sourceFocus = remember { FocusRequester() }
    val launcherFocus = remember { PlayerSelector.entries.associateWith { FocusRequester() } }
    var selector by remember { mutableStateOf<PlayerSelector?>(null) }
    var restoreFocus by remember { mutableStateOf<PlayerSelector?>(null) }
    // The language whose subtitle files are listed, and the language row to refocus when that list closes.
    var subtitleLanguageMenu by remember { mutableStateOf<String?>(null) }
    var restoreSubtitleLanguage by remember { mutableStateOf<String?>(null) }
    val subtitleLanguageFocus = remember { FocusRequester() }
    var controlsVisible by remember { mutableStateOf(true) }
    var controlsLocked by remember { mutableStateOf(false) }
    val sleepRemaining by controller.sleepTimer.remainingMs.collectAsState()
    var lastInteraction by remember { mutableLongStateOf(SystemClock.uptimeMillis()) }
    var videoView by remember { mutableStateOf<PlayerView?>(null) }
    val revealFocus = remember { FocusRequester() }
    val seekFocus = remember { FocusRequester() }
    var focusSeekOnReveal by remember { mutableStateOf(false) }
    var controlsHeightPx by remember { mutableIntStateOf(0) }
    // Set from the overlay's own constraints; the settings dialog (composed outside them) reads it.
    var compactControls by remember { mutableStateOf(false) }
    var resumeDismissedFor by remember { mutableLongStateOf(-1L) }
    var nextCancelledFor by remember { mutableLongStateOf(-1L) }
    var nextCountdown by remember { mutableStateOf<Int?>(null) }
    var seekFeedback by remember { mutableStateOf<Pair<Boolean, Long>?>(null) }
    var swarmEmpty by remember { mutableStateOf(false) }
    val waitingForPeers = state.sourceStatus in setOf(TorrentPlaybackStatus.FINDING_PEERS, TorrentPlaybackStatus.STALLED) &&
        (state.torrentPeers ?: 0) == 0 && state.phase in setOf(PlaybackPhase.RESOLVING, PlaybackPhase.BUFFERING)
    LaunchedEffect(state.sourceGeneration, waitingForPeers) {
        swarmEmpty = false
        if (waitingForPeers) { delay(45_000); swarmEmpty = true }
    }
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
        if (selector == PlayerSelector.SYNC) controlsVisible = true
        restoreFocus = if (restore) when (selector) {
            PlayerSelector.TRACKS, PlayerSelector.SUBTITLE_LANGUAGE, PlayerSelector.SYNC -> PlayerSelector.TRACKS
            else -> PlayerSelector.SETTINGS
        } else null
        restoreSubtitleLanguage = null
        selector = null
        input.setSelectorOpen(false)
    }
    fun close() {
        when (val closing = selector) {
            PlayerSelector.SPEED, PlayerSelector.PICTURE, PlayerSelector.SEEK, PlayerSelector.TIME, PlayerSelector.SLEEP -> {
                selector = PlayerSelector.SETTINGS
                restoreFocus = closing
            }
            // A language's subtitle list returns to its row in Audio & subtitles.
            PlayerSelector.SUBTITLE_LANGUAGE -> { restoreSubtitleLanguage = subtitleLanguageMenu; selector = PlayerSelector.TRACKS }
            else -> closeAll()
        }
    }
    fun openSubtitleLanguage(name: String) { subtitleLanguageMenu = name; open(PlayerSelector.SUBTITLE_LANGUAGE) }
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
    // Locked controls ignore Back/edge swipes too; otherwise a stray gesture would stop playback.
    var lockHint by remember { mutableStateOf(false) }
    BackHandler(controlsLocked && !pictureInPicture) { lockHint = true }
    LaunchedEffect(lockHint) { if (lockHint) { delay(2_000); lockHint = false } }
    BackHandler(selector == PlayerSelector.SYNC && !pictureInPicture) { closeAll() }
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
    // Phones: a landscape video plays in landscape even with rotation locked. The shell restores the
    // orientation after playback (and keeps it across autoplay to the next episode).
    val hostActivity = remember(context) { generateSequence(context) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull() }
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    LaunchedEffect(state.videoAspect, pictureInPicture, television, configuration.smallestScreenWidthDp) {
        val activity = hostActivity ?: return@LaunchedEffect
        val aspect = state.videoAspect ?: return@LaunchedEffect
        if (television || pictureInPicture || activity.isInMultiWindowMode || configuration.smallestScreenWidthDp >= 600) return@LaunchedEffect
        activity.requestedOrientation = if (aspect >= 1f) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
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
    // Only a screen reader keeps controls up; other accessibility services (remote remappers,
    // launchers, autofill) must not. Follow TalkBack being switched on or off mid-playback.
    var touchExploration by remember { mutableStateOf(accessibility.isTouchExplorationEnabled) }
    DisposableEffect(accessibility) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { touchExploration = it }
        accessibility.addTouchExplorationStateChangeListener(listener)
        onDispose { accessibility.removeTouchExplorationStateChangeListener(listener) }
    }
    // Respect the system "Time to take action" setting.
    val hideDelayMs = remember(accessibility) {
        if (android.os.Build.VERSION.SDK_INT >= 29) accessibility.getRecommendedTimeoutMillis(5_000,
            AccessibilityManager.FLAG_CONTENT_CONTROLS or AccessibilityManager.FLAG_CONTENT_TEXT).toLong() else 5_000L
    }
    // Inactivity hides the TV overlay too; each remote press restarts its clock.
    LaunchedEffect(controlsVisible, state.phase, selector, lastInteraction, input.focused, input.gesture.previewMs, inputMode, touchExploration) {
        if (controlsVisible && (television || inputMode == InputMode.Touch && !input.focused) &&
            !touchExploration && selector == null && input.gesture.previewMs == null && state.phase == PlaybackPhase.PLAYING) {
            delay(hideDelayMs)
            controlsVisible = false
        }
    }
    // Keep subtitles above the visible controls (and back at the bottom once they hide).
    val syncOpen = selector == PlayerSelector.SYNC
    LaunchedEffect(controlsVisible, controlsLocked, pictureInPicture, controlsHeightPx, syncOpen) {
        controller.setSubtitleInset(if (controlsVisible && !controlsLocked && !pictureInPicture && !syncOpen) controlsHeightPx else 0)
    }
    DisposableEffect(controller) { onDispose { controller.setSubtitleInset(0) } }
    // A new warning (unsupported audio/video, unavailable subtitles) must be seen, not hidden behind idle controls.
    LaunchedEffect(state.warnings) {
        if (state.warnings.isNotEmpty() && !pictureInPicture) { controlsVisible = true; lastInteraction = SystemClock.uptimeMillis() }
    }
    // The "Resumed from …" offer stays for a while once playback has actually started.
    LaunchedEffect(state.sourceGeneration, state.phase == PlaybackPhase.PLAYING) {
        if (state.startedFromMs > 0 && state.phase == PlaybackPhase.PLAYING) {
            delay(12_000)
            resumeDismissedFor = state.sourceGeneration
        }
    }
    // No autoplay while a sleep timer runs, and none after several episodes with nobody touching anything.
    val stillWatching = controller.unattendedAutoplays >= MAX_UNATTENDED_AUTOPLAYS
    // Leaving the app (other than into PiP) pauses the countdown rather than starting an episode unseen.
    val lifecycleState by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val visible = lifecycleState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
    val autoNext = visible && !state.sleepExpired && nextEpisodeLabel != null && state.phase == PlaybackPhase.ENDED &&
        nextCancelledFor != state.sourceGeneration && !touchExploration && sleepRemaining == null && !stillWatching
    val latestNext by rememberUpdatedState(onNextEpisode)
    LaunchedEffect(autoNext, state.sourceGeneration) {
        nextCountdown = null
        if (!autoNext) return@LaunchedEffect
        for (remaining in NEXT_EPISODE_COUNTDOWN_S downTo 1) { nextCountdown = remaining; delay(1_000) }
        nextCountdown = null
        controller.unattendedAutoplays++
        latestNext()
    }
    // During the credits, offer the next episode without waiting for the very last frame.
    var creditsDismissedFor by remember { mutableLongStateOf(-1L) }
    val creditsNext = nextEpisodeLabel != null && !state.live && duration != null && creditsDismissedFor != state.sourceGeneration &&
        state.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING) &&
        duration - position <= maxOf(30_000L, duration / 40) && duration > 5 * 60_000L
    val creditsFocus = remember { FocusRequester() }
    BackHandler(creditsNext && !controlsVisible && !pictureInPicture && selector == null) { creditsDismissedFor = state.sourceGeneration }
    // Before the first frame "Cancel" leaves; afterwards a rebuffer must not offer to exit playback.
    var firstFrameFor by remember { mutableLongStateOf(-1L) }
    LaunchedEffect(state.sourceGeneration, state.phase) {
        if (state.phase == PlaybackPhase.PLAYING || state.phase == PlaybackPhase.PAUSED && state.positionMs > 0) firstFrameFor = state.sourceGeneration
    }
    val beforeFirstFrame = firstFrameFor != state.sourceGeneration
    // Remote focus follows the situation: Next episode or Replay at the end, Try again after a failure.
    LaunchedEffect(state.phase, state.failure, controlsVisible, selector) {
        if (controlsVisible && selector == null && !pictureInPicture && (television || inputMode == InputMode.Keyboard) &&
            state.phase in setOf(PlaybackPhase.ENDED, PlaybackPhase.FAILED)) {
            try { sourceFocus.requestFocus() } catch (_: IllegalStateException) {}
        }
    }
    LaunchedEffect(seekFeedback) { if (seekFeedback != null) { delay(650); seekFeedback = null } }
    fun doubleTapSeek(x: Float, width: Int) {
        if (!controller.state.value.canSeekRelative() || width <= 0) return
        val forward = x > width / 2f
        input.seekStep(forward)
        seekFeedback = forward to SystemClock.uptimeMillis()
    }
    /**
     * Remote/headset media keys. The media session handles them in the background; on the player
     * screen they are handled here so they also work while no session exists (a torrent still
     * starting, a failure, the end of a video) instead of starting another app's music.
     */
    fun mediaKey(code: Int): Boolean {
        val current = controller.state.value
        when (code) {
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> when {
                current.phase == PlaybackPhase.FAILED && current.failure?.retryable == true -> controller.retry()
                current.phase == PlaybackPhase.ENDED -> controller.replay()
                code == KeyEvent.KEYCODE_MEDIA_PLAY -> controller.resume()
                code == KeyEvent.KEYCODE_MEDIA_PAUSE -> controller.pause()
                current.playWhenReady -> controller.pause()
                else -> controller.resume()
            }
            KeyEvent.KEYCODE_MEDIA_STOP -> controller.pause()
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD, KeyEvent.KEYCODE_MEDIA_STEP_FORWARD ->
                if (input.focused) return false else input.seekStep(true)
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD, KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD ->
                if (input.focused) return false else input.seekStep(false)
            else -> return false
        }
        return true
    }
    /** D-pad while the controls are hidden (also used by the credits chip, which may hold focus then). */
    fun hiddenControlsKey(event: androidx.compose.ui.input.key.KeyEvent): Boolean = when (event.key) {
        Key.DirectionRight, Key.DirectionLeft -> {
            // Start the seek bar's progressive gesture now; it continues once the bar has focus.
            if (controller.state.value.canSeekRelative()) {
                input.adoptKeyPress(event.nativeKeyEvent)
                if (event.type == KeyEventType.KeyDown) { focusSeekOnReveal = true; controlsVisible = true }
            }
            true
        }
        Key.DirectionUp, Key.DirectionDown, Key.Menu, Key.Info -> {
            if (event.type == KeyEventType.KeyDown) controlsVisible = true
            true
        }
        else -> false
    }
    fun toggleCaptions() {
        if (controller.state.value.preferences.options.subtitlesEnabled) controller.selectSubtitle(null)
        else controller.selectSubtitleAutomatically()
    }
    CompositionLocalProvider(LocalTelevision provides television, app.kleer.ui.LocalTelevision provides television) {
        BoxWithConstraints(modifier.fillMaxSize().background(Color.Black)
            .onPreviewKeyEvent { event ->
                lastInteraction = SystemClock.uptimeMillis()
                controller.unattendedAutoplays = 0
                val code = event.nativeKeyEvent.keyCode
                when {
                    pictureInPicture || selector != null -> false
                    // The remote's CC key toggles subtitles without opening a menu.
                    code == KeyEvent.KEYCODE_CAPTIONS && active -> {
                        if (event.type == KeyEventType.KeyDown) { toggleCaptions(); controlsVisible = true }
                        true
                    }
                    // (KeyEvent.isMediaSessionKey is API 31+; minSdk is 28.)
                    code in playerMediaKeys -> {
                        // Act once per press; consume the release too so the system does not act again.
                        // One action per press: held ⏩/⏪ must not flood seeks (the seek bar handles holds itself).
                        if (event.type != KeyEventType.KeyDown) !(input.focused && code in setOf(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND))
                        else if (event.nativeKeyEvent.repeatCount > 0) !(input.focused && code in setOf(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND))
                        else mediaKey(code).also { if (it) controlsVisible = true }
                    }
                    else -> false
                }
            }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.any { it.pressed }) { lastInteraction = SystemClock.uptimeMillis(); controller.unattendedAutoplays = 0 }
                    }
                }
            }) {
            // Phone landscape and other short, wide windows (PhoneShell's compactHeight rule). TV keeps its 10-foot layout.
            val compact = !television && maxHeight < 480.dp && maxWidth > 540.dp
            SideEffect { compactControls = compact }
            AndroidView(factory = { PlayerView(it).apply { useController = false }.also { videoView = it } },
                update = { it.keepScreenOn = state.playWhenReady && state.phase in setOf(
                    PlaybackPhase.RESOLVING, PlaybackPhase.BUFFERING, PlaybackPhase.PLAYING); controller.attachVideo(it) },
                onRelease = { it.keepScreenOn = false; controller.detachVideo(it); if (videoView === it) videoView = null },
                modifier = Modifier.fillMaxSize())
            // Loading is visible even with hidden controls; screen readers hear the status in the controls.
            state.busyStatus(swarmEmpty)?.takeIf { !pictureInPicture }?.let { status ->
                Column(Modifier.align(Alignment.Center).clearAndSetSemantics {}, horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(Modifier.size(56.dp), color = mint, strokeWidth = 4.dp)
                    if (!controlsVisible || controlsLocked) {
                        Spacer(Modifier.height(12.dp))
                        Text(status, color = Color.White, modifier = Modifier.background(Color.Black.copy(alpha = .55f),
                            RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 6.dp))
                    }
                }
            }
            seekFeedback?.takeIf { !pictureInPicture }?.let { (forward, _) ->
                Text("${if (forward) "+" else "−"}${state.preferences.seekStepMs / 1000} s", color = Color.White,
                    modifier = Modifier.align(if (forward) Alignment.CenterEnd else Alignment.CenterStart).padding(horizontal = 48.dp)
                        .background(Color.Black.copy(alpha = .55f), RoundedCornerShape(24.dp)).padding(horizontal = 16.dp, vertical = 8.dp)
                        .clearAndSetSemantics {})
            }
            if (lockHint && controlsLocked && !pictureInPicture) {
                Text("Controls locked · tap Unlock controls", color = Color.White, modifier = Modifier.align(Alignment.Center)
                    .background(Color.Black.copy(alpha = .6f), RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 6.dp))
            }
            if (syncOpen && !pictureInPicture) {
                // Non-modal: the subtitles being adjusted stay visible below the strip.
                val syncFocus = remember { FocusRequester() }
                LaunchedEffect(Unit) { try { syncFocus.requestFocus() } catch (_: IllegalStateException) {} }
                Column(Modifier.align(Alignment.TopCenter).fillMaxWidth()
                    .background(Color.Black.copy(alpha = .78f)).padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    PlayerText("Subtitle timing · ${subtitleDelayLabel(state.subtitleDelayMs)}",
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        PlayerAction("−1 s", { controller.adjustSubtitleDelay(-1_000) })
                        PlayerAction("−0.25 s", { controller.adjustSubtitleDelay(-250) }, Modifier.focusRequester(syncFocus))
                        PlayerAction("+0.25 s", { controller.adjustSubtitleDelay(250) })
                        PlayerAction("+1 s", { controller.adjustSubtitleDelay(1_000) })
                        PlayerAction("Reset timing", { controller.setSubtitleDelay(0) }, enabled = state.subtitleDelayMs != 0L)
                        PlayerAction("Done", { closeAll() }, primary = true)
                    }
                    PlayerText("Choose + when subtitles appear too early, − when they appear too late.")
                }
            }
            if (pictureInPicture) {
                // The system owns PiP controls; only a small status keeps a stalled/failed window explicable.
                when {
                    state.busyStatus(swarmEmpty) != null -> CircularProgressIndicator(Modifier.align(Alignment.Center).size(28.dp),
                        color = mint, strokeWidth = 3.dp)
                    state.phase == PlaybackPhase.FAILED -> Text("Playback stopped", color = Color.White,
                        modifier = Modifier.align(Alignment.Center).background(Color.Black.copy(alpha = .6f)).padding(6.dp))
                }
            } else if (syncOpen) {
                // The timing strip replaces the controls while open.
            } else if (controlsLocked) {
                Box(Modifier.fillMaxSize().clickable {})
                PlayerAction("Unlock controls", { controlsLocked = false; controlsVisible = true },
                    Modifier.align(Alignment.TopEnd).padding(16.dp))
            } else if (!controlsVisible) {
                LaunchedEffect(Unit) { revealFocus.requestFocus() }
                if (television) Box(Modifier.fillMaxSize().focusRequester(revealFocus)
                    // Left/right while hidden seeks one step and reveals the seek bar for further presses.
                    .onPreviewKeyEvent(::hiddenControlsKey)
                    .clickable(role = Role.Button, onClickLabel = "Show controls") { controlsVisible = true }
                    .semantics { contentDescription = "Show controls" })
                else Box(Modifier.fillMaxSize().focusRequester(revealFocus).focusable()
                    .onKeyEvent { event ->
                        if (event.type == KeyEventType.KeyUp && event.key in setOf(Key.Enter, Key.DirectionCenter, Key.NumPadEnter, Key.Spacebar)) {
                            controlsVisible = true; true
                        } else false
                    }
                    // Tap shows controls; double-tap on the left/right half seeks one step.
                    .pointerInput(Unit) {
                        detectTapGestures(onTap = { controlsVisible = true }, onDoubleTap = { doubleTapSeek(it.x, size.width) })
                    }
                    .semantics {
                        contentDescription = "Show controls"
                        role = Role.Button
                        onClick(label = "Show controls") { controlsVisible = true; true }
                    })
            } else {
                LaunchedEffect(Unit) {
                    if (focusSeekOnReveal) {
                        focusSeekOnReveal = false
                        try { seekFocus.requestFocus() } catch (_: IllegalStateException) { sourceFocus.requestFocus() }
                    } else if (restoreFocus == null) sourceFocus.requestFocus() // a closing menu restores its launcher
                }
                // Touch: tapping the picture hides the controls; double-tap still seeks.
                if (!television) Box(Modifier.fillMaxSize().pointerInput(active) {
                    detectTapGestures(onTap = { if (active && selector == null) controlsVisible = false },
                        onDoubleTap = { doubleTapSeek(it.x, size.width) })
                })
                // Compact: no title band while playing; 'Hide controls' stays top-right for TalkBack and keyboards.
                val showTitle = !compact || !state.playWhenReady || state.phase !in setOf(PlaybackPhase.PLAYING, PlaybackPhase.BUFFERING)
                Row(Modifier.align(Alignment.TopCenter).fillMaxWidth()
                    .then(if (showTitle) Modifier.background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = .85f), Color.Transparent))) else Modifier)
                    .padding(horizontal = if (compact) 12.dp else 16.dp, vertical = if (compact) 4.dp else 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (showTitle) CinemaText(title.ifBlank { "Now playing" }, Modifier.weight(1f), maxLines = 1) else Spacer(Modifier.weight(1f))
                    PlayerAction("Hide controls", { controlsVisible = false })
                }
                Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .heightIn(max = maxHeight * .72f)
                    .onSizeChanged { controlsHeightPx = it.height }
                    .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = .72f), Color.Black.copy(alpha = .96f))))
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = if (compact) 12.dp else 16.dp, vertical = if (compact) 4.dp else 12.dp),
                    verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 6.dp)) {
                    val status = state.failure?.message ?: when {
                        state.phase == PlaybackPhase.IDLE -> "Playback stopped"
                        state.phase == PlaybackPhase.PAUSED -> "Paused"
                        state.phase == PlaybackPhase.ENDED -> "Playback ended"
                        else -> state.busyStatus(swarmEmpty, includeSwarm = false)?.let { if (it == "Starting playback…") "Resolving source…" else it }
                    }
                    status?.let { message -> PlayerText(message, if (state.failure != null || state.reconnecting || swarmEmpty ||
                        state.phase == PlaybackPhase.ENDED || state.sourceStatus == TorrentPlaybackStatus.STALLED)
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier) }
                    // Peers and speed change every second: shown, but outside the announced live region.
                    // Compact shows them only while busy; Playback settings lists them otherwise.
                    if (state.failure == null && (!compact || state.phase in setOf(PlaybackPhase.RESOLVING, PlaybackPhase.BUFFERING)))
                        state.swarmSummary()?.let { PlayerText(it) }
                    state.warnings.forEach { warning ->
                        PlayerText(warning.message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    }
                    val behindLive = state.live && (state.liveOffsetMs ?: 0) > BEHIND_LIVE_MS
                    val timeLabel = if (!state.live) time else if (behindLive) "LIVE · ${formatPlaybackTime(state.liveOffsetMs)} behind" else "LIVE"
                    if (!compact) PlayerText(timeLabel)
                    if (state.startedFromMs > 0 && resumeDismissedFor != state.sourceGeneration && !state.live &&
                        state.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            PlayerText("Resumed from ${formatPlaybackTime(state.startedFromMs)}", Modifier.align(Alignment.CenterVertically))
                            PlayerAction("Start over", {
                                resumeDismissedFor = controller.state.value.sourceGeneration
                                controller.seekTo(0)
                            }, enabled = state.canSeekRelative())
                        }
                    }
                    // Compact: time and step buttons share the seek bar's line (seekFocus stays attached either way).
                    if (compact) {
                        val display = state.preferences.timeDisplay
                        val liveTemplate = if (state.live) zeroDigits(timeLabel) else null
                        val templates = remember(display, duration, liveTemplate, configuration) {
                            compactTimeTemplates(display, duration, liveTemplate) {
                                val clock = DateFormat.getTimeFormat(context)
                                listOf(10, 22).map { hour -> clock.format(java.util.Calendar.getInstance().apply {
                                    set(java.util.Calendar.HOUR_OF_DAY, hour); set(java.util.Calendar.MINUTE, 0)
                                }.time) }
                            }
                        }
                        CompactSeekRow(timeLabel, templates, state.sourceGeneration, input.gesture.previewMs != null, 8.dp, 160.dp) {
                            if (active) PlayerAction("−${state.preferences.seekStepMs / 1000}s", { input.seekStep(false) }, enabled = state.canSeekRelative())
                            SeekControl(input, state, Modifier.layoutId(SEEK_BAR).focusRequester(seekFocus), barHeight = 48.dp)
                            if (active) PlayerAction("+${state.preferences.seekStepMs / 1000}s", { input.seekStep(true) }, enabled = state.canSeekRelative())
                        }
                    } else SeekControl(input, state, Modifier.focusRequester(seekFocus))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val ended = state.phase == PlaybackPhase.ENDED
                        val refreshable = onRefreshSources != null && state.phase == PlaybackPhase.FAILED &&
                            state.failure in setOf(PlaybackFailure.EXPIRED, PlaybackFailure.NOT_MEDIA, PlaybackFailure.HOST_NOT_FOUND)
                        if (ended && nextEpisodeLabel != null) PlayerAction("Next episode", onNextEpisode, Modifier.focusRequester(sourceFocus), primary = true)
                        if (refreshable) PlayerAction("Refresh sources", { onRefreshSources?.invoke() }, Modifier.focusRequester(sourceFocus), primary = true)
                        if (active) {
                            PlayerAction(if (state.playWhenReady) "Pause" else "Play", {
                                if (controller.state.value.playWhenReady) controller.pause() else controller.resume()
                            }, Modifier.focusRequester(sourceFocus), primary = true)
                            if (!compact) {
                                PlayerAction("−${state.preferences.seekStepMs / 1000}s", { input.seekStep(false) }, enabled = state.canSeekRelative())
                                PlayerAction("+${state.preferences.seekStepMs / 1000}s", { input.seekStep(true) }, enabled = state.canSeekRelative())
                            }
                            if (behindLive) PlayerAction("Go live", { controller.seekToLiveEdge() })
                        }
                        val canRetry = state.phase == PlaybackPhase.FAILED && state.failure?.retryable == true
                        if (canRetry) PlayerAction("Try again", { controller.retry() }, if (refreshable) Modifier else Modifier.focusRequester(sourceFocus),
                            primary = !refreshable)
                        if (ended) PlayerAction("Replay from beginning", { controller.replay() },
                            if (nextEpisodeLabel == null) Modifier.focusRequester(sourceFocus) else Modifier, primary = nextEpisodeLabel == null)
                        if (!active) PlayerAction("Choose another source", onChooseSource,
                            if (canRetry || refreshable || ended) Modifier else Modifier.focusRequester(sourceFocus))
                        if (beforeFirstFrame && state.phase in setOf(PlaybackPhase.RESOLVING, PlaybackPhase.BUFFERING)) PlayerAction("Cancel", onChooseSource)
                        // Compact: mid-episode it is in Playback settings; during the credits it stays here.
                        if (nextEpisodeLabel != null && !ended && (!compact || creditsNext)) PlayerAction("Next episode", onNextEpisode)
                        PlayerAction("Playback settings", { open(PlayerSelector.SETTINGS) },
                            Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.SETTINGS)))
                        PlayerAction("Audio & subtitles", { open(PlayerSelector.TRACKS) },
                            Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.TRACKS)))
                    }
                    if (state.phase == PlaybackPhase.ENDED && nextEpisodeLabel != null) {
                        PlayerText("Up next · $nextEpisodeLabel")
                        if (stillWatching) PlayerText("Still watching? Choose Next episode to continue.")
                        else if (sleepRemaining != null) PlayerText("The sleep timer is on, so the next episode won't start by itself.")
                        else if (state.sleepExpired) PlayerText("The sleep timer ended, so the next episode won't start by itself.")
                        nextCountdown?.let { seconds ->
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                PlayerText("Playing in $seconds s", Modifier.align(Alignment.CenterVertically))
                                PlayerAction("Cancel autoplay", { nextCancelledFor = controller.state.value.sourceGeneration })
                            }
                        }
                    }
                    // Compact: Playback settings shows 'Sleep timer · N min'.
                    if (!compact) sleepRemaining?.let { PlayerText("Sleep timer · ${(it + 59_999) / 60_000} min remaining") }

                }
            }
            // Drawn last so it sits above the hidden-controls tap layer and can be tapped or focused.
            if (creditsNext && !controlsVisible && !controlsLocked && !pictureInPicture && selector == null) {
                if (television) LaunchedEffect(Unit) { if (input.gesture.previewMs == null) try { creditsFocus.requestFocus() } catch (_: IllegalStateException) {} }
                PlayerAction("Next episode ▸", onNextEpisode, Modifier.align(Alignment.BottomEnd).padding(24.dp).focusRequester(creditsFocus)
                    .onPreviewKeyEvent(::hiddenControlsKey), primary = true)
            }
        }
        if (!pictureInPicture) selector?.takeIf { it != PlayerSelector.SYNC }?.let { kind ->
            Dialog(onDismissRequest = ::close) {
                val currentChoiceFocus = remember(kind) { FocusRequester() }
                // The dialog stays composed while its lists change, so they share one scroll position.
                val choicesScroll = rememberScrollState()
                var tracksScrollPx by remember { mutableIntStateOf(0) }
                LaunchedEffect(kind) {
                    val returning = kind == PlayerSelector.TRACKS && restoreSubtitleLanguage != null
                    if (kind == PlayerSelector.SUBTITLE_LANGUAGE || returning) {
                        withFrameNanos {} // the new rows are laid out, so the scroll range is theirs
                        choicesScroll.scrollTo(if (returning) tracksScrollPx else 0)
                    }
                    // The language row is found by name, so this works even if addon results moved it.
                    val restored = returning && try { subtitleLanguageFocus.requestFocus(); true } catch (_: IllegalStateException) { false }
                    restoreSubtitleLanguage = null
                    if (!restored && kind in setOf(PlayerSelector.TRACKS, PlayerSelector.SUBTITLE_LANGUAGE, PlayerSelector.SPEED,
                            PlayerSelector.PICTURE, PlayerSelector.SEEK, PlayerSelector.TIME))
                        try { currentChoiceFocus.requestFocus() } catch (_: IllegalStateException) {} // an emptied list has no rows
                }
                fun focusCurrent(selected: Boolean): Modifier =
                    if (selected) Modifier.focusRequester(currentChoiceFocus) else Modifier
                Surface(shape = RoundedCornerShape(20.dp),
                    color = if (television) androidx.tv.material3.MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surface) {
                    Column(Modifier.fillMaxWidth().heightIn(max = 480.dp).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f, fill = false).verticalScroll(choicesScroll),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            LaunchedEffect(kind, restoreFocus) {
                                if (kind == PlayerSelector.SETTINGS) restoreFocus?.let {
                                    launcherFocus.getValue(it).requestFocus(); restoreFocus = null
                                }
                            }
                            PlayerText(when (kind) {
                                PlayerSelector.SETTINGS -> "Playback settings"
                                PlayerSelector.TRACKS -> "Audio & subtitles"
                                PlayerSelector.SUBTITLE_LANGUAGE -> "Subtitles · ${subtitleLanguageMenu.orEmpty()}"
                                PlayerSelector.SLEEP -> "Sleep timer"
                                PlayerSelector.SPEED -> "Playback speed"
                                PlayerSelector.PICTURE -> "Picture size"
                                PlayerSelector.SEEK -> "Seeking"
                                PlayerSelector.TIME -> "Time display"
                                PlayerSelector.SYNC -> "Subtitle timing"
                            })
                            when (kind) {
                                PlayerSelector.SETTINGS -> {
                                    // Moved out of the compact phone-landscape overlay.
                                    if (compactControls) {
                                        if (state.failure == null) state.swarmSummary()?.let { PlayerText("Torrent · $it") }
                                        if (nextEpisodeLabel != null && state.phase != PlaybackPhase.ENDED)
                                            PlayerAction("Next episode · $nextEpisodeLabel", { closeAll(false); onNextEpisode() })
                                    }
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
                                    PlayerAction("Stop playback", { closeAll(false); (onStopPlayback ?: onChooseSource)() })
                                }
                                PlayerSelector.TRACKS -> {
                                    if (state.video.isNotEmpty()) {
                                        PlayerText("Quality")
                                        PlayerAction("Automatic", { controller.selectVideo(null); closeAll() }, selected = state.qualityAutomatic)
                                        state.video.forEach { track -> PlayerAction(track.label, {
                                            controller.selectVideo(track.id); closeAll()
                                        }, selected = !state.qualityAutomatic && track.selected) }
                                    }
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
                                    // 100+ addon subtitles are listed by language; their files open in a sub-list.
                                    val deviceLanguages = remember(configuration) { configuration.locales.let { list -> List(list.size()) { list[it].toLanguageTag() } } }
                                    val subtitleChoices = remember(state.subtitles, state.preferences.options.preferredSubtitleLanguage, deviceLanguages) {
                                        subtitleEntries(state.subtitles, state.preferences.options.preferredSubtitleLanguage, deviceLanguages)
                                    }
                                    // A current choice inside a language list is named here, so nobody has to open lists to find it.
                                    subtitleChoices.firstNotNullOfOrNull { entry -> (entry as? SubtitleEntry.Language)?.tracks?.firstOrNull { it.selected } }
                                        ?.let { PlayerText("Current · ${it.label}") }
                                    // Arriving results can regroup the focused row away (a file absorbed into its language,
                                    // 8 files becoming 9). Out of touch mode Compose gives the lost focus straight to the
                                    // row nearest the dialog's top; focus follows the file to the row that now holds it.
                                    var focusedSubtitle by remember { mutableStateOf<SubtitleEntry?>(null) }
                                    val latestChoices by rememberUpdatedState(subtitleChoices)
                                    // Computed from the anchor as it was before this regrouping; it stays put until handed on.
                                    val regrouped = focusedSubtitle?.let { subtitleFocusSuccessor(it, subtitleChoices) }
                                    val regroupedFocus = remember { FocusRequester() }
                                    LaunchedEffect(subtitleChoices) {
                                        val successor = regrouped ?: return@LaunchedEffect
                                        withFrameNanos {} // the new row is laid out, so focusing it scrolls it into view
                                        // Not gated on where focus is now: the anchor only outlives its row when that row had focus.
                                        try { regroupedFocus.requestFocus() } catch (_: IllegalStateException) {}
                                        // Handed on (its gain set the anchor) or impossible: either way the removed row stops anchoring.
                                        if (focusedSubtitle?.key != successor.key) focusedSubtitle = null
                                    }
                                    subtitleChoices.forEach { entry -> key(entry.key) {
                                        val tracking = Modifier.onFocusChanged { focus ->
                                            if (focus.isFocused) focusedSubtitle = subtitleFocusAnchor(focusedSubtitle, entry, latestChoices)
                                            // Moving away clears it; a row removed by regrouping keeps it (its key is gone).
                                            else if (focusedSubtitle?.key == entry.key && latestChoices.any { it.key == entry.key }) focusedSubtitle = null
                                        }.then(if (entry.key == regrouped?.key) Modifier.focusRequester(regroupedFocus) else Modifier)
                                        when (entry) {
                                            is SubtitleEntry.Track -> PlayerAction(entry.track.label, {
                                                controller.selectSubtitle(entry.track.id); closeAll()
                                            }, tracking, selected = entry.track.selected)
                                            // A Button, not a radio choice: it opens the language's files.
                                            is SubtitleEntry.Language -> PlayerAction(entry.summary, {
                                                tracksScrollPx = choicesScroll.value; openSubtitleLanguage(entry.name)
                                            }, tracking.then(if (entry.name == restoreSubtitleLanguage) Modifier.focusRequester(subtitleLanguageFocus) else Modifier)
                                                .then(if (entry.selected) Modifier.semantics { stateDescription = "Includes the current subtitles" } else Modifier),
                                                primary = entry.selected)
                                        }
                                    } }
                                    when {
                                        state.subtitleLoading -> PlayerText("Loading subtitles…")
                                        state.subtitlesSearching -> PlayerText("Searching addon subtitles…")
                                    }
                                    // Timing applies to embedded tracks too (DelayedTextRenderer) as well as Kleer-rendered files.
                                    if (state.subtitles.any { it.selected }) {
                                        PlayerAction("Subtitle timing · ${subtitleDelayLabel(state.subtitleDelayMs)}", {
                                            selector = PlayerSelector.SYNC; controlsVisible = false
                                        })
                                    }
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
                                    PlayerText("Language choices are remembered for future videos when matching tracks are available. " +
                                        "Off still shows forced subtitles for foreign-language dialogue.")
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
                                PlayerSelector.SUBTITLE_LANGUAGE -> {
                                    // The live list, not the grouped one: it grows while addons answer and survives regrouping.
                                    val variants = subtitleVariants(state.subtitles, subtitleLanguageMenu)
                                    val focusIndex = variants.indexOfFirst { it.selected }.coerceAtLeast(0)
                                    variants.forEachIndexed { index, track -> key(track.id) {
                                        PlayerAction(track.label, { controller.selectSubtitle(track.id); closeAll() },
                                            focusCurrent(index == focusIndex), selected = track.selected)
                                    } }
                                    when {
                                        state.subtitleLoading -> PlayerText("Loading subtitles…")
                                        state.subtitlesSearching -> PlayerText("Searching addon subtitles…")
                                        variants.isEmpty() -> PlayerText("These subtitles are no longer offered for this video.")
                                    }
                                }
                                PlayerSelector.SYNC -> Unit // Rendered as a non-modal strip over the video.
                                PlayerSelector.TIME -> TimeDisplay.entries.forEach { display ->
                                    val selected = state.preferences.timeDisplay == display
                                    PlayerAction(display.label(), { accept { it.copy(timeDisplay = display) } },
                                        focusCurrent(selected), selected = selected)
                                }
                            }
                        }
                        HorizontalDivider(color = Color.White.copy(alpha = .12f))
                        PlayerAction(when (kind) {
                            PlayerSelector.SETTINGS, PlayerSelector.TRACKS -> "Close"
                            PlayerSelector.SUBTITLE_LANGUAGE -> "Back to Audio & subtitles"
                            else -> "Back to settings"
                        }, ::close, Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

private val LocalTelevision = staticCompositionLocalOf { false }

private const val SEEK_BAR = "seek-bar"
private const val TIME = "time"
private const val TIME_TEMPLATE = "time-template"

/**
 * The compact seek row: [time], then [controls] (step buttons around the [SEEK_BAR]) share one line while the bar keeps
 * [minBar]. Large font scales or long time formats move the time to its own line, so the bar never shrinks away.
 * The time's slot is sized from [templates] and [CompactSeekSlot], so the bar stays put while the label changes;
 * [held] (a seek gesture in progress) also keeps the line choice. [slotKey] resets the slot (a new source).
 */
@Composable
private fun CompactSeekRow(time: String, templates: List<String>, slotKey: Any?, held: Boolean, gap: Dp, minBar: Dp,
    controls: @Composable () -> Unit) {
    val memory = remember { CompactSeekSlot() }
    Layout({
        // Measured, never placed (so never drawn or announced): the widest the label gets.
        Column(Modifier.layoutId(TIME_TEMPLATE).clearAndSetSemantics {}) { templates.forEach { CinemaText(it, maxLines = 1) } }
        CinemaText(time, Modifier.layoutId(TIME), maxLines = 1)
        controls()
    }, Modifier.fillMaxWidth()) { measurables, constraints ->
        val space = gap.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val template = measurables.first { it.layoutId == TIME_TEMPLATE }.measure(loose)
        val label = measurables.first { it.layoutId == TIME }.measure(loose)
        val group = measurables.filter { it.layoutId != TIME && it.layoutId != TIME_TEMPLATE } // −, bar, + (left to right)
        val bar = group.first { it.layoutId == SEEK_BAR }
        val steps = group.filter { it !== bar }.map { it.measure(loose) }
        val stepsWidth = steps.sumOf { it.width + space }
        val slot = memory.width(listOf(slotKey, templates, density, fontScale), maxOf(template.width, label.width), held)
        val geometry = memory.geometry(constraints.maxWidth, slot, stepsWidth, space, minBar.roundToPx(),
            layoutDirection == LayoutDirection.Rtl, held)
        val measuredBar = bar.measure(loose.copy(minWidth = geometry.barWidth, maxWidth = geometry.barWidth))
        var next = 0
        val row = group.map { if (it === bar) measuredBar else steps[next++] }
        val rowHeight = maxOf(row.maxOf { it.height }, if (geometry.oneLine) label.height else 0)
        val top = if (geometry.oneLine) 0 else label.height
        layout(constraints.maxWidth, constraints.constrainHeight(top + rowHeight)) {
            // The time on the leading side; the group with place, not placeRelative, so RTL does not mirror it.
            label.placeRelative(0, if (geometry.oneLine) (rowHeight - label.height) / 2 else 0)
            var x = geometry.groupX
            row.forEach { it.place(x, top + (rowHeight - it.height) / 2); x += it.width + space }
        }
    }
}

@Composable
private fun PlayerText(text: String, modifier: Modifier = Modifier) = CinemaText(text, modifier)

@Composable
private fun PlayerAction(label: String, onClick: () -> Unit, modifier: Modifier = Modifier,
    enabled: Boolean = true, primary: Boolean = false, selected: Boolean? = null) {
    CinemaAction(label, if (selected != null) modifier.semantics { role = Role.RadioButton } else modifier,
        enabled = enabled, primary = primary, selected = selected, onClick = onClick)
}
