// Desktop override of app/src/main/java/app/kleer/player/PlayerScreens.kt. mpv draws video and Kleer's controls
// on an embedded surface. Compose draws the loading, failure and up-next screens around it.
package app.kleer.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.kleer.desktop.DesktopWindow
import app.kleer.desktop.LocalWindowDensity
import app.kleer.desktop.mpv.DesktopVideo
import app.kleer.desktop.mpv.MpvKeys
import app.kleer.playback.*
import app.kleer.ui.*
import java.awt.Canvas
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.event.KeyEvent
import kotlinx.coroutines.delay

/** True while a player screen is composed. */
object PlayerPresence { val shown = kotlinx.coroutines.flow.MutableStateFlow(false) }

internal const val usesKleerPlaybackControls = false

internal fun subtitleDelayLabel(delayMs: Long): String = when {
    delayMs == 0L -> "In sync"
    else -> String.format(java.util.Locale.ROOT, "%+.2f s %s", delayMs / 1000.0, if (delayMs > 0) "later" else "earlier")
}
internal fun formatRate(bytesPerSecond: Long): String = when {
    bytesPerSecond >= 1_000_000 -> String.format(java.util.Locale.ROOT, "%.1f MB/s", bytesPerSecond / 1_000_000.0)
    else -> "${(bytesPerSecond / 1_000).coerceAtLeast(0)} KB/s"
}
internal fun PlaybackState.swarmSummary(): String? = torrentPeers?.let { peers ->
    listOfNotNull("$peers ${if (peers == 1) "peer" else "peers"}", torrentRateBps?.takeIf { it > 0 }?.let(::formatRate)).joinToString(" · ")
}
internal fun PlaybackState.recoveryStatus(): String? = when (recovery) {
    PlaybackRecovery.RESTARTING -> "Playback was interrupted. Picking up where it stopped…"
    PlaybackRecovery.SWITCHING -> "That source isn't working. Trying another…"
    null -> null
}
internal fun PlaybackState.failureText(): String? = failure?.let { failure ->
    val message = failure.message.replace("This TV", "This computer").replace("this device", "this computer")
    when {
        waitingForConnection -> "The source can't be reached right now. Playback will carry on by itself when the connection is back."
        sourceSwitches > 0 -> "$message ${if (sourceSwitches == 1) "One other source was" else "$sourceSwitches other sources were"} tried too."
        else -> message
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

private const val NEXT_EPISODE_COUNTDOWN_S = 10

/** The X11 window mpv draws into. It announces itself once it exists and holds teardown until mpv has let go. */
private class VideoCanvas : Canvas() {
    private var announced: Long? = null
    init { background = java.awt.Color.BLACK; ignoreRepaint = true; isFocusable = false }
    override fun addNotify() {
        super.addNotify()
        val id = com.sun.jna.Native.getComponentID(this)
        if (id != 0L) { announced = id; DesktopVideo.surfaceShown(id) }
    }
    override fun removeNotify() {
        announced?.let(DesktopVideo::surfaceGone)
        announced = null
        super.removeNotify()
    }
}

@Composable
fun PlayerScreen(controller: PlaybackController, onChooseSource: () -> Unit, modifier: Modifier = Modifier,
    television: Boolean = false, wallClockMs: () -> Long = System::currentTimeMillis, title: String = "",
    nextEpisodeLabel: String? = null, onNextEpisode: () -> Unit = {},
    pictureInPicture: Boolean = false, onPictureInPicture: (() -> Unit)? = null,
    episodeLabel: String? = null, backdrop: String? = null, logo: String? = null, autoLandscape: Boolean = true,
    onRefreshSources: (() -> Unit)? = null, onStopPlayback: (() -> Unit)? = null,
    episodes: List<app.kleer.browse.PlayerEpisode> = emptyList(), seasonLabel: String? = null,
    previousEpisodeLabel: String? = null, onPlayEpisode: (String) -> Unit = {}, onPreviousEpisode: () -> Unit = {},
    /** Every season of the series, for the episode picker (E while the video plays, or Episodes at the end; issue #77). */
    seasons: List<app.kleer.browse.PlayerSeason> = emptyList(),
    skipLookup: SkipLookup? = null,
    findSkips: suspend (SkipLookup, Long?) -> SkipSegments = SkipSegmentRepository::lookup) {
    val playback = controller.state.collectAsState()
    val state by playback
    val leave: () -> Unit = { onStopPlayback?.invoke() ?: onChooseSource() }
    val currentLeave by rememberUpdatedState(leave)
    val currentNext by rememberUpdatedState(if (nextEpisodeLabel != null) onNextEpisode else null)
    DisposableEffect(Unit) {
        PlayerPresence.shown.value = true
        onDispose { PlayerPresence.shown.value = false }
    }
    // Once a picture has been on screen the video stays up through seeks and pauses; Kleer's own screens show only
    // before the first picture, after the end and on failure.
    var pictureShown by remember(state.sourceGeneration) { mutableStateOf(false) }
    LaunchedEffect(state.phase, state.sourceGeneration) {
        when (state.phase) {
            PlaybackPhase.PLAYING, PlaybackPhase.PAUSED -> pictureShown = true
            PlaybackPhase.IDLE, PlaybackPhase.RESOLVING, PlaybackPhase.FAILED, PlaybackPhase.ENDED -> pictureShown = false
            PlaybackPhase.BUFFERING -> {}
        }
    }
    // The episode picker is Kleer's own: the video pauses and steps aside while it is open, then carries on.
    var picking by remember { mutableStateOf(false) }
    val canPick = seasons.isNotEmpty()
    fun openPicker() { if (canPick && !picking) { if (controller.state.value.phase != PlaybackPhase.ENDED) controller.pause(); picking = true } }
    fun closePicker(resume: Boolean) {
        picking = false
        if (resume && controller.state.value.phase == PlaybackPhase.PAUSED) controller.resume()
    }
    val videoVisible = pictureShown && state.failure == null && state.phase != PlaybackPhase.ENDED && !picking
    EpisodePrompts(controller, playback, videoVisible, skipLookup, findSkips, currentNext)
    LaunchedEffect(controller) {
        DesktopVideo.commands.collect { command ->
            when (command) {
                "back" -> if (DesktopWindow.fullscreen.value) DesktopWindow.setFullscreen(false) else currentLeave()
                "next" -> currentNext?.invoke()
                "loudness" -> controller.toggleLoudnessEqualization()
                "fullscreen" -> DesktopWindow.setFullscreen(!DesktopWindow.fullscreen.value)
            }
        }
    }
    // While the video is up every key goes to mpv (its own bindings: space, arrows, j/#, f…), except Kleer's.
    val keysToMpv by rememberUpdatedState(videoVisible)
    DisposableEffect(Unit) {
        val dispatcher = KeyEventDispatcher { event ->
            if (!keysToMpv) return@KeyEventDispatcher false
            if (event.id == KeyEvent.KEY_PRESSED) when (event.keyCode) {
                // mpv dismisses an open player menu first. Its normal Escape binding sends Kleer "back".
                KeyEvent.VK_ESCAPE -> MpvKeys.forward(event)
                KeyEvent.VK_BACK_SPACE ->
                    if (DesktopWindow.fullscreen.value) DesktopWindow.setFullscreen(false) else currentLeave()
                KeyEvent.VK_F11 -> DesktopWindow.setFullscreen(!DesktopWindow.fullscreen.value)
                KeyEvent.VK_E -> if (canPick) openPicker() else MpvKeys.forward(event)
                else -> MpvKeys.forward(event)
            }
            true
        }
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(dispatcher)
        onDispose { KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventDispatcher(dispatcher) }
    }
    BackHandler { if (picking) closePicker(true) else if (DesktopWindow.fullscreen.value) DesktopWindow.setFullscreen(false) else leave() }

    Box(modifier.fillMaxSize().background(Color.Black)) {
        // On Mac the Swing host covers Compose even when its Canvas is hidden. Mount it
        // only for video. The other platforms need a window id before mpv can start.
        val mac = app.kleer.desktop.Platform.mac
        if (!mac || videoVisible) {
            CompositionLocalProvider(LocalDensity provides (LocalWindowDensity.current ?: LocalDensity.current)) {
                SwingPanel(
                    factory = { if (mac) app.kleer.desktop.mpv.MacVideoPanel() else VideoCanvas() },
                    modifier = Modifier.fillMaxSize(), background = Color.Black,
                    update = { it.isVisible = videoVisible },
                )
            }
        }
        when {
            picking -> Box(Modifier.fillMaxSize().background(CinemaColors.Canvas), contentAlignment = Alignment.Center) {
                EpisodePicker(seasons, title, playing = false, progress = { null },
                    onPlay = { id -> closePicker(false); onPlayEpisode(id) }, onClose = { closePicker(true) },
                    modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth().fillMaxHeight(.9f).padding(24.dp), roomy = true)
            }
            state.failure != null -> FailureCard(state, title, onRetry = controller::retry, onChooseSource = onRefreshSources ?: onChooseSource,
                onBack = leave)
            state.phase == PlaybackPhase.ENDED -> EndedCard(controller, title, episodeLabel, nextEpisodeLabel, onNextEpisode, leave,
                onEpisodes = if (canPick) ::openPicker else null)
            !videoVisible -> PlayerPreparingLayer(backdrop, logo, title, episodeLabel,
                state.busyStatus() ?: state.recoveryStatus() ?: LOADING_STATUS, leave,
                interactive = true, pictureInPicture = false)
        }
    }
}

@Composable private fun FailureCard(state: PlaybackState, title: String, onRetry: () -> Unit, onChooseSource: () -> Unit, onBack: () -> Unit) {
    val first = remember { FocusRequester() }
    val retryable = state.failure?.retryable == true
    Column(Modifier.fillMaxSize().padding(48.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        if (title.isNotBlank()) CinemaText(title, style = CinemaStyle.TitleL, textAlign = TextAlign.Center, maxLines = 2)
        Spacer(Modifier.height(16.dp))
        CinemaText(state.failureText().orEmpty(), muted = true, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 640.dp))
        Spacer(Modifier.height(28.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (retryable) CinemaButton("Try again", onRetry, Modifier.focusRequester(first), variant = ButtonVariant.Primary)
            CinemaButton("Choose another source", onChooseSource, if (retryable) Modifier else Modifier.focusRequester(first))
            CinemaButton("Back", onBack)
        }
    }
    LaunchedEffect(retryable) { first.requestFocus() }
}

@Composable private fun EndedCard(controller: PlaybackController, title: String, episodeLabel: String?, nextEpisodeLabel: String?,
    onNextEpisode: () -> Unit, onBack: () -> Unit, onEpisodes: (() -> Unit)? = null) {
    var remaining by remember(nextEpisodeLabel) { mutableIntStateOf(NEXT_EPISODE_COUNTDOWN_S) }
    var counting by remember(nextEpisodeLabel) { mutableStateOf(nextEpisodeLabel != null) }
    LaunchedEffect(nextEpisodeLabel, counting) {
        if (nextEpisodeLabel == null || !counting) return@LaunchedEffect
        while (remaining > 0) { delay(1_000); remaining-- }
        onNextEpisode()
    }
    val primary = remember { FocusRequester() }
    Column(Modifier.fillMaxSize().padding(48.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        if (nextEpisodeLabel != null) {
            CinemaText("Up next", muted = true)
            Spacer(Modifier.height(8.dp))
            CinemaText(nextEpisodeLabel, style = CinemaStyle.TitleL, textAlign = TextAlign.Center, maxLines = 2)
            if (counting) { Spacer(Modifier.height(8.dp)); CinemaText("Starts in $remaining s", muted = true) }
        } else {
            CinemaText(listOfNotNull(title.takeIf { it.isNotBlank() }, episodeLabel).joinToString(" · ").ifBlank { "Finished" },
                style = CinemaStyle.TitleL, textAlign = TextAlign.Center, maxLines = 2)
        }
        Spacer(Modifier.height(28.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (nextEpisodeLabel != null) {
                CinemaButton("Play now", onNextEpisode, Modifier.focusRequester(primary), variant = ButtonVariant.Primary)
                if (counting) CinemaButton("Cancel", { counting = false })
            } else CinemaButton("Watch again", controller::replay, Modifier.focusRequester(primary), variant = ButtonVariant.Primary)
            if (onEpisodes != null) CinemaButton("Episodes", { counting = false; onEpisodes() })
            CinemaButton("Back", onBack)
        }
    }
    LaunchedEffect(Unit) { runCatching { primary.requestFocus() } }
}

