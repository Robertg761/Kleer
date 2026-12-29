@file:OptIn(ExperimentalLayoutApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package app.kleer.player

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.os.SystemClock
import android.text.format.DateFormat
import android.view.KeyEvent
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import app.kleer.features.Comfort
import app.kleer.features.preference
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
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.clip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.foundation.focusable
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainHeight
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

internal fun playbackOrientation(landscapeOverride: Boolean?, videoAspect: Float?): Int = when {
    landscapeOverride == true -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    landscapeOverride == false -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    videoAspect != null && videoAspect < 1f -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
}

private enum class PlayerSelector { SETTINGS, TRACKS, SUBTITLE_LANGUAGE, SLEEP, SPEED, PICTURE, SEEK, TIME, SYNC, EPISODES, SOUND_SYNC, CHAPTERS }
private fun PlaybackState.canChooseSpeed(): Boolean =
    phase !in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED) &&
        ((!capabilitiesKnown && phase == PlaybackPhase.RESOLVING) || canSetSpeed)
/** Live playback this far behind the edge offers "Go live". */
private const val BEHIND_LIVE_MS = 30_000L
private const val NEXT_EPISODE_COUNTDOWN_S = 10
private const val MAX_UNATTENDED_AUTOPLAYS = 3
private val playerMediaKeys = setOf(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
    KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND,
    KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD,
    KeyEvent.KEYCODE_MEDIA_STEP_FORWARD, KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD)
private val playPauseKeys = setOf(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
    KeyEvent.KEYCODE_MEDIA_STOP)
/** True while a player screen is composed; auto-enter picture-in-picture is only armed then. */
object PlayerPresence { val shown = kotlinx.coroutines.flow.MutableStateFlow(false) }
/** The sleep timer's lengths, in milliseconds. */
internal val SleepTimerChoices = listOf(15, 30, 60, 90).map { it * 60_000L }
/** Time left on the sleep timer, rounded up to the minute: "25m", "1h 5m". */
internal fun sleepLeft(remainingMs: Long): String = durationWords((remainingMs + 59_999) / 60_000)
internal const val usesKleerPlaybackControls = true

