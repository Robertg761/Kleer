package app.kleer.player

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.kleer.playback.PlaybackPhase
import app.kleer.playback.TorrentPlaybackStatus
import app.kleer.ui.*
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest

private val PreparingScrim = Brush.verticalGradient(
    0.00f to Color.Black.copy(alpha = .62f), 0.45f to Color.Black.copy(alpha = .70f), 1.00f to Color.Black.copy(alpha = .90f))

/**
 * The one loading screen between Play and moving picture: the title's backdrop under eased scrims, its logo (or the
 * title as text), a spinner with a plain status line and a single Cancel. The shell shows it while a source is chosen
 * and the player shows the same screen while that source loads, so the hand-over between them does not show. It sits
 * under the player controls and fades out when playback begins. [status] is null for terminal states, which keep
 * only the quiet backdrop.
 */
@Composable internal fun PlayerPreparingLayer(backdrop: String?, logo: String?, title: String, episode: String?,
    status: String?, onCancel: () -> Unit, cancelFocus: FocusRequester, interactive: Boolean,
    pictureInPicture: Boolean, modifier: Modifier = Modifier,
    /** The player's controls are on screen below (a paused video whose player was let go): keep to the top half. */
    aboveControls: Boolean = false,
    /** False under the ended and failed cards: the title showed through them as a ghost line. */
    titled: Boolean = true,
    /** A stand-in copy drawn over the real screen while it takes over: Cancel looks as the focused one beneath does. */
    cancelLooksFocused: Boolean = false) {
    val tv = LocalTelevision.current
    // A television's Cancel holds focus from the screen's first frame, so an impatient second OK on Resume or Play
    // landed on it and threw the playback away. OK is ignored for the screen's first moments; Back cancels at any time.
    var armed by remember { mutableStateOf(!tv) }
    val loading = status != null
    LaunchedEffect(loading) { if (tv) { armed = false; if (loading) { kotlinx.coroutines.delay(CancelGuardMs); armed = true } } }
    Box(modifier.fillMaxSize().background(Color.Black)) {
        if (!backdrop.isNullOrBlank()) CinemaArtwork(backdrop, title, Modifier.fillMaxSize(), shape = RectangleShape,
            alignment = Alignment.Center, showName = false)
        // Cached: the spinner above redraws the screen on every frame.
        Box(Modifier.fillMaxSize().cachedLayer()) {
            Box(Modifier.fillMaxSize().background(PreparingScrim))
            Box(Modifier.fillMaxSize().background(CinemaScrims.playerTop))
        }
        if (pictureInPicture) {
            if (status != null) CircularProgressIndicator(Modifier.align(Alignment.Center).size(28.dp), color = CinemaColors.Accent,
                strokeWidth = 3.dp, trackColor = CinemaColors.ProgressTrack)
            return@Box
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val compact = maxHeight < 420.dp
            val gutter = playerGutter() + 16.dp
            Column(Modifier.align(if (aboveControls) Alignment.TopCenter else Alignment.Center).fillMaxWidth()
                .padding(start = gutter, end = gutter, top = if (aboveControls && !compact) 96.dp else 64.dp, bottom = 64.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 14.dp)) {
                if (titled) TitleArt(logo, title, compact, tv)
                if (titled && !episode.isNullOrBlank()) CinemaText(episode, style = CinemaStyle.BodyL, color = CinemaColors.TextSecondary,
                    maxLines = 1, textAlign = TextAlign.Center)
                if (status != null) {
                    Spacer(Modifier.height(if (compact) 0.dp else 6.dp))
                    PlayerBusyChip(status)
                    PlayerPill("Cancel", null, { if (armed) onCancel() }, Modifier.focusRequester(cancelFocus)
                        .focusProperties { canFocus = interactive },
                        size = if (compact) ButtonSize.Compact else ButtonSize.Regular, looksFocused = cancelLooksFocused)
                }
            }
        }
    }
}

/** The title's logo when one loads; otherwise the title as text. Nothing shows while the logo is still on its way. */
@Composable private fun TitleArt(logo: String?, title: String, compact: Boolean, tv: Boolean) {
    var failed by remember(logo) { mutableStateOf(logo.isNullOrBlank()) }
    val height = if (compact) 56.dp else if (tv) 120.dp else 88.dp
    Crossfade(failed, animationSpec = LocalMotion.current.tween(Motion.Medium), label = "preparing title") { textOnly ->
        if (textOnly) {
            if (title.isNotBlank()) CinemaText(title, style = if (compact) CinemaStyle.TitleL else CinemaStyle.Headline,
                textAlign = TextAlign.Center, maxLines = 2, heading = true)
        } else AsyncImage(ImageRequest.Builder(LocalContext.current).data(logo).diskCachePolicy(CachePolicy.DISABLED).build(),
            title, Modifier.size(width = if (tv) 420.dp else 280.dp, height = height), contentScale = ContentScale.Fit,
            alignment = Alignment.Center, onError = { failed = true })
    }
}

/** How long the loading screen's Cancel ignores OK on a television after it appears. */
internal const val CancelGuardMs = 900L

/** The loading screen's line while the shell is still choosing a source, before the player has one. */
internal const val FINDING_SOURCE_STATUS = "Finding the best source…"
/** The loading screen's line from the chosen source to moving picture. */
internal const val LOADING_STATUS = "Loading…"

/**
 * What the player is waiting on, in words a viewer uses. Null once there is nothing to wait for. Opening the source,
 * filling the buffer and waiting for the TV's change of display mode are one wait to a viewer and read as one line:
 * the steps used to flick through three words in as many seconds. Only a wait the viewer can do something about
 * (torrent peers) says more.
 */
internal fun preparingStatus(phase: PlaybackPhase, source: TorrentPlaybackStatus?): String? = when {
    phase == PlaybackPhase.IDLE || phase == PlaybackPhase.FAILED ||
        phase == PlaybackPhase.ENDED -> null
    source == TorrentPlaybackStatus.FINDING_PEERS -> "Finding torrent peers…"
    source == TorrentPlaybackStatus.STALLED -> "Waiting for torrent peers…"
    else -> LOADING_STATUS
}