internal fun subtitleDelayLabel(delayMs: Long): String = when {
    delayMs == 0L -> "In sync"
    else -> String.format(java.util.Locale.ROOT, "%+.2fs %s", delayMs / 1000.0, if (delayMs > 0) "later" else "earlier")
}
internal fun formatRate(bytesPerSecond: Long): String = when {
    bytesPerSecond >= 1_000_000 -> String.format(java.util.Locale.ROOT, "%.1f MB/s", bytesPerSecond / 1_000_000.0)
    else -> "${(bytesPerSecond / 1_000).coerceAtLeast(0)} KB/s"
}
/** What the loading indicator says; null when nothing is loading. */
internal fun PlaybackState.swarmSummary(): String? = torrentPeers?.let { peers ->
    listOfNotNull("$peers ${if (peers == 1) "peer" else "peers"}", torrentRateBps?.takeIf { it > 0 }?.let(::formatRate)).joinToString(" · ")
}
/** What Kleer is doing by itself to get playback going again; null when it is not. */
internal fun PlaybackState.recoveryStatus(): String? = when (recovery) {
    PlaybackRecovery.RESTARTING -> "Playback was interrupted. Picking up where it stopped…"
    PlaybackRecovery.SWITCHING -> "That source isn't working. Trying another…"
    null -> null
}
/** What the failure card says: the failure, and what Kleer already did or is still doing about it. */
internal fun PlaybackState.failureText(): String? = failure?.let { failure ->
    when {
        waitingForConnection -> "The source can't be reached right now. Playback will carry on by itself when the connection is back."
        sourceSwitches > 0 -> "${failure.message} ${if (sourceSwitches == 1) "One other source was" else "$sourceSwitches other sources were"} tried too."
        else -> failure.message
    }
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

/** Attach video only. The application/service controller retains all playback lifecycle ownership. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
/** Whether the playback details overlay is shown; toggled from Playback settings. */
private val LocalPlaybackDetails = androidx.compose.runtime.compositionLocalOf<androidx.compose.runtime.MutableState<Boolean>?> { null }

@Composable
fun PlayerScreen(controller: PlaybackController, onChooseSource: () -> Unit, modifier: Modifier = Modifier,
    /** The phone top bar's back arrow: the same as system Back (issue #54). Choosing another source stays in the menu. */
    onBack: (() -> Unit)? = null,
    /** Keeps the TV strip up when a fresh start's picture arrives (tests of the strip itself start with it showing). */
    stripOnStart: Boolean = false,
    television: Boolean = false, wallClockMs: () -> Long = System::currentTimeMillis, title: String = "",
    nextEpisodeLabel: String? = null, onNextEpisode: () -> Unit = {},
    pictureInPicture: Boolean = false, onPictureInPicture: (() -> Unit)? = null,
    episodeLabel: String? = null, backdrop: String? = null, logo: String? = null, autoLandscape: Boolean = true,
    onRefreshSources: (() -> Unit)? = null, onStopPlayback: (() -> Unit)? = null,
    seasons: List<app.kleer.browse.PlayerSeason> = emptyList(),
    previousEpisodeLabel: String? = null, onPlayEpisode: (String) -> Unit = {}, onPreviousEpisode: () -> Unit = {},
    skipLookup: SkipLookup? = null,
    findSkips: suspend (SkipLookup, Long?) -> SkipSegments = SkipSegmentRepository::lookup) {
    // The position ticks twice a second. Only what draws it reads [ticking]; everything else reads [state], which
    // holds still between real changes, so a tick (or every repeat of a held seek key) no longer recomposes the player.
    val ticking = controller.state.collectAsState()
    val state by remember { derivedStateOf { ticking.value.copy(positionMs = 0, bufferedPositionMs = 0) } }
    val input = rememberSeekInputOwner(controller, television)
    val previewing by remember(input) { derivedStateOf { input.previewMs != null } }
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
    // Television: a seek that starts with the overlay hidden brings up the timeline alone, and it leaves again quickly.
    var quietReveal by remember { mutableStateOf(false) }
    // Play was just pressed on the remote: the overlay has done its job and gets out of the way sooner.
    var resumedByRemote by remember { mutableStateOf(false) }
    // Play was just asked for by a tap on the middle of the picture: the controls step aside quickly, as after the remote.
    var resumedByTouch by remember { mutableStateOf(false) }
    // Counts the plays and pauses asked for by touch; each one sends a ring out from the play button.
    var touchToggles by remember { mutableIntStateOf(0) }
    fun showControls() { quietReveal = false; controlsVisible = true }
    var controlsLocked by remember { mutableStateOf(false) }
    val sleepRemaining by controller.sleepTimer.remainingMs.collectAsState()
    var lastInteraction by remember { mutableLongStateOf(SystemClock.uptimeMillis()) }
    var videoView by remember { mutableStateOf<PlayerView?>(null) }
    val revealFocus = remember { FocusRequester() }
    val cancelFocus = remember { FocusRequester() }
    // First picture of this source.
    var frameRendered by remember(state.sourceGeneration) { mutableStateOf(false) }
    // Playback of this source has begun: the picture is there and the player is no longer loading or holding its start
    // (a TV changing display mode for the video keeps the first frame paused for a few seconds). The loading screen
    // stays up until then, so a start is one screen from Play to moving picture, not a frozen first frame under a
    // "Buffering…" chip and the controls while the TV blanks for its change of mode.
    var started by remember(state.sourceGeneration) { mutableStateOf(false) }
    LaunchedEffect(frameRendered, state.phase) {
        if (frameRendered && state.phase != PlaybackPhase.RESOLVING && state.phase != PlaybackPhase.BUFFERING) started = true
    }
    val preparing = !started && (state.phase == PlaybackPhase.RESOLVING || state.phase == PlaybackPhase.BUFFERING)
    // Television: a fresh start fades from the loading screen straight into a clear picture; the strip used to sit over
    // its first seconds (issue #72). A resumed start keeps it, since it carries "Resumed from … · Start over".
    LaunchedEffect(started) {
        if (television && started && !stripOnStart && controller.state.value.startedFromMs <= 0 && selector == null && !controlsLocked)
            controlsVisible = false
    }
    val seekFocus = remember { FocusRequester() }
    var focusSeekOnReveal by remember { mutableStateOf(false) }
    var revealFocused by remember { mutableStateOf(false) }
    var controlsHeightPx by remember { mutableIntStateOf(0) }
    // Set from the overlay's own constraints; the settings dialog (composed outside them) reads it.
    var compactControls by remember { mutableStateOf(false) }
    var resumeDismissedFor by remember { mutableLongStateOf(-1L) }
    var nextCancelledFor by remember { mutableLongStateOf(-1L) }
    var nextCountdown by remember { mutableStateOf<Int?>(null) }
    var seekFeedback by remember(state.sourceGeneration) { mutableStateOf<Pair<Long, Long>?>(null) }
    var swarmEmpty by remember { mutableStateOf(false) }
    val waitingForPeers = state.sourceStatus in setOf(TorrentPlaybackStatus.FINDING_PEERS, TorrentPlaybackStatus.STALLED) &&
        (state.torrentPeers ?: 0) == 0 && state.phase in setOf(PlaybackPhase.RESOLVING, PlaybackPhase.BUFFERING)
    LaunchedEffect(state.sourceGeneration, waitingForPeers) {
        swarmEmpty = false
        if (waitingForPeers) { delay(45_000); swarmEmpty = true }
    }
    LaunchedEffect(state.phase) {
        if (state.phase in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED, PlaybackPhase.RESOLVING, PlaybackPhase.PAUSED)) {
            showControls(); controlsLocked = false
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
        val lastPress = lastInteraction
        delay(150)
        if (lastPress != lastInteraction) { settle = null; return@LaunchedEffect }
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
        if (selector == PlayerSelector.SYNC || selector == PlayerSelector.SOUND_SYNC) showControls()
        restoreFocus = if (restore) when (selector) {
            PlayerSelector.TRACKS, PlayerSelector.SUBTITLE_LANGUAGE, PlayerSelector.SYNC, PlayerSelector.SOUND_SYNC -> PlayerSelector.TRACKS
            PlayerSelector.EPISODES -> PlayerSelector.EPISODES
            PlayerSelector.CHAPTERS -> if (compactControls) PlayerSelector.SETTINGS else PlayerSelector.CHAPTERS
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
            PlayerSelector.CHAPTERS -> if (compactControls) {
                selector = PlayerSelector.SETTINGS
                restoreFocus = closing
            } else closeAll()
            // A language's subtitle list returns to its row in Audio & subtitles.
            PlayerSelector.SUBTITLE_LANGUAGE -> { restoreSubtitleLanguage = subtitleLanguageMenu; selector = PlayerSelector.TRACKS }
            else -> closeAll()
        }
    }
    fun openSubtitleLanguage(name: String) { subtitleLanguageMenu = name; open(PlayerSelector.SUBTITLE_LANGUAGE) }
    LaunchedEffect(pictureInPicture) {
        if (pictureInPicture) { closeAll(false); controlsLocked = false }
        else showControls()
    }
    fun accept(update: (PlaybackPreferences) -> PlaybackPreferences) {
        controller.updatePreferences(update(controller.state.value.preferences))
        close()
    }
    val active = state.phase !in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED)
    val confirmExit = preference(Comfort.guard)
    var exitAt by remember(state.sourceGeneration) { mutableStateOf(0L) }
    fun leave() {
        val now = SystemClock.uptimeMillis()
        if (confirmExit && state.phase == PlaybackPhase.PLAYING && (exitAt == 0L || now - exitAt > 2000)) exitAt = now
        else (onBack ?: onChooseSource)()
    }
    LaunchedEffect(exitAt) { if (exitAt != 0L) { delay(2000); exitAt = 0L } }
    BackHandler(confirmExit && state.phase == PlaybackPhase.PLAYING && !pictureInPicture) { leave() }
    BackHandler(television && active && controlsVisible && !controlsLocked && selector == null && !pictureInPicture && !preparing) {
        controlsVisible = false
    }
    BackHandler(selector != null && !pictureInPicture) { close() }
    // Locked controls ignore Back/edge swipes too; otherwise a stray gesture would stop playback.
    var lockHint by remember { mutableStateOf(false) }
    BackHandler(controlsLocked && !pictureInPicture) { lockHint = true }
    LaunchedEffect(lockHint) { if (lockHint) { delay(2_000); lockHint = false } }
    val speedAvailable = state.canChooseSpeed()
    // Functions, not values: they read the ticking position, so they are called only where the time is drawn.
    fun position(): Long = input.previewMs ?: ticking.value.positionMs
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
    // Phones watch in landscape: request it while the player is on screen. PhoneShell hands rotation back once playback
    // (and any autoplay hand-off through "preparing") is over, so it is deliberately not restored here.
    val hostActivity = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull()
    }
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val featureEnv = app.kleer.features.LocalFeatureHost.current?.env
    val playing by controller.nowPlaying.collectAsState()
    val timing = remember(playing, featureEnv?.profileId) {
        playing?.let {
            val id = java.util.UUID.nameUUIDFromBytes((it.type + "/" + it.metaId + "/" + it.videoId).toByteArray())
            androidx.datastore.preferences.core.longPreferencesKey("subtitle_${featureEnv?.profileId}_$id")
        }
    }
    val readyForTiming = state.phase == PlaybackPhase.PLAYING || state.phase == PlaybackPhase.PAUSED
    var restored by remember(state.sourceGeneration, timing) { mutableStateOf(false) }
    LaunchedEffect(timing, readyForTiming, state.sourceGeneration) {
        if (readyForTiming && !restored && timing != null && featureEnv != null) {
            featureEnv.settings.awaitLoaded()
            featureEnv.settings.get(timing)?.let { controller.setSubtitleDelay(it) }
            restored = true
        }
    }
    fun timeSubtitles(delta: Long?) {
        if (delta == null) controller.setSubtitleDelay(0) else controller.adjustSubtitleDelay(delta)
        val delay = controller.state.value.subtitleDelayMs
        if (timing != null) featureEnv?.settings?.set(timing, delay.takeIf { it != 0L })
    }
    val haptic = preference(Comfort.haptic) && !television
    val touchView = androidx.compose.ui.platform.LocalView.current
    fun pulse() { if (haptic) touchView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK) }
    val swipes = !television && preference(Comfort.gestures)
    var boost by remember(state.sourceGeneration) { mutableStateOf(false) }
    fun startBoost() {
        if (controller.state.value.canSetSpeed && !controller.state.value.live) {
            controller.boostSpeed(true)
            boost = true
            pulse()
        }
    }
    suspend fun androidx.compose.foundation.gestures.PressGestureScope.endBoost() {
        try { tryAwaitRelease() } finally {
            if (boost) { controller.boostSpeed(false); boost = false }
        }
    }
    var level by remember { mutableStateOf<String?>(null) }
    DisposableEffect(hostActivity) {
        val window = hostActivity?.window
        val original = window?.attributes?.screenBrightness
        onDispose { if (window != null && original != null) window.attributes = window.attributes.apply { screenBrightness = original } }
    }
    val swipe = if (!swipes || !active || selector != null || controlsLocked || pictureInPicture) Modifier
    else Modifier.pointerInput(hostActivity, state.sourceGeneration) {
        val audio = context.getSystemService(android.media.AudioManager::class.java)
        val stream = android.media.AudioManager.STREAM_MUSIC
        var left = false
        var value = 0f
        try {
            detectVerticalDragGestures(onDragStart = {
                left = it.x < size.width / 2
                value = if (left) hostActivity?.window?.attributes?.screenBrightness?.takeIf { b -> b >= 0 }
                    ?: (android.provider.Settings.System.getInt(context.contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS, 128) / 255f)
                else audio.getStreamVolume(stream).toFloat() / audio.getStreamMaxVolume(stream).coerceAtLeast(1)
            }, onDragEnd = { level = null }, onDragCancel = { level = null }) { change, dy ->
                value = (value - dy / size.height.coerceAtLeast(1)).coerceIn(if (left) .03f else 0f, 1f)
                if (left) hostActivity?.window?.let { it.attributes = it.attributes.apply { screenBrightness = value } }
                else runCatching { audio.setStreamVolume(stream, (value * audio.getStreamMaxVolume(stream) + .5f).toInt(), 0) }
                level = (if (left) "Brightness " else "Volume ") + (100 * value).toInt() + "%"
                change.consume()
            }
        } finally { level = null }
    }
    val rotatable = autoLandscape && !television && hostActivity != null && configuration.smallestScreenWidthDp < 600
    var landscapeOverride by remember { mutableStateOf<Boolean?>(null) }
    val landscape = configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val videoAspect = state.videoAspect
    LaunchedEffect(hostActivity, rotatable, landscapeOverride, videoAspect, pictureInPicture) {
        val activity = hostActivity ?: return@LaunchedEffect
        if (!rotatable || pictureInPicture || activity.isInMultiWindowMode) return@LaunchedEffect
        activity.requestedOrientation = playbackOrientation(landscapeOverride, videoAspect)
    }
    // Elapsed sits left of the bar; the right label follows the chosen time display.
    fun elapsedLabel(): String = formatPlaybackTime(position())
    fun trailingLabel(): String = when (state.preferences.timeDisplay) {
        TimeDisplay.ELAPSED_TOTAL -> formatPlaybackTime(duration)
        TimeDisplay.REMAINING -> "${formatPlaybackTime(remainingTimeMs(position(), duration))} left"
        TimeDisplay.FINISH_TIME -> {
            val finish = finishTimeEpochMs(position(), duration, state.effectiveSpeed,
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
    fun hideDelay(defaultMs: Int): Long =
        if (android.os.Build.VERSION.SDK_INT >= 29) accessibility.getRecommendedTimeoutMillis(defaultMs,
            AccessibilityManager.FLAG_CONTENT_CONTROLS or AccessibilityManager.FLAG_CONTENT_TEXT).toLong() else defaultMs.toLong()
    val hideDelayMs = remember(accessibility) { hideDelay(5_000) }
    // The timeline alone after a seek, or the overlay after Play: nothing left to read or press.
    val briefHideDelayMs = remember(accessibility) { hideDelay(2_000) }
    // Play tapped on the picture: long enough to see the button change, then the picture is clear again.
    val touchResumeHideDelayMs = remember(accessibility) { hideDelay(1_100) }
    // Inactivity hides the TV overlay too; each remote press restarts its clock.
    LaunchedEffect(controlsVisible, state.phase, selector, lastInteraction, input.focused, previewing, inputMode, touchExploration,
        quietReveal, resumedByRemote, resumedByTouch) {
        if (controlsVisible && (television || inputMode == InputMode.Touch && !input.focused) &&
            !touchExploration && selector == null && !previewing && state.phase == PlaybackPhase.PLAYING) {
            delay(when {
                television && (quietReveal || resumedByRemote) -> briefHideDelayMs
                !television && resumedByTouch -> touchResumeHideDelayMs
                else -> hideDelayMs
            })
            controlsVisible = false
        }
    }
    val headline = remember(title, episodeLabel) {
        if (episodeLabel != null) title to episodeLabel
        else title.substringBefore(" · ") to title.substringAfter(" · ", "").ifBlank { null }
    }
    val backDispatcher = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    // The compact row shows one label in a slot sized from compactTimeTemplates.
    fun compactTime(): String = when (state.preferences.timeDisplay) {
        TimeDisplay.ELAPSED_TOTAL -> "${elapsedLabel()} / ${trailingLabel()}"
        TimeDisplay.REMAINING -> "Remaining ${formatPlaybackTime(remainingTimeMs(position(), duration))}"
        TimeDisplay.FINISH_TIME -> trailingLabel()
    }
    // Keep subtitles above the visible controls (and back at the bottom once they hide).
    val syncOpen = selector == PlayerSelector.SYNC || selector == PlayerSelector.SOUND_SYNC
    val bottomShown = controlsVisible && active && !preparing
    LaunchedEffect(bottomShown, controlsLocked, pictureInPicture, controlsHeightPx, syncOpen) {
        controller.setSubtitleInset(if (bottomShown && !controlsLocked && !pictureInPicture && !syncOpen) controlsHeightPx else 0)
    }
    DisposableEffect(controller) { onDispose { controller.setSubtitleInset(0) } }
    // A new warning (unsupported audio/video, unavailable subtitles) must be seen, not hidden behind idle controls.
    LaunchedEffect(state.warnings) {
        if (state.warnings.isNotEmpty() && !pictureInPicture) { showControls(); lastInteraction = SystemClock.uptimeMillis() }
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
    // Leaving the app (other than into PiP) while an episode has ended calls its countdown off for good: nothing is
    // started unseen, and nothing starts by itself seconds after Kleer is opened again, which may be the next evening.
    // The card is still there with Next episode in focus. This is the lifecycle's own callback, not a value read
    // during composition: Compose does not recompose a stopped activity, so a countdown that waited for composition
    // to tell it never heard, ran out behind the TV's home screen and asked for the next episode.
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, controller) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            val now = controller.state.value
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP && now.phase == PlaybackPhase.ENDED &&
                hostActivity?.isChangingConfigurations != true) nextCancelledFor = now.sourceGeneration
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // A short clip that ended is not a finished episode: nothing follows it by itself.
    val autoNext = !state.sleepExpired && !state.shortSource && nextEpisodeLabel != null && state.phase == PlaybackPhase.ENDED &&
        nextCancelledFor != state.sourceGeneration && !touchExploration && sleepRemaining == null && !stillWatching
    val latestNext by rememberUpdatedState(onNextEpisode)
    LaunchedEffect(autoNext, state.sourceGeneration) {
        nextCountdown = null
        if (!autoNext) return@LaunchedEffect
        val ending = state.sourceGeneration
        for (remaining in NEXT_EPISODE_COUNTDOWN_S downTo 1) {
            nextCountdown = remaining
            delay(1_000)
            // Called off while this screen was not being recomposed (see above): stop here, not at the next frame.
            if (nextCancelledFor == ending) { nextCountdown = null; return@LaunchedEffect }
        }
        nextCountdown = null
        controller.unattendedAutoplays++
        latestNext()
    }
    // Skip intro / Skip recap: where this episode's opening and recap are, from the community databases. One state for
    // the screen's life (not keyed), so the derived values below always read the current answer.
    val skips = remember { mutableStateOf(SkipSegments.NONE) }
    val skipsWanted = state.preferences.skipIntros != IntroSkipMode.OFF && skipLookup != null && !state.live
    val latestFindSkips by rememberUpdatedState(findSkips)
    LaunchedEffect(skipLookup, state.sourceGeneration, skipsWanted) {
        skips.value = SkipSegments.NONE
        val key = skipLookup?.takeIf { skipsWanted } ?: return@LaunchedEffect
        // The length tells the databases which release this is; it is known moments after the source opens.
        var waited = 0
        while (controller.state.value.knownDuration() == null && waited < 5_000) { delay(250); waited += 250 }
        skips.value = latestFindSkips(key, controller.state.value.knownDuration())
    }
    val autoSkipping by rememberUpdatedState(state.preferences.skipIntros == IntroSkipMode.AUTOMATIC)
    val currentAutoSkipper = remember(skipLookup) { AutoSkipper() }
    val autoSkipper by rememberUpdatedState(currentAutoSkipper)
    // The part being played now, if it can be skipped. Derived, so the ticking position only reaches the screen when
    // the answer changes (into a segment, out of it).
    val skipNow by remember { derivedStateOf {
        val now = ticking.value
        if (!now.canSkipSegment()) null
        else skips.value.at(input.previewMs ?: now.positionMs)
            // Skipping by themselves: no button for a part that is about to be jumped past (AutoSkip.kt).
            ?.takeIf { !autoSkipping || autoSkipper.offersButton(it) }
    } }
    // Back puts the floating button away for that segment; it is still offered in the controls.
    var skipDismissed by remember { mutableStateOf<SkipSegment?>(null) }
    val skipFocus = remember { FocusRequester() }
    // Whether the strip's Skip button held focus last we heard; read once the button has gone (not state: no recomposition).
    val skipHeldFocus = remember { booleanArrayOf(false) }
    // During the credits, offer the next episode without waiting for the very last frame.
    var creditsDismissedFor by remember { mutableLongStateOf(-1L) }
    val hasNextEpisode by rememberUpdatedState(nextEpisodeLabel != null)
    // Derived, so the ticking position only reaches the screen when the answer changes.
    val creditsNext by remember { derivedStateOf {
        val now = ticking.value
        val length = now.knownDuration()
        val at = input.previewMs ?: now.positionMs
        // Where the databases say the credits begin, when they do; otherwise the last half minute or so.
        val creditsStart = skips.value.creditsStartMs
        hasNextEpisode && !now.live && !now.shortSource && length != null && creditsDismissedFor != now.sourceGeneration &&
            now.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING) &&
            (length - at <= maxOf(30_000L, length / 40) || creditsStart != null && at >= creditsStart) && length > 5 * 60_000L
    } }
    val creditsFocus = remember { FocusRequester() }
    // Television: Back puts the Next episode chip away (the remote has no other way). A phone's Back leaves the player
    // at once, as everywhere else in it (issue #65).
    BackHandler(television && creditsNext && !controlsVisible && !pictureInPicture && selector == null) { creditsDismissedFor = state.sourceGeneration }
    /** Jump past [segment]; playback carries on from where it ends. */
    fun skip(segment: SkipSegment): Boolean {
        if (!controller.state.value.canSkipSegment()) return false
        skipDismissed = segment
        autoSkipper.skipped(segment)
        controller.seekTo(segment.endMs)
        return true
    }
    /**
     * The viewer chose to watch from [positionMs] (a chapter): an intro or recap there, or starting a moment later, is
     * theirs, with the Skip button instead of a jump ([AutoSkipper.choseToWatch]). The Chapters list calls this before seeking.
     */
    fun watchFrom(positionMs: Long) {
        autoSkipper.choseToWatch(positionMs, skips.value)
        controller.seekTo(positionMs)
    }
    var skippedNote by remember { mutableStateOf<SkipNote?>(null) }
    AutoSkipEffect(autoSkipping, autoSkipper, ticking, { skips.value }, { input.previewMs != null }) { segment ->
        if (skip(segment)) skippedNote = SkipNote(segment.kind)
    }
    LaunchedEffect(skippedNote) { if (skippedNote != null) { delay(AutoSkipper.NOTE_MS); skippedNote = null } }
    // The floating Skip button: over the picture while the part plays, until it is used or put away with Back. On a
    // television it is OK's job while it shows (as on other streaming apps); with the controls up it moves into them.
    val skipFloating = started && skipNow != null && skipNow != skipDismissed && !controlsLocked && !pictureInPicture && selector == null &&
        (!television || !controlsVisible)
    BackHandler(television && skipFloating && !creditsNext) { skipDismissed = skipNow }
    BackHandler(television && previewing && selector == null) { input.cancel() }
    // The strip's Skip button. When the part is over it leaves, but if it has focus the timeline takes focus first:
    // removed while focused, the button would hand focus to whatever sits next to it.
    var stripSkip by remember { mutableStateOf<SkipSegment?>(null) }
    LaunchedEffect(skipNow) {
        val now = skipNow
        if (now != null) { stripSkip = now; return@LaunchedEffect }
        if (skipHeldFocus[0]) runCatching { seekFocus.requestFocus() }
        stripSkip = null
        // Out of the part: going back into it (a rewind) offers the button again.
        skipDismissed = null
    }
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
        val before = controller.state.value.positionMs
        pulse()
        input.seekStep(forward)
        val delta = controller.state.value.positionMs - before
        val previous = seekFeedback?.first ?: 0L
        val total = if (forward == (previous > 0)) previous + delta else delta
        seekFeedback = total to SystemClock.uptimeMillis()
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
                if (event.type == KeyEventType.KeyDown) {
                    focusSeekOnReveal = true
                    if (!controlsVisible) quietReveal = television
                    controlsVisible = true
                }
            }
            true
        }
        Key.DirectionUp, Key.DirectionDown, Key.Menu, Key.Info -> {
            if (event.type == KeyEventType.KeyDown) showControls()
            true
        }
        else -> false
    }
    /** OK on a television remote is the play/pause key. */
    fun remotePlayPause() {
        val current = controller.state.value
        if (current.phase !in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)) return
        if (current.playWhenReady) controller.pause() else { controller.resume(); resumedByRemote = true }
    }
    /**
     * Play/pause by touch: the button in the middle of the picture, or a tap on the middle itself while the controls are
     * hidden. Either way the controls are (or come) up, so the button shows what happened; after Play they leave soon.
     */
    fun touchPlayPause() {
        pulse()
        val current = controller.state.value
        showControls()
        if (current.phase !in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)) return
        if (current.playWhenReady) controller.pause() else { controller.resume(); resumedByTouch = true }
        touchToggles++
    }
    val playbackDetails = androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    CompositionLocalProvider(LocalTelevision provides television, LocalPlaybackDetails provides playbackDetails) {
        BoxWithConstraints(modifier.fillMaxSize().background(Color.Black)
            .onGloballyPositioned { input.overlayOrigin = it.positionInRoot() }
            .onPreviewKeyEvent { event ->
                lastInteraction = SystemClock.uptimeMillis()
                controller.unattendedAutoplays = 0
                val code = event.nativeKeyEvent.keyCode
                if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) resumedByRemote = false
                when {
                    pictureInPicture || selector != null -> false
                    television && input.previewMs != null && event.key in setOf(Key.DirectionCenter, Key.Enter, Key.NumPadEnter) -> {
                        if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) input.confirm()
                        true
                    }
                    television && code == KeyEvent.KEYCODE_MENU && active && !controlsLocked -> {
                        if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) open(PlayerSelector.SETTINGS)
                        true
                    }
                    // The remote's CC key toggles subtitles without opening a menu.
                    code == KeyEvent.KEYCODE_CAPTIONS && active -> {
                        if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) { controller.toggleCaptions(); showControls() }
                        true
                    }
                    // The remote's Next key starts the next episode when there is one.
                    code == KeyEvent.KEYCODE_MEDIA_NEXT && nextEpisodeLabel != null && active -> {
                        if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) onNextEpisode()
                        true
                    }
                    // (KeyEvent.isMediaSessionKey is API 31+; minSdk is 28.)
                    code in playerMediaKeys -> {
                        // Act once per press; consume the release too so the system does not act again.
                        // One action per press: held ⏩/⏪ must not flood seeks (the seek bar handles holds itself).
                        if (event.type != KeyEventType.KeyDown) !(input.focused && code in setOf(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND))
                        else if (event.nativeKeyEvent.repeatCount > 0) !(input.focused && code in setOf(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND))
                        else mediaKey(code).also { handled ->
                            // ⏩/⏪ from a hidden overlay bring up the timeline alone, like Left/Right do.
                            if (handled && code !in playPauseKeys && !controlsVisible) { quietReveal = television; controlsVisible = true }
                            else if (handled && code in playPauseKeys) showControls()
                        }
                    }
                    else -> false
                }
            }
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
                        if (event.changes.any { it.pressed }) { lastInteraction = SystemClock.uptimeMillis(); controller.unattendedAutoplays = 0 }
                        // A new touch ends the quick leave that follows a tapped Play (the tap itself sets it on release).
                        if (event.changes.any { it.pressed && !it.previousPressed }) resumedByTouch = false
                    }
                }
            }) {
            val motion = LocalMotion.current
            val rise = with(androidx.compose.ui.platform.LocalDensity.current) { if (motion.reduced) 0 else 12.dp.roundToPx() }
            val panelTravel = with(androidx.compose.ui.platform.LocalDensity.current) { if (motion.reduced) 0 else 28.dp.roundToPx() }
            val gutter = playerGutter()
            // Phone landscape and other short, wide windows (PhoneShell's compactHeight rule). TV keeps its 10-foot layout.
            val compact = !television && maxHeight < 480.dp && maxWidth > 540.dp
            SideEffect { compactControls = compact }
            // The subtitle timing strip is not a panel: it leaves the picture clear.
            val panelOpen = selector != null && !syncOpen
            // Touch screens have the transport in the middle of the picture: rewind, play/pause, forward. Its discs are
            // spaced widely, and the space between the seek discs is one target: a tap there is play/pause whether or
            // not the controls are showing, so "tap the middle" never needs a second, more careful tap.
            val centerTransport = !television && !pictureInPicture && !syncOpen && !controlsLocked && active && !preparing &&
                state.failure == null
            // A menu has the screen to itself: the transport steps back, as the television's strip does.
            val centerShown = centerTransport && controlsVisible && !panelOpen && !previewing
            val roomy = !compact && minOf(maxWidth, maxHeight) >= 600.dp
            val centerMain = if (roomy) 84.dp else if (compact) 64.dp else 72.dp
            val centerSide = if (roomy) 60.dp else if (compact) 48.dp else 52.dp
            val centerGap = if (maxWidth < 480.dp) 40.dp else if (roomy) 76.dp else 64.dp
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
            // Preparing layer: backdrop, title and status until playback has begun ([started]), then a crossfade to video.
            // Screen readers hear changes of this status, so the peers/speed counter (every second) is left out for them.
            val status = preparingStatus(state.phase, state.sourceStatus)?.let { base ->
                if (state.recovery != null) state.recoveryStatus() ?: base
                else if (state.reconnecting || swarmEmpty) state.busyStatus(swarmEmpty, includeSwarm = !touchExploration) ?: base
                else if (touchExploration) base else state.swarmSummary()?.let { "$base · $it" } ?: base
            }
            val heldStatus = rememberHeld(status)
            // A parked video (its player was let go while the app was out of sight) has no picture to show: the title's
            // artwork stands in behind the paused controls instead of a black screen.
            AnimatedVisibility((!started || state.parked) && !controlsLocked, Modifier.fillMaxSize(),
                enter = fadeIn(motion.tween(Motion.Medium)), exit = fadeOut(motion.tween(Motion.XLong, easing = Motion.Linear))) {
                PlayerPreparingLayer(backdrop, logo, headline.first, headline.second.takeIf { !state.parked },
                    if (state.parked) null else if (isExiting()) heldStatus else status, onChooseSource, cancelFocus,
                    interactive = !panelOpen && !isExiting(), pictureInPicture = pictureInPicture,
                    modifier = Modifier.inert(isExiting()), aboveControls = state.parked,
                    titled = active && state.failure == null)
            }
            // Mid-playback rebuffering keeps the quiet chip; the first start belongs to the preparing layer.
            val busyText = if (state.failure != null || !started) null
                else state.busyStatus(swarmEmpty, includeSwarm = !touchExploration)?.let { if (it == "Starting playback…") "Loading…" else it }
            val heldBusy = rememberHeld(busyText)
            // With the transport in the middle, the chip sits just above it instead of on it.
            val chipLift by androidx.compose.animation.core.animateDpAsState(
                if (centerShown) -(centerMain / 2 + 46.dp) else 0.dp, motion.tween(Motion.Medium), label = "busy chip")
            if (!pictureInPicture) AnimatedVisibility(busyText != null && !controlsLocked, Modifier.align(Alignment.Center).offset(y = chipLift),
                enter = fadeIn(motion.tween(Motion.Medium, easing = Motion.Decelerate)) +
                    scaleIn(motion.tween(Motion.Medium, easing = Motion.Decelerate), initialScale = .94f),
                exit = fadeOut(motion.tween(Motion.Short, easing = Motion.Linear))) {
                heldBusy?.let { PlayerBusyChip(it) }
            }

            val heldFeedback = rememberHeld(seekFeedback)
            AnimatedVisibility(seekFeedback != null && !pictureInPicture,
                Modifier.align(if ((heldFeedback?.first ?: 0L) >= 0) Alignment.CenterEnd else Alignment.CenterStart),
                enter = fadeIn(motion.tween(85)), exit = fadeOut(motion.tween(125))) {
                CinemaText(secondsWords((heldFeedback?.first ?: 0L) / 1000, signed = true),
                    Modifier.padding(horizontal = 48.dp)
                        // A narrow screen has the seek discs under these words: they go just above the transport's line.
                        .offset(y = if (centerTransport && maxWidth < 600.dp) -(centerMain / 2 + 40.dp) else 0.dp)
                        .clip(CinemaShapes.Pill).background(Color.Black.copy(alpha = .55f)).padding(horizontal = 16.dp, vertical = 8.dp)
                        .clearAndSetSemantics {}, style = CinemaStyle.LabelL, tabular = true)
            }
            // Another source was started in place of one that failed: say so once the picture is back, briefly.
            var switchesNoted by remember { mutableIntStateOf(0) }
            var switchNotice by remember { mutableStateOf(false) }
            LaunchedEffect(state.sourceSwitches, started) {
                if (state.sourceSwitches == 0) switchesNoted = 0
                else if (started && state.sourceSwitches > switchesNoted) {
                    switchesNoted = state.sourceSwitches
                    switchNotice = true
                    delay(8_000)
                    switchNotice = false
                }
            }
            if (!pictureInPicture) AnimatedVisibility(switchNotice && active && !controlsLocked,
                Modifier.align(Alignment.TopCenter).padding(top = if (television) 36.dp else 84.dp),
                enter = fadeIn(motion.tween(Motion.Medium)), exit = fadeOut(motion.tween(Motion.Long))) {
                CinemaText("That source didn't work, so this is another one.", Modifier.clip(CinemaShapes.Pill)
                    .background(Color.Black.copy(alpha = .6f)).padding(horizontal = 16.dp, vertical = 8.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite }, style = CinemaStyle.LabelL)
            }
            if (lockHint && controlsLocked && !pictureInPicture) {
                CinemaText("Controls locked · tap Unlock controls", Modifier.align(Alignment.Center)
                    .clip(CinemaShapes.Pill).background(Color.Black.copy(alpha = .6f)).padding(horizontal = 16.dp, vertical = 8.dp),
                    style = CinemaStyle.LabelL)
            }
            if (selector == PlayerSelector.SOUND_SYNC && !pictureInPicture)
                SoundTimingStrip(controller, state, gutter, { closeAll() }, Modifier.align(Alignment.TopCenter))
            if (selector == PlayerSelector.SYNC && !pictureInPicture) {
                // Non-modal: the subtitles being adjusted stay visible below the strip.
                val syncFocus = remember { FocusRequester() }
                LaunchedEffect(Unit) { try { syncFocus.requestFocus() } catch (_: IllegalStateException) {} }
                Column(Modifier.align(Alignment.TopCenter).fillMaxWidth()
                    .background(Color.Black.copy(alpha = .78f)).padding(horizontal = gutter, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    CinemaText("Subtitle timing · ${subtitleDelayLabel(state.subtitleDelayMs)}",
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = CinemaStyle.TitleS)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        PlayerPill("−1s", null, { timeSubtitles(-1_000) })
                        PlayerPill("−0.25s", null, { timeSubtitles(-250) }, Modifier.focusRequester(syncFocus))
                        PlayerPill("+0.25s", null, { timeSubtitles(250) })
                        PlayerPill("+1s", null, { timeSubtitles(1_000) })
                        PlayerPill("Reset timing", null, { timeSubtitles(null) }, enabled = state.subtitleDelayMs != 0L)
                        PlayerPill("Done", null, { closeAll() }, primary = true)
                    }
                    CinemaText("Choose + when subtitles appear too early, − when they appear too late.",
                        style = CinemaStyle.BodyS, color = CinemaColors.TextSecondary)
                }
            }
            if (playbackDetails.value && !pictureInPicture) {
                // Polled once a second while shown; not focusable and not part of the controls.
                val rows by androidx.compose.runtime.produceState(emptyList<Pair<String, String>>(), state.sourceGeneration) {
                    while (true) { value = controller.diagnostics(); delay(1_000) }
                }
                if (rows.isNotEmpty()) Column(Modifier.align(Alignment.TopStart).padding(start = 48.dp, top = 72.dp)
                    .background(Color.Black.copy(alpha = .7f)).padding(horizontal = 12.dp, vertical = 8.dp)) {
                    rows.forEach { (name, value) ->
                        CinemaText("$name: $value", style = CinemaStyle.BodyM, color = CinemaColors.TextSecondary)
                    }
                }
            }
            if (pictureInPicture) {
                // The system owns PiP controls; only a small status keeps a stalled/failed window explicable.
                when {
                    // Until playback has begun the preparing layer already shows its own spinner.
                    started && state.busyStatus(swarmEmpty) != null -> CircularProgressIndicator(
                        Modifier.align(Alignment.Center).size(28.dp), color = CinemaColors.Accent, strokeWidth = 3.dp,
                        trackColor = CinemaColors.ProgressTrack)
                    state.phase == PlaybackPhase.FAILED -> CinemaText("Playback stopped", Modifier.align(Alignment.Center)
                        .background(Color.Black.copy(alpha = .6f)).padding(6.dp), style = CinemaStyle.LabelL)
                }
            } else if (syncOpen) {
                // The timing strip replaces the controls while open.
            } else if (controlsLocked) {
                Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, null) {})
                PlayerPill("Unlock controls", Icons.Default.Lock, { controlsLocked = false; showControls() },
                    Modifier.align(Alignment.TopEnd).padding(16.dp))
            } else {
                // Always-composed reveal target: it owns focus exactly while the controls are hidden.
                // No indication: a focus or press highlight over the video is what used to turn the black grey.
                // It also keeps focus until the overlay's own control takes it. Giving focus up the moment the overlay
                // is asked for leaves the window with no focused view for a frame or two, and a key that arrives in
                // that gap (the release of a quick Left/Right tap, a second press) never reaches the player.
                Box(Modifier.fillMaxSize().focusRequester(revealFocus)
                    .onFocusChanged { revealFocused = it.isFocused }
                    .focusProperties { canFocus = !controlsVisible || revealFocused }
                    // Hidden overlay: D-pad keys bring it back; Left/Right also start a seek (the bar takes the key over).
                    .onPreviewKeyEvent { event ->
                        // Still focused for a frame or two after a seek key brought the overlay up: a quick tap is
                        // released inside that gap, and the release must reach the press it ends, or the seek is
                        // previewed and then dropped.
                        if (controlsVisible) (event.key == Key.DirectionLeft || event.key == Key.DirectionRight) &&
                            input.adoptKeyPress(event.nativeKeyEvent)
                        // During the credits, Down reaches the Next episode chip (it never takes focus by itself),
                        // and OK presses it, like Skip intro (issue #46, Robert's choice).
                        else if (television && creditsNext && event.key == Key.DirectionDown) {
                            if (event.type == KeyEventType.KeyDown) runCatching { creditsFocus.requestFocus() }
                            true
                        }
                        else if (television && creditsNext && event.key in setOf(Key.DirectionCenter, Key.Enter, Key.NumPadEnter)) {
                            if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) onNextEpisode()
                            true
                        }
                        else if (hiddenControlsKey(event)) true
                        // While Skip intro shows over the picture, OK presses it.
                        else if (television && skipFloating && event.key in setOf(Key.DirectionCenter, Key.Enter, Key.NumPadEnter)) {
                            if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) skipNow?.let(::skip)
                            true
                        }
                        else if (event.type == KeyEventType.KeyDown && event.key in setOf(Key.DirectionCenter, Key.Enter, Key.NumPadEnter)) {
                            // Most TV remotes have no play/pause key: OK is that key, and the overlay comes up with
                            // the timeline focused, where OK is play/pause too, so a second OK undoes the first.
                            if (television && event.nativeKeyEvent.repeatCount == 0) remotePlayPause()
                            showControls(); true
                        } else false
                    }
                    .then(if (television) Modifier.clickable(remember { MutableInteractionSource() }, null, enabled = !controlsVisible,
                        role = Role.Button, onClickLabel = "Show controls") { showControls() }
                    // Tap shows controls; double-tap on the left/right half seeks one step.
                    else if (preparing) Modifier else swipe.pointerInput(controlsVisible, state.sourceGeneration) {
                        if (!controlsVisible) detectTapGestures(onPress = { endBoost() }, onLongPress = { startBoost() }, onTap = { showControls() },
                            onDoubleTap = { doubleTapSeek(it.x, size.width) })
                    }.focusable())
                    .semantics {
                        if (!controlsVisible) {
                            contentDescription = "Show controls"
                            role = Role.Button
                            onClick(label = "Show controls") { showControls(); true }
                        }
                    })
                LaunchedEffect(controlsVisible) { if (!controlsVisible) runCatching { revealFocus.requestFocus() } }
                // Land on the primary control whenever the overlay appears or the screen changes kind.
                LaunchedEffect(controlsVisible, active, state.phase == PlaybackPhase.ENDED, preparing) {
                    if (controlsVisible && selector == null) {
                        if (focusSeekOnReveal) {
                            focusSeekOnReveal = false
                            try { seekFocus.requestFocus() } catch (_: IllegalStateException) { runCatching { sourceFocus.requestFocus() } }
                        } else if (restoreFocus == null) {
                            // The controls only join the screen once the picture is there, so their Play button may still
                            // be a frame or two away. Focus must not be left to fall on the Back arrow meanwhile.
                            // Television: the timeline is the primary control while a video is on. The ended and
                            // failed cards keep their own first button.
                            val target = if (preparing) cancelFocus else if (television && active && state.failure == null) seekFocus
                                else sourceFocus
                            var tries = 0
                            while (tries++ < 12 && runCatching { target.requestFocus() }.isFailure) withFrameNanos { }
                        }
                    }
                }
                // Touch: tapping the picture hides the controls; double-tap still seeks.
                if (!television && !preparing && controlsVisible) Box(Modifier.fillMaxSize().then(swipe).pointerInput(active, state.sourceGeneration) {
                    detectTapGestures(onPress = { endBoost() }, onLongPress = { startBoost() }, onTap = { if (active && selector == null) controlsVisible = false },
                        onDoubleTap = { doubleTapSeek(it.x, size.width) })
                })
                // The middle of the picture is play/pause, controls showing or not. It acts on the tap itself: there is
                // no double-tap here to wait for, so the pause is immediate. It stops short of the seek discs.
                if (centerTransport) Box(Modifier.align(Alignment.Center)
                    .size(width = centerMain + (centerGap - 8.dp) * 2, height = centerMain * 3)
                    .then(swipe).pointerInput(state.sourceGeneration) { detectTapGestures(onPress = { endBoost() }, onLongPress = { startBoost() }, onTap = { touchPlayPause() }) })

                val enter = fadeIn(motion.tween(180, easing = Motion.Decelerate))
                val exit = fadeOut(motion.tween(130, easing = Motion.Linear))
                // A television has no top bar: the remote's Back hides the overlay and then leaves, and the title sits
                // in the strip at the bottom.
                AnimatedVisibility(controlsVisible && !television, Modifier.align(Alignment.TopCenter),
                    enter = enter + slideInVertically(motion.tween(180, easing = Motion.Decelerate)) { -rise },
                    exit = exit + slideOutVertically(motion.tween(130, easing = Motion.Accelerate)) { -rise }) {
                    PlayerTopBar(headline.first, headline.second,
                        sleepRemaining?.let { "Sleep in ${sleepLeft(it)}" }, onBack = ::leave,
                        onPictureInPicture = onPictureInPicture?.takeIf { active && state.phase != PlaybackPhase.RESOLVING }
                            ?.let { pip -> { closeAll(false); pip() } },
                        onHide = { controlsVisible = false },
                        modifier = Modifier.focusProperties { canFocus = !panelOpen }.inert(isExiting()),
                        // Compact: no title band while playing; Back, Hide controls and the rest stay.
                        showTitle = started && (!compact || !state.playWhenReady ||
                            state.phase !in setOf(PlaybackPhase.PLAYING, PlaybackPhase.BUFFERING)),
                        rotateLabel = if (landscape) "Rotate to portrait" else "Rotate to landscape",
                        onRotate = if (rotatable) { { landscapeOverride = !landscape } } else null)
                }

                AnimatedVisibility(centerShown, Modifier.align(Alignment.Center),
                    enter = enter + scaleIn(motion.tween(180, easing = Motion.Decelerate), initialScale = if (motion.reduced) 1f else .96f),
                    exit = exit + scaleOut(motion.tween(130, easing = Motion.Accelerate), targetScale = if (motion.reduced) 1f else .97f)) {
                    PlayerCenterTransport(state.playWhenReady, state.preferences.seekStepMs / 1000, state.canSeekRelative(),
                        touchToggles, onToggle = ::touchPlayPause, onRewind = { input.seekStep(false) },
                        onForward = { input.seekStep(true) },
                        modifier = Modifier.focusProperties { canFocus = !panelOpen }.inert(isExiting()),
                        playModifier = Modifier.focusRequester(sourceFocus), main = centerMain, side = centerSide, gap = centerGap)
                }

                // Failure, stopped and ended states: a bounded card centered between the top bar and the bottom edge.
                val failureMessage = state.failureText()
                val compactHeight = maxHeight < 480.dp
                AnimatedVisibility(controlsVisible && (!active || failureMessage != null),
                    Modifier.fillMaxSize().padding(top = 72.dp, bottom = 16.dp, start = gutter, end = gutter),
                    enter = enter + scaleIn(motion.tween(Motion.Medium, easing = Motion.Decelerate), initialScale = .96f), exit = exit) {
                    val live = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    PlayerCenterCard(Modifier.focusProperties { canFocus = !panelOpen }.inert(isExiting()), compact = compactHeight) {
                        when {
                            failureMessage != null -> {
                                val canRetry = state.phase == PlaybackPhase.FAILED && state.failure?.retryable == true
                                val refreshable = onRefreshSources != null && state.phase == PlaybackPhase.FAILED &&
                                    state.failure in setOf(PlaybackFailure.EXPIRED, PlaybackFailure.NOT_MEDIA, PlaybackFailure.HOST_NOT_FOUND)
                                Icon(Icons.Default.Warning, null, Modifier.size(32.dp), tint = CinemaColors.Warning)
                                CinemaText(failureMessage, live, style = CinemaStyle.TitleM, textAlign = TextAlign.Center)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    val size = if (compactHeight) ButtonSize.Compact else ButtonSize.Regular
                                    if (refreshable) PlayerPill("Refresh sources", Icons.Default.Refresh, { onRefreshSources?.invoke() },
                                        Modifier.focusRequester(sourceFocus), primary = true, size = size)
                                    if (canRetry) PlayerPill("Try again", KleerIcons.Replay, { controller.retry() },
                                        if (refreshable) Modifier else Modifier.focusRequester(sourceFocus), primary = !refreshable,
                                        quiet = refreshable, size = size)
                                    PlayerPill("Choose another source", KleerIcons.VideoLibrary, onChooseSource,
                                        if (canRetry || refreshable) Modifier else Modifier.focusRequester(sourceFocus),
                                        primary = !canRetry && !refreshable, quiet = canRetry || refreshable, size = size)
                                }
                            }
                            state.phase == PlaybackPhase.ENDED -> {
                                // With an episode to follow, the card leads with it; "Playback ended" above it read as a
                                // second heading (issue #48).
                                val upNext = nextEpisodeLabel != null && !state.shortSource
                                if (!upNext) CinemaText("Playback ended", live, style = if (compactHeight) CinemaStyle.TitleM else CinemaStyle.TitleL,
                                    textAlign = TextAlign.Center)
                                // The bottom controls, where warnings normally show, are hidden behind this card.
                                if (state.shortSource) CinemaText(PlaybackWarning(PlaybackWarningKind.SHORT_SOURCE).message,
                                    style = CinemaStyle.BodyS, color = CinemaColors.Warning, textAlign = TextAlign.Center)
                                else if (nextEpisodeLabel != null) {
                                    UpNextCard(nextEpisodeLabel, live, compact = compactHeight)
                                    val note = when {
                                        stillWatching -> "Still watching? Choose Next episode to continue."
                                        sleepRemaining != null -> "The sleep timer is on, so the next episode won't start by itself."
                                        state.sleepExpired -> "The sleep timer ended, so the next episode won't start by itself."
                                        else -> null
                                    }
                                    note?.let { CinemaText(it, style = CinemaStyle.BodyS, color = CinemaColors.TextSecondary,
                                        textAlign = TextAlign.Center) }
                                    nextCountdown?.let { seconds ->
                                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                            CinemaText("Playing in ${secondsWords(seconds.toLong())}", style = CinemaStyle.LabelL, tabular = true)
                                            // The pill goes away with its own press: focus moves to the main button first, or a remote
                                            // was left with nothing in focus and a dead D-pad. A real secondary button, not
                                            // quiet text (issue #48).
                                            PlayerPill("Cancel autoplay", Icons.Default.Close, {
                                                runCatching { sourceFocus.requestFocus() }
                                                nextCancelledFor = controller.state.value.sourceGeneration
                                            }, size = ButtonSize.Compact)
                                        }
                                    }
                                }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    val size = if (compactHeight) ButtonSize.Compact else ButtonSize.Regular
                                    if (state.shortSource) {
                                        PlayerPill("Choose another source", KleerIcons.VideoLibrary, onChooseSource,
                                            Modifier.focusRequester(sourceFocus), primary = true, size = size)
                                        PlayerPill("Replay from beginning", KleerIcons.Replay, { controller.replay() }, size = size)
                                    } else if (nextEpisodeLabel != null) {
                                        PlayerPill("Next episode", KleerIcons.SkipNext, onNextEpisode,
                                            Modifier.focusRequester(sourceFocus), primary = true, size = size)
                                        PlayerPill("Replay from beginning", KleerIcons.Replay, { controller.replay() }, size = size)
                                    } else PlayerPill("Replay from beginning", KleerIcons.Replay, { controller.replay() },
                                        Modifier.focusRequester(sourceFocus), primary = true, size = size)
                                    // Another episode altogether: the picker, with the countdown to the next one called off.
                                    if (seasons.isNotEmpty() && !state.shortSource) PlayerPill("Episodes", KleerIcons.Episodes, {
                                        nextCancelledFor = controller.state.value.sourceGeneration
                                        open(PlayerSelector.EPISODES)
                                    }, Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.EPISODES)), size = size)
                                    if (!state.shortSource) PlayerPill("Choose another source", KleerIcons.VideoLibrary, onChooseSource, quiet = true, size = size)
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

                // The scrubber and buttons give way to the ended/failed card instead of competing with it, and to the
                // preparing layer: its status and Cancel sat on top of the seek bar and the transport buttons.
                AnimatedVisibility(controlsVisible && active && !preparing, Modifier.align(Alignment.BottomCenter),
                    enter = enter + slideInVertically(motion.tween(180, easing = Motion.Decelerate)) { rise },
                    exit = exit + slideOutVertically(motion.tween(130, easing = Motion.Accelerate)) { rise }) {
                    val narrow = maxWidth < 760.dp
                    // A phone held upright fits Audio & subtitles and Playback settings on one line at the smaller size.
                    val pillSize = if (compact || maxWidth < 480.dp) ButtonSize.Compact else ButtonSize.Regular
                    val behindLive = state.live && (state.liveOffsetMs ?: 0) > BEHIND_LIVE_MS
                    val liveLabel = if (!state.live) null
                        else if (behindLive) "LIVE · ${formatPlaybackTime(state.liveOffsetMs)} behind" else "LIVE"
                    val resumeOffer = state.startedFromMs > 0 && resumeDismissedFor != state.sourceGeneration && !state.live &&
                        !state.parked && state.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)
                    if (television) {
                        // Subtitles clear the strip's content, not the top of its fade.
                        val fadePx = with(androidx.compose.ui.platform.LocalDensity.current) { 24.dp.roundToPx() }
                        val sleepNote = sleepRemaining?.let { "Sleep in ${sleepLeft(it)}" }
                        // A menu has the screen to itself: the strip steps back rather than being cut off by the sheet.
                        val stripAlpha by androidx.compose.animation.core.animateFloatAsState(if (panelOpen) 0f else 1f,
                            motion.tween(Motion.Short), label = "strip")
                        TvPlayerBar(headline.first, listOfNotNull(headline.second, sleepNote).joinToString(" · ").ifBlank { null },
                            quiet = quietReveal, paused = !state.playWhenReady, elapsed = { liveLabel ?: elapsedLabel() },
                            trailing = { if (liveLabel != null) "" else trailingLabel() }, previewing = previewing,
                            modifier = Modifier.onSizeChanged { controlsHeightPx = (it.height - fadePx).coerceAtLeast(0) }
                                .graphicsLayer { alpha = stripAlpha }
                                .focusProperties { canFocus = !panelOpen }.inert(isExiting())
                                .onFocusChanged { bottomFocus[0] = it.hasFocus },
                            notes = {
                                state.warnings.forEach { warning ->
                                    CinemaText(warning.message, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                        style = CinemaStyle.BodyS, color = CinemaColors.Warning)
                                }
                                if (state.failure == null && state.busyStatus() == null)
                                    state.swarmSummary()?.let { CinemaText(it, style = CinemaStyle.BodyS, color = CinemaColors.TextTertiary) }
                            },
                            actions = { named ->
                                // Every action is one move from the timeline: Up lands on Audio & subtitles, in the middle.
                                Row(Modifier.focusProperties { down = seekFocus }, horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    stripSkip?.let { segment ->
                                        PlayerPill(segment.label, KleerIcons.FastForward, {
                                            skip(segment)
                                            runCatching { seekFocus.requestFocus() }
                                        }, Modifier.focusRequester(skipFocus).onFocusChanged { skipHeldFocus[0] = it.isFocused },
                                            primary = true, size = ButtonSize.Compact, enabled = state.canSeekRelative())
                                    }
                                    if (resumeOffer) PlayerPill("Start over", null, {
                                        resumeDismissedFor = controller.state.value.sourceGeneration
                                        controller.seekTo(0)
                                        runCatching { seekFocus.requestFocus() }
                                    }, named("Resumed from ${formatPlaybackTime(state.startedFromMs)}"), enabled = state.canSeekRelative(),
                                        size = ButtonSize.Compact)
                                    if (behindLive) PlayerPill("Go live", null, { controller.seekToLiveEdge() }, size = ButtonSize.Compact)
                                    if (started && state.phase == PlaybackPhase.BUFFERING)
                                        PlayerPill("Cancel", Icons.Default.Close, onChooseSource, quiet = true, size = ButtonSize.Compact)
                                    if (seasons.isNotEmpty()) PlayerIconButton(KleerIcons.Episodes, "Episodes", { open(PlayerSelector.EPISODES) },
                                        Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.EPISODES)).then(named("Episodes")),
                                        size = 40.dp, iconSize = 20.dp)
                                    if (nextEpisodeLabel != null && state.phase != PlaybackPhase.ENDED)
                                        PlayerIconButton(KleerIcons.SkipNext, "Next episode", onNextEpisode,
                                            named("Next episode · $nextEpisodeLabel"), size = 40.dp, iconSize = 20.dp)
                                    if (state.chapters.isNotEmpty()) PlayerIconButton(ChapterIcon, CHAPTERS,
                                        { open(PlayerSelector.CHAPTERS) }, Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.CHAPTERS))
                                            .then(named(CHAPTERS)), size = 40.dp, iconSize = 20.dp, enabled = state.canSeekRelative())
                                    PlayerIconButton(KleerIcons.Subtitles, "Audio & subtitles", { open(PlayerSelector.TRACKS) },
                                        Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.TRACKS)).then(named("Audio & subtitles")),
                                        size = 40.dp, iconSize = 20.dp)
                                    PlayerIconButton(KleerIcons.Tune, "Playback settings", { open(PlayerSelector.SETTINGS) },
                                        Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.SETTINGS)).then(named("Playback settings")),
                                        size = 40.dp, iconSize = 20.dp)
                                }
                            }) { slot ->
                            SeekControl(input, ticking.value, slot.focusRequester(seekFocus)
                                .semantics { onClick(label = if (previewing) "Seek here" else if (state.playWhenReady) "Pause" else "Play") {
                                    if (previewing) input.confirm() else remotePlayPause()
                                    true
                                } }
                                .onKeyEvent { event ->
                                    val down = event.type == KeyEventType.KeyDown
                                    when (event.key) {
                                        // OK is play/pause here. The press that revealed the overlay ends on this bar;
                                        // only a new press acts.
                                        Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                                            if (down && event.nativeKeyEvent.repeatCount == 0) remotePlayPause()
                                            true
                                        }
                                        // Up: the rest of the overlay first if only the timeline is showing, then the actions.
                                        Key.DirectionUp -> {
                                            if (down && quietReveal) quietReveal = false
                                            // Skip intro, while it is offered, is what Up is most likely for.
                                            else if (down && stripSkip != null && runCatching { skipFocus.requestFocus() }.isSuccess) Unit
                                            else if (down) runCatching { launcherFocus.getValue(PlayerSelector.TRACKS).requestFocus() }
                                            true
                                        }
                                        // Nothing is below the timeline: Down puts the overlay away.
                                        Key.DirectionDown -> { if (down) controlsVisible = false; true }
                                        else -> false
                                    }
                                }, barHeight = 28.dp, slim = true)
                        }
                    } else
                    Column(Modifier.fillMaxWidth().onSizeChanged { controlsHeightPx = it.height }
                        .focusProperties { canFocus = !panelOpen }.inert(isExiting())
                        .onFocusChanged { bottomFocus[0] = it.hasFocus }
                        .background(CinemaScrims.playerBottom).heightIn(max = maxHeight * .85f)
                        .verticalScroll(rememberScrollState())
                        .padding(start = gutter, end = gutter, top = if (compact) 20.dp else 56.dp,
                            bottom = if (television) 27.dp else if (compact) 8.dp else 16.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        // Unsupported audio/video, unavailable subtitles, slow seeking: announced, and never hidden.
                        state.warnings.forEach { warning ->
                            CinemaText(warning.message, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                style = CinemaStyle.BodyS, color = CinemaColors.Warning)
                        }
                        // Peers and speed change every second: shown, but outside any announced live region.
                        // Compact keeps them in Playback settings; the busy chip shows them while loading.
                        if (!compact && state.failure == null && state.busyStatus() == null)
                            state.swarmSummary()?.let { CinemaText(it, style = CinemaStyle.BodyS, color = CinemaColors.TextTertiary) }
                        if (resumeOffer) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                CinemaText("Resumed from ${formatPlaybackTime(state.startedFromMs)}",
                                    Modifier.align(Alignment.CenterVertically), style = CinemaStyle.BodyM, color = CinemaColors.TextSecondary)
                                PlayerPill("Start over", null, {
                                    resumeDismissedFor = controller.state.value.sourceGeneration
                                    controller.seekTo(0)
                                }, enabled = state.canSeekRelative(), size = ButtonSize.Compact)
                            }
                        }
                        if (compact) {
                            // The time shares the seek bar's line (seekFocus stays attached either way).
                            val display = state.preferences.timeDisplay
                            val liveTemplate = liveLabel?.let(::zeroDigits)
                            val templates = remember(display, duration, liveTemplate, configuration) {
                                compactTimeTemplates(display, duration, liveTemplate) {
                                    val clock = DateFormat.getTimeFormat(context)
                                    listOf(10, 22).map { hour -> clock.format(java.util.Calendar.getInstance().apply {
                                        set(java.util.Calendar.HOUR_OF_DAY, hour); set(java.util.Calendar.MINUTE, 0)
                                    }.time) }
                                }
                            }
                            CompactSeekRow(liveLabel ?: compactTime(), templates, state.sourceGeneration,
                                previewing, 8.dp, 160.dp) {
                                SeekControl(input, ticking.value, Modifier.layoutId(SEEK_BAR).focusRequester(seekFocus), barHeight = 48.dp)
                            }
                        } else {
                            SeekControl(input, ticking.value, Modifier.focusRequester(seekFocus))
                            if (liveLabel != null) SeekTimes(liveLabel, "", false)
                            else SeekTimes(elapsedLabel(), trailingLabel(), previewing)
                            Spacer(Modifier.height(10.dp))
                        }
                        // The transport is in the middle of the picture. This row holds the rest: the series' own actions
                        // on the leading side, the video's on the trailing side.
                        val nextShown = nextEpisodeLabel != null && state.phase != PlaybackPhase.ENDED
                        val seriesActions = seasons.isNotEmpty() || nextShown
                        val centred = narrow && !compact
                        FlowRow(Modifier.fillMaxWidth(),
                            horizontalArrangement = when {
                                centred -> Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally)
                                seriesActions -> Arrangement.SpaceBetween
                                else -> Arrangement.End
                            },
                            verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 10.dp)) {
                            if (seriesActions) FlowRow(Modifier.align(Alignment.CenterVertically),
                                horizontalArrangement = Arrangement.spacedBy(10.dp, if (centred) Alignment.CenterHorizontally else Alignment.Start),
                                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (seasons.isNotEmpty()) PlayerPill("Episodes", KleerIcons.Episodes, { open(PlayerSelector.EPISODES) },
                                    Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.EPISODES)), size = pillSize)
                                if (nextShown) PlayerPill("Next episode", KleerIcons.SkipNext, onNextEpisode, size = pillSize)
                            }
                            FlowRow(Modifier.align(Alignment.CenterVertically),
                                horizontalArrangement = Arrangement.spacedBy(10.dp, if (centred) Alignment.CenterHorizontally else Alignment.End),
                                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (behindLive) PlayerPill("Go live", null, { controller.seekToLiveEdge() }, size = pillSize)
                                // The preparing layer owns the only Cancel until the first picture arrives.
                                if (started && state.phase == PlaybackPhase.BUFFERING)
                                    PlayerPill("Cancel", Icons.Default.Close, onChooseSource, quiet = true, size = pillSize)
                                if (!compact && state.chapters.isNotEmpty()) PlayerPill(CHAPTERS, ChapterIcon, { open(PlayerSelector.CHAPTERS) },
                                    Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.CHAPTERS)), size = pillSize, enabled = state.canSeekRelative())
                                PlayerPill("Audio & subtitles", KleerIcons.Subtitles, { open(PlayerSelector.TRACKS) },
                                    Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.TRACKS)), size = pillSize)
                                PlayerPill(if (compact) "More" else "Playback settings", KleerIcons.Tune, { open(PlayerSelector.SETTINGS) },
                                    Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.SETTINGS)), size = pillSize)
                            }
                        }
                    }
                }
            }

            // Skip intro over the picture. A television never focuses it (OK reaches it through the hidden-controls layer,
            // so focus never has to come back from a button that vanishes); a touch screen taps it, and with the controls
            // up it rises above them.
            val skipLift by androidx.compose.animation.core.animateDpAsState(
                if (!television && bottomShown && !controlsLocked) with(androidx.compose.ui.platform.LocalDensity.current) {
                    controlsHeightPx.toDp() } else 0.dp, motion.tween(Motion.Medium), label = "skip lift")
            val heldSkip = rememberHeld(skipNow?.takeIf { skipFloating && !creditsNext })
            AnimatedVisibility(skipFloating && !creditsNext && heldSkip != null,
                Modifier.align(Alignment.BottomEnd).padding(if (television) 48.dp else 20.dp).offset(y = -skipLift),
                enter = fadeIn(motion.tween(Motion.Medium, easing = Motion.Decelerate)) +
                    slideInHorizontally(motion.tween(Motion.Medium, easing = Motion.Decelerate)) { it / 3 },
                exit = fadeOut(motion.tween(Motion.Short, easing = Motion.Linear))) {
                heldSkip?.let { segment ->
                    PlayerPill(segment.label, KleerIcons.FastForward, { skip(segment) },
                        Modifier.focusProperties { canFocus = !television }.inert(isExiting()), looksFocused = television,
                        // Touch: the accent, so it reads over a bright picture; the TV draws it as the focused control.
                        primary = !television, size = if (television) ButtonSize.Regular else ButtonSize.Compact)
                }
            }

            // "Skipped intro", where the button was: words only, never focused, gone in a few seconds.
            // Hidden while the floating Skip button is up (it sits in the same place). The lift above the controls only
            // exists while a note is on screen, and is read when placing, so showing the controls recomposes nothing.
            val heldNote = rememberHeld(skippedNote?.takeIf { !pictureInPicture && selector == null && !creditsNext && !skipFloating })
            AnimatedVisibility(skippedNote != null && !pictureInPicture && selector == null && !creditsNext && !skipFloating && heldNote != null,
                Modifier.align(Alignment.BottomEnd).padding(if (television) 48.dp else 20.dp),
                enter = fadeIn(motion.tween(Motion.Medium, easing = Motion.Decelerate)),
                exit = fadeOut(motion.tween(Motion.Short, easing = Motion.Linear))) {
                val noteLift = androidx.compose.animation.core.animateIntAsState(
                    if (bottomShown && !controlsLocked) controlsHeightPx else 0, motion.tween(Motion.Medium), label = "note lift")
                heldNote?.let { note -> SkippedNote(note.kind, television,
                    Modifier.offset { androidx.compose.ui.unit.IntOffset(0, -noteLift.value) }) }
            }

            // Drawn before the panel but above the hidden-controls layer, so it can be tapped or focused.
            if (creditsNext && !controlsVisible && !controlsLocked && !pictureInPicture && selector == null) {
                PlayerPill("Next episode", KleerIcons.SkipNext, onNextEpisode, Modifier.align(Alignment.BottomEnd).padding(24.dp)
                    .focusRequester(creditsFocus).onPreviewKeyEvent(::hiddenControlsKey), primary = true)
            }

            if (!pictureInPicture) {
                val held = rememberHeld(selector?.takeIf { it != PlayerSelector.SYNC && it != PlayerSelector.SOUND_SYNC })
                val side = television || maxWidth > maxHeight
                // Dim and dismiss layer. Pointer-only, so it never joins focus traversal. A television has nothing to tap,
                // and leaves the picture as it is beside the menu.
                AnimatedVisibility(panelOpen && !television, enter = fadeIn(motion.tween(Motion.Medium)), exit = fadeOut(motion.tween(Motion.Short))) {
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .55f))
                        .pointerInput(Unit) { detectTapGestures { close() } })
                }
                val wide = side && held == PlayerSelector.TRACKS && maxWidth >= 900.dp
                // The episode list has stills and a few words about each episode, so it gets a little more room.
                val episodesOpen = held == PlayerSelector.EPISODES
                val panelWidth = if (television) (if (wide) 660.dp else if (episodesOpen) 452.dp else 360.dp)
                    else if (wide) minOf(maxWidth - 96.dp, 780.dp)
                    else if (episodesOpen) minOf(456.dp, maxWidth * .58f).coerceAtLeast(minOf(360.dp, maxWidth - 48.dp))
                    else minOf(420.dp, maxWidth - 48.dp)
                AnimatedVisibility(panelOpen,
                    Modifier.align(if (side) Alignment.CenterEnd else Alignment.BottomCenter),
                    enter = fadeIn(motion.tween(200, easing = Motion.Decelerate)) + (if (side)
                        slideInHorizontally(motion.tween(200, easing = Motion.Decelerate)) { panelTravel }
                    else slideInVertically(motion.tween(200, easing = Motion.Decelerate)) { panelTravel }),
                    exit = fadeOut(motion.tween(135, easing = Motion.Linear)) + (if (side)
                        slideOutHorizontally(motion.tween(135, easing = Motion.Accelerate)) { panelTravel }
                    else slideOutVertically(motion.tween(135, easing = Motion.Accelerate)) { panelTravel })) {
                    val exiting = isExiting()
                    PlayerPanelSurface(side, Modifier.inert(exiting).then(if (side) Modifier.fillMaxHeight().width(panelWidth)
                        else Modifier.widthIn(max = 640.dp).fillMaxWidth().heightIn(max = maxHeight * .9f))) {
                        AnimatedContent(held, Modifier.then(if (side) Modifier.fillMaxSize() else Modifier.fillMaxWidth()),
                            transitionSpec = {
                                val forward = targetState != PlayerSelector.SETTINGS && initialState != PlayerSelector.SUBTITLE_LANGUAGE
                                (fadeIn(motion.tween(165, 0, Motion.Decelerate)) +
                                    slideInHorizontally(motion.tween(200, easing = Motion.Decelerate)) { if (forward) rise else -rise }) togetherWith
                                    (fadeOut(motion.tween(135, easing = Motion.Linear)) +
                                        slideOutHorizontally(motion.tween(135, easing = Motion.Accelerate)) { if (forward) -rise else rise }) using
                                    SizeTransform(clip = true)
                            }, label = "player panel page") { kind ->
                            if (kind == PlayerSelector.EPISODES) EpisodePicker(seasons, headline.first, state.playWhenReady,
                                progress = {
                                    val now = ticking.value
                                    now.knownDuration()?.let { (now.positionMs.toFloat() / it).coerceIn(0f, 1f) }
                                },
                                onPlay = { id -> closeAll(false); onPlayEpisode(id) }, onClose = ::close,
                                // Upright, the sheet keeps its height from season to season, whatever their lengths.
                                modifier = Modifier.inert(isExiting()).then(if (side) Modifier.fillMaxSize()
                                    else Modifier.fillMaxWidth().height(maxHeight * .66f)), roomy = !side)
                            else if (kind != null) Box(Modifier.inert(isExiting())) {
                                PlayerPanelBody(kind, controller, state, side, wide, speedAvailable, active, sleepRemaining,
                                    launcherFocus, restoreFocus, { restoreFocus = null }, television, onPictureInPicture,
                                    onChooseSource, onOpen = ::open, onClose = ::close, onCloseAll = ::closeAll, onAccept = ::accept,
                                    onLock = { closeAll(false); controlsLocked = true; controlsVisible = false },
                                    subtitleLanguage = subtitleLanguageMenu, restoreSubtitleLanguage = restoreSubtitleLanguage,
                                    subtitleLanguageFocus = subtitleLanguageFocus, clearSubtitleRestore = { restoreSubtitleLanguage = null },
                                    onOpenSubtitleLanguage = ::openSubtitleLanguage,
                                    onOpenSync = { selector = PlayerSelector.SYNC; controlsVisible = false },
                                    onOpenSoundSync = { selector = PlayerSelector.SOUND_SYNC; controlsVisible = false },
                                    onChapter = ::watchFrom, compactControls = compact, onStopPlayback = onStopPlayback, previousEpisodeLabel = previousEpisodeLabel,
                                    onPreviousEpisode = onPreviousEpisode, skipAvailable = skipLookup != null)
                            }
                        }
                    }
                }
            }
            if (!pictureInPicture) {
                val hint = when {
                    exitAt != 0L -> "Press Back again to leave"
                    boost -> "2× speed"
                    else -> level
                }
                if (hint != null) CinemaText(hint, Modifier.align(Alignment.TopCenter).padding(top = 64.dp)
                    .background(CinemaColors.Surface2, CinemaShapes.Pill).padding(horizontal = 16.dp, vertical = 8.dp))
            }
            if (controlsVisible && previewing && !pictureInPicture && !panelOpen && !controlsLocked)
                SeekBubble(input, state)
        }
    }
}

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

/** One page of the playback menu. Pure function of player state, so pages can slide past each other. */
@Composable
private fun PlayerPanelBody(kind: PlayerSelector, controller: PlaybackController, state: PlaybackState, side: Boolean,
    wide: Boolean, speedAvailable: Boolean, active: Boolean, sleepRemaining: Long?,
    launcherFocus: Map<PlayerSelector, FocusRequester>, restoreFocus: PlayerSelector?, clearRestore: () -> Unit,
    television: Boolean, onPictureInPicture: (() -> Unit)?, onChooseSource: () -> Unit,
    onOpen: (PlayerSelector) -> Unit, onClose: () -> Unit, onCloseAll: (Boolean) -> Unit,
    onAccept: ((PlaybackPreferences) -> PlaybackPreferences) -> Unit, onLock: () -> Unit,
    subtitleLanguage: String?, restoreSubtitleLanguage: String?, subtitleLanguageFocus: FocusRequester,
    clearSubtitleRestore: () -> Unit, onOpenSubtitleLanguage: (String) -> Unit, onOpenSync: () -> Unit,
    onOpenSoundSync: () -> Unit,
    onChapter: (Long) -> Unit, compactControls: Boolean, onStopPlayback: (() -> Unit)?,
    previousEpisodeLabel: String?, onPreviousEpisode: () -> Unit, skipAvailable: Boolean) {
    val currentChoiceFocus = remember(kind) { FocusRequester() }
    val pendingRestore by rememberUpdatedState(restoreFocus)
    val pendingLanguage by rememberUpdatedState(restoreSubtitleLanguage)
    // Keyed on the page only: clearing the restore request must not re-run this and move focus to the default row.
    LaunchedEffect(kind) {
        when {
            kind == PlayerSelector.SETTINGS -> {
                val target = pendingRestore ?: if (speedAvailable) PlayerSelector.SPEED else PlayerSelector.PICTURE
                runCatching { launcherFocus.getValue(target).requestFocus() }
                clearRestore()
            }
            // Back from a language's subtitle files: its row in Audio & subtitles (focusing it also scrolls it into view).
            kind == PlayerSelector.TRACKS && pendingLanguage != null -> {
                val restored = runCatching { subtitleLanguageFocus.requestFocus() }.isSuccess
                clearSubtitleRestore()
                if (!restored) runCatching { currentChoiceFocus.requestFocus() }
            }
            kind != PlayerSelector.SYNC -> runCatching { currentChoiceFocus.requestFocus() }
        }
    }
    fun focusCurrent(selected: Boolean): Modifier = if (selected) Modifier.focusRequester(currentChoiceFocus) else Modifier
    val options = state.preferences.options
    val title = when (kind) {
        PlayerSelector.SETTINGS -> "Playback settings"
        PlayerSelector.TRACKS -> "Audio & subtitles"
        PlayerSelector.SUBTITLE_LANGUAGE -> "Subtitles · ${subtitleLanguage.orEmpty()}"
        PlayerSelector.SYNC -> "Subtitle timing"
        PlayerSelector.SOUND_SYNC -> SOUND_TIMING
        PlayerSelector.SLEEP -> "Sleep timer"
        PlayerSelector.SPEED -> PlaybackSettingNames.SPEED
        PlayerSelector.PICTURE -> PlaybackSettingNames.PICTURE
        PlayerSelector.SEEK -> PlaybackSettingNames.SKIP_STEP
        PlayerSelector.TIME -> PlaybackSettingNames.TIME
        PlayerSelector.EPISODES -> "Episodes"
        PlayerSelector.CHAPTERS -> CHAPTERS
    }
    PlayerPanelPage(title, when (kind) {
        PlayerSelector.CHAPTERS -> if (compactControls) "Back" else "Close"
        PlayerSelector.SETTINGS, PlayerSelector.TRACKS -> "Close"
        PlayerSelector.SUBTITLE_LANGUAGE -> "Back to Audio & subtitles"
        else -> "Back to settings"
    }, onClose, fill = side, modifier = if (side) Modifier.fillMaxSize() else Modifier.fillMaxWidth()) {
        when (kind) {
            PlayerSelector.SETTINGS -> {
                if (compactControls && state.chapters.isNotEmpty()) PanelRow(CHAPTERS,
                    { onOpen(PlayerSelector.CHAPTERS) }, Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.CHAPTERS)),
                    icon = ChapterIcon, enabled = state.canSeekRelative())
                // Moved out of the compact phone-landscape overlay.
                if (compactControls && state.failure == null) state.swarmSummary()?.let {
                    CinemaText("Torrent · $it", Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = CinemaStyle.BodyM,
                        color = CinemaColors.TextSecondary)
                }
                if (previousEpisodeLabel != null)
                    // One line on a television, so the whole menu fits the screen without scrolling.
                    PanelRow(if (television) "Previous episode" else "Previous episode · $previousEpisodeLabel",
                        { onCloseAll(false); onPreviousEpisode() }, icon = KleerIcons.SkipPrevious)
                PanelRow("${PlaybackSettingNames.SPEED} · ${speedLabel(options.speed)}", { onOpen(PlayerSelector.SPEED) },
                    Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.SPEED)).semantics {
                        if (!speedAvailable) stateDescription = "Unavailable for this source"
                    }, icon = KleerIcons.Speed, enabled = speedAvailable)
                PanelRow("${PlaybackSettingNames.PICTURE} · ${options.videoFit.label()}", { onOpen(PlayerSelector.PICTURE) },
                    Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.PICTURE)), icon = KleerIcons.AspectRatio)
                PanelRow("${PlaybackSettingNames.SKIP_STEP} · ${skipStepLabel(state.preferences.seekStepMs)}", { onOpen(PlayerSelector.SEEK) },
                    Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.SEEK)), icon = KleerIcons.Forward)
                PanelRow("${PlaybackSettingNames.TIME} · ${state.preferences.timeDisplay.label()}", { onOpen(PlayerSelector.TIME) },
                    Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.TIME)), icon = KleerIcons.Timer)
                if (skipAvailable) PanelRow("$INTROS_SETTING · ${state.preferences.skipIntros.label()}", {
                    val current = controller.state.value.preferences
                    controller.updatePreferences(current.copy(skipIntros = current.skipIntros.next()))
                }, icon = KleerIcons.FastForward, opens = false)
                PanelRow("Sleep timer · ${sleepRemaining?.let { "${sleepLeft(it)} left" } ?: "Off"}", { onOpen(PlayerSelector.SLEEP) },
                    Modifier.focusRequester(launcherFocus.getValue(PlayerSelector.SLEEP)), icon = KleerIcons.Bedtime, enabled = active)
                if (!television && active) app.kleer.features.SendPlayback(controller)
                if (!television && active) PanelRow("Lock controls", onLock, icon = Icons.Default.Lock, opens = false)
                if (onPictureInPicture != null && active) PanelRow("Picture in picture", { onCloseAll(false); onPictureInPicture() },
                    icon = KleerIcons.PictureInPicture, enabled = state.phase != PlaybackPhase.RESOLVING, opens = false)
                LocalPlaybackDetails.current?.let { details ->
                    PanelSwitchRow("Playback details", details.value, { details.value = !details.value }, icon = Icons.Default.Info)
                }
                PanelRow("Choose another source", { onCloseAll(false); onChooseSource() }, icon = KleerIcons.VideoLibrary)
                PanelRow("Stop playback", { onCloseAll(false); (onStopPlayback ?: onChooseSource)() }, icon = KleerIcons.Stop, opens = false)
            }
            PlayerSelector.TRACKS -> TracksPage(controller, state, wide, ::focusCurrent, onCloseAll, restoreSubtitleLanguage,
                subtitleLanguageFocus, onOpenSubtitleLanguage, onOpenSync, onOpenSoundSync)
            PlayerSelector.SUBTITLE_LANGUAGE -> {
                // The live list, not the grouped one: it grows while addons answer and survives regrouping.
                val variants = subtitleVariants(state.subtitles, subtitleLanguage)
                val rows = remember(variants) { LanguageNames.rows(variants) }
                val focusIndex = variants.indexOfFirst { it.selected }.coerceAtLeast(0)
                rows.forEachIndexed { index, row -> key(row.track.id) {
                    PanelRow(row.title, { controller.selectSubtitle(row.track.id); onCloseAll(true) },
                        focusCurrent(index == focusIndex), selected = row.track.selected)
                } }
                when {
                    state.subtitleLoading -> PanelNote("Loading subtitles…")
                    state.subtitlesSearching -> PanelNote("Searching addon subtitles…")
                    variants.isEmpty() -> PanelNote("These subtitles are no longer offered for this video.")
                }
            }
            PlayerSelector.SYNC, PlayerSelector.SOUND_SYNC -> Unit // Rendered as a non-modal strip over the video.
            PlayerSelector.EPISODES -> Unit // The episode picker is its own page (EpisodePicker).
            PlayerSelector.CHAPTERS -> ChapterChoices(state.chapters, controller.state.value.positionMs, state.canSeekRelative(), ::focusCurrent) { startMs ->
                onChapter(startMs); onCloseAll(true)
            }
            PlayerSelector.SLEEP -> {
                CinemaText("Pause playback after a while. Stopping or changing videos clears this timer.",
                    Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = CinemaStyle.BodyM, color = CinemaColors.TextSecondary)
                // A choice list like the other pages: the running length is checked (with its time left), Off when none runs.
                val chosen by controller.sleepTimer.chosenMs.collectAsState()
                val running = chosen?.takeIf { sleepRemaining != null }
                PanelRow("Off", { controller.sleepTimer.schedule(null); onClose() },
                    focusCurrent(running == null), selected = running == null)
                for (option in SleepTimerChoices) {
                    val selected = running == option
                    PanelRow("${option / 60_000} minutes", { controller.sleepTimer.schedule(option); onClose() },
                        focusCurrent(selected), selected = selected,
                        supporting = sleepRemaining?.takeIf { selected }?.let { "${sleepLeft(it)} left" })
                }
            }
            PlayerSelector.SPEED -> {
                PlaybackSpeeds.forEach { speed ->
                    PanelRow(speedLabel(speed), {
                        if (controller.state.value.canChooseSpeed()) onAccept { it.copy(options = it.options.copy(speed = speed)) }
                    }, focusCurrent(options.speed == speed), selected = options.speed == speed, enabled = speedAvailable)
                }
                val custom = options.speed
                if (custom !in PlaybackSpeeds) PanelRow("${speedLabel(custom)} (current)", {
                    if (controller.state.value.canChooseSpeed()) onAccept { it.copy(options = it.options.copy(speed = custom)) }
                }, focusCurrent(true), selected = true, enabled = speedAvailable)
            }
            PlayerSelector.PICTURE -> VideoFit.entries.forEach { fit ->
                val selected = options.videoFit == fit
                PanelRow(fit.label(), { onAccept { it.copy(options = it.options.copy(videoFit = fit)) } },
                    focusCurrent(selected), selected = selected)
            }
            PlayerSelector.SEEK -> {
                SkipSteps.forEach { step ->
                    val selected = state.preferences.seekStepMs == step
                    PanelRow(skipStepLabel(step), { onAccept { it.copy(seekStepMs = step) } }, focusCurrent(selected), selected = selected)
                }
                // A separate toggle stays on this page until a step is chosen.
                PanelSwitchRow("Seek previews", state.preferences.seekPreviews, {
                    val current = controller.state.value.preferences
                    controller.updatePreferences(current.copy(seekPreviews = !current.seekPreviews))
                }, supporting = if (television) "Left or right to preview, OK to seek, Back to cancel"
                    else "Drag to preview. Slide up for finer control.")
                val progressive = state.preferences.progressiveSeeking
                PanelSwitchRow("Progressive seeking", progressive, {
                    val current = controller.state.value.preferences
                    controller.updatePreferences(current.copy(progressiveSeeking = !current.progressiveSeeking))
                }, supporting = "Hold left or right to speed up")
                // Its own choice, kept beside the other seeking settings; each press moves to the next length.
                PanelRow("$REWIND_SETTING · ${rewindLabel(state.preferences.resumeRewindMs)}", {
                    val current = controller.state.value.preferences
                    controller.updatePreferences(current.copy(resumeRewindMs = nextRewind(current.resumeRewindMs)))
                }, supporting = REWIND_HINT, opens = false)
                PanelSwitchRow(SKIP_BACK_SUBTITLES_SETTING, state.preferences.subtitlesOnSkipBack, {
                    val current = controller.state.value.preferences
                    controller.updatePreferences(current.copy(subtitlesOnSkipBack = !current.subtitlesOnSkipBack))
                }, supporting = "Show briefly when subtitles are off")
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
    focusCurrent: (Boolean) -> Modifier, onCloseAll: (Boolean) -> Unit, restoreSubtitleLanguage: String?,
    subtitleLanguageFocus: FocusRequester, onOpenSubtitleLanguage: (String) -> Unit, onOpenSync: () -> Unit,
    onOpenSoundSync: () -> Unit) {
    val options = state.preferences.options
    val audioRows = remember(state.audio) { LanguageNames.rows(state.audio) }
    val subtitleRows = remember(state.subtitles) { LanguageNames.rows(state.subtitles) }
    val subtitleTitles = remember(subtitleRows) { subtitleRows.associate { it.track.id to it.title } }
    // 100+ addon subtitles are listed by language; their files open in a sub-list.
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val deviceLanguages = remember(configuration) { configuration.locales.let { list -> List(list.size()) { list[it].toLanguageTag() } } }
    val subtitleChoices = remember(state.subtitles, options.preferredSubtitleLanguage, deviceLanguages) {
        subtitleEntries(state.subtitles, options.preferredSubtitleLanguage, deviceLanguages)
    }
    val audio: @Composable ColumnScope.() -> Unit = {
        if (state.video.isNotEmpty()) {
            PanelSection("Quality")
            PanelRow("Automatic", { controller.selectVideo(null); onCloseAll(true) }, selected = state.qualityAutomatic)
            state.video.forEach { track ->
                PanelRow(track.label, { controller.selectVideo(track.id); onCloseAll(true) },
                    selected = !state.qualityAutomatic && track.selected)
            }
        }
        PanelSection("Audio")
        PanelRow("Use system audio language", { controller.selectAudioAutomatically() },
            focusCurrent(state.audio.none { it.selected }), selected = state.audio.none { it.selected })
        if (state.audio.isEmpty()) CinemaText("Audio tracks appear once the video is playing.",
            Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = CinemaStyle.BodyM, color = CinemaColors.TextTertiary)
        audioRows.forEach { row ->
            PanelRow(row.title, { controller.selectAudio(row.track.id); onCloseAll(true) },
                focusCurrent(row.track.selected), selected = row.track.selected)
        }
        if (state.audio.isNotEmpty()) PanelRow("$SOUND_TIMING · ${soundDelayLabel(state.soundDelayMs)}", onOpenSoundSync,
            icon = KleerIcons.Timer)
        ClearerVoicesPanelRow(controller, options.clearerVoices, state.soundPassthrough)
    }
    val subtitles: @Composable ColumnScope.() -> Unit = {
        PanelSection("Subtitles")
        PanelRow("Off", { controller.selectSubtitle(null); onCloseAll(true) }, selected = !options.subtitlesEnabled,
            supporting = if (state.subtitlesForAMomentUntilMs != null && !state.subtitleLoading) "Showing briefly after a rewind" else null)
        PanelRow("Automatic subtitles", { controller.selectSubtitleAutomatically() },
            selected = options.subtitlesEnabled && state.subtitles.none { it.selected })
        // A current choice inside a language list is named here, so nobody has to open lists to find it.
        subtitleChoices.firstNotNullOfOrNull { entry -> (entry as? SubtitleEntry.Language)?.tracks?.firstOrNull { it.selected } }
            ?.let { PanelNote("Current · ${subtitleTitles[it.id] ?: it.label}") }
        // Timing, size and style come before the tracks: a list of 15+ tracks used to hide them (issue #44).
        // Timing applies to embedded tracks too as well as Kleer-rendered files.
        if (state.subtitles.any { it.selected }) PanelRow("Subtitle timing · ${subtitleDelayLabel(state.subtitleDelayMs)}", onOpenSync,
            icon = KleerIcons.Timer)
        PanelSection(PlaybackSettingNames.SUBTITLE_SIZE)
        SelectedChipRow(SubtitleSize.entries, options.subtitleSize, { it.label() }) { size ->
            val current = controller.state.value.preferences
            controller.updatePreferences(current.copy(options = current.options.copy(subtitleSize = size)))
        }
        PanelSection(PlaybackSettingNames.SUBTITLE_STYLE)
        SelectedChipRow(SubtitleStyle.entries, options.subtitleStyle, { it.label() }) { style ->
            val current = controller.state.value.preferences
            controller.updatePreferences(current.copy(options = current.options.copy(subtitleStyle = style)))
        }
        if (subtitleChoices.isNotEmpty()) PanelSection("Subtitle tracks")
        // Arriving results can regroup the focused row away (a file absorbed into its language, 8 files becoming 9).
        // Out of touch mode Compose gives the lost focus straight to the row nearest the top; focus follows the file
        // to the row that now holds it.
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
                is SubtitleEntry.Track -> PanelRow(subtitleTitles[entry.track.id] ?: entry.track.label,
                    { controller.selectSubtitle(entry.track.id); onCloseAll(true) }, tracking, selected = entry.track.selected)
                // A button, not a radio choice: it opens the language's files.
                is SubtitleEntry.Language -> PanelRow(entry.summary, { onOpenSubtitleLanguage(entry.name) },
                    tracking.then(if (entry.name == restoreSubtitleLanguage) Modifier.focusRequester(subtitleLanguageFocus) else Modifier),
                    supporting = if (entry.selected) "Includes the current subtitles" else null)
            }
        } }
        when {
            state.subtitleLoading -> PanelNote("Loading subtitles…")
            state.subtitlesSearching -> PanelNote("Searching addon subtitles…")
        }
    }
    // Down at the end of a column stops there; it used to jump across to the other column.
    val column = Modifier.focusProperties { exit = { if (it == FocusDirection.Down) FocusRequester.Cancel else FocusRequester.Default } }.focusGroup()
    if (wide) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        Column(Modifier.weight(1f).then(column), verticalArrangement = Arrangement.spacedBy(4.dp), content = audio)
        Column(Modifier.weight(1f).then(column), verticalArrangement = Arrangement.spacedBy(4.dp), content = subtitles)
    } else {
        audio()
        subtitles()
    }
    CinemaText("Language choices are remembered for future videos when matching tracks are available. " +
        "Off still shows forced subtitles for foreign-language dialogue.",
        Modifier.padding(horizontal = 8.dp, vertical = 12.dp), style = CinemaStyle.BodyS, color = CinemaColors.TextTertiary)
}

/** A row of radio chips that a remote enters on the selected chip, not the nearest one (issue #44). */
@Composable
private fun <T> SelectedChipRow(choices: List<T>, selected: T, label: (T) -> String, onChoose: (T) -> Unit) {
    val requesters = remember(choices) { choices.associateWith { FocusRequester() } }
    FlowRow(Modifier.padding(horizontal = 8.dp).focusProperties { enter = { requesters[selected] ?: FocusRequester.Default } }.focusGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        choices.forEach { choice ->
            CinemaChip(label(choice), choice == selected, { onChoose(choice) }, Modifier.focusRequester(requesters.getValue(choice)), role = Role.RadioButton)
        }
    }
}

/** A quiet status line between panel rows. */
@Composable
private fun PanelNote(text: String) = CinemaText(text, Modifier.padding(horizontal = if (LocalTelevision.current) 12.dp else 8.dp, vertical = 4.dp),
    style = CinemaStyle.BodyM, color = CinemaColors.TextTertiary)
