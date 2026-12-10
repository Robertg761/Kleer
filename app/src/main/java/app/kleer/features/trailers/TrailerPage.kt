package app.kleer.features.trailers

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.kleer.features.FeatureEnv
import app.kleer.features.FeaturePane
import app.kleer.features.FeaturePaneEnv
import app.kleer.features.TitleAction
import app.kleer.features.TitleButton
import app.kleer.features.TitleTarget
import app.kleer.ui.CinemaColors
import app.kleer.ui.CinemaStyle
import app.kleer.ui.CinemaText
import app.kleer.ui.LocalTelevision
import kotlinx.coroutines.delay

/** Feature 10: "Trailer" on a title page, offered only when the title has a trailer and this device can play one. */
internal object TrailerAction : TitleAction {
    override val key = "trailer"
    @Composable override fun button(target: TitleTarget, env: FeatureEnv): TitleButton? {
        val ids = trailerOrder(target.media.trailers)
        if (ids.isEmpty() || TrailerEngines.current() == null) return null
        return TitleButton("Trailer", Icons.Default.PlayArrow, "Play the trailer of ${target.media.name}") {
            env.openPane(TrailerPage.id, trailerArgument(ids))
        }
    }
}

internal const val TrailerFailedMessage = "This trailer can't be played here"
private const val OverlayHideMs = 3_000L

/**
 * The trailer, full screen over black: YouTube's player (not focusable) and Kleer's own thin bar with the title, a
 * progress line and the time. The bar sits in a band BELOW the video, never over it: YouTube's terms forbid drawing
 * over any part of an embedded player, so while the bar shows the video makes room for it.
 */
internal object TrailerPage : FeaturePane {
    override val id = "trailer"

    @Composable override fun Content(env: FeaturePaneEnv) {
        val ids = remember(env.argument) { trailerIds(env.argument) }
        val title = env.state.details?.name ?: "Trailer"
        val engine = TrailerEngines.current()
        var version by remember { mutableIntStateOf(0) } // bumps on every session change, to redraw
        var lastKeyAt by remember { mutableLongStateOf(System.currentTimeMillis()) }
        var session: TrailerSession? = null
        val player = engine?.rememberPlayer { event -> session?.let { it.on(event, System.currentTimeMillis()); version++ } }
        val live = remember(player) { player?.let { TrailerSession(ids, it) } }
        session = live
        val tv = LocalTelevision.current
        val focus = remember { FocusRequester() }

        LaunchedEffect(live) {
            if (live == null) { env.showMessage(TrailerFailedMessage); env.back(); return@LaunchedEffect }
            live.start(System.currentTimeMillis()); version++
            while (live.closed == null) { delay(250); live.tick(System.currentTimeMillis()); version++ }
        }
        DisposableEffect(player) { onDispose { player?.release() } }
        engine?.OnBackground { live?.background(); version++ }

        val closed = live?.closed.also { version }
        LaunchedEffect(closed) {
            when (closed) {
                null -> Unit
                TrailerSession.Close.NothingPlayed -> { env.showMessage(TrailerFailedMessage); env.back() }
                else -> env.back()
            }
        }
        LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
        if (live == null || player == null) { Box(Modifier.fillMaxSize().background(Color.Black)); return }

        val phase = live.phase.also { version }
        val now = System.currentTimeMillis().also { version }
        val overlay = phase != Phase.Playing || now - lastKeyAt < OverlayHideMs
        LaunchedEffect(lastKeyAt, phase) { if (phase == Phase.Playing) { delay(OverlayHideMs); version++ } }
        val band = if (tv) 76.dp else 96.dp

        Box(Modifier.fillMaxSize().background(Color.Black)
            .focusRequester(focus).focusable()
            .semantics { contentDescription = "Trailer of $title" }
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent event.key == Key.Back || event.key in remoteKeys
                lastKeyAt = System.currentTimeMillis()
                val key = when (event.key) {
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter, Key.MediaPlayPause, Key.Spacebar -> TrailerKey.Ok
                    Key.DirectionLeft, Key.MediaRewind -> TrailerKey.Left
                    Key.DirectionRight, Key.MediaFastForward -> TrailerKey.Right
                    Key.Back, Key.Escape -> TrailerKey.Back
                    else -> TrailerKey.Other
                }
                live.press(key); version++
                key != TrailerKey.Other
            }
            .clickable(remember { MutableInteractionSource() }, indication = null) {
                // A tap shows the bar, or hides it when it shows while playing.
                lastKeyAt = if (overlay && phase == Phase.Playing) 0L else System.currentTimeMillis(); version++
            }) {
            engine.Surface(player, Modifier.fillMaxSize().padding(bottom = if (overlay) band else 0.dp))
            if (phase == Phase.Loading) CircularProgressIndicator(Modifier.align(Alignment.Center).size(48.dp), color = CinemaColors.Accent)
            if (overlay) TrailerBar(live, title, tv, Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(band),
                onPlayPause = { live.playPause(); lastKeyAt = System.currentTimeMillis(); version++ },
                onClose = { live.back(); version++ })
        }
    }

    private val remoteKeys = setOf(Key.DirectionCenter, Key.Enter, Key.DirectionLeft, Key.DirectionRight, Key.MediaPlayPause)
}

@Composable private fun TrailerBar(session: TrailerSession, title: String, tv: Boolean, modifier: Modifier,
    onPlayPause: () -> Unit, onClose: () -> Unit) {
    Column(modifier.background(Color.Black).padding(horizontal = if (tv) 48.dp else 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val duration = session.durationMs
        val progress = if (duration > 0) (session.positionMs.toFloat() / duration).coerceIn(0f, 1f) else 0f
        LinearProgressIndicator(progress = { progress }, Modifier.fillMaxWidth().height(3.dp),
            color = CinemaColors.Accent, trackColor = Color.White.copy(alpha = 0.2f))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!tv) {
                // Touch only: a remote uses OK and Back. Not focusable for a remote: the page keeps focus.
                IconButton(onPlayPause, Modifier.semantics { contentDescription = if (session.phase == Phase.Playing) "Pause" else "Play" }) {
                    if (session.phase == Phase.Playing) Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        repeat(2) { Box(Modifier.size(5.dp, 18.dp).background(CinemaColors.TextPrimary)) }
                    } else Icon(Icons.Default.PlayArrow, null, tint = CinemaColors.TextPrimary)
                }
            }
            CinemaText(title, Modifier.weight(1f), style = CinemaStyle.LabelM, color = CinemaColors.TextPrimary, maxLines = 1)
            CinemaText("${clock(session.positionMs)} / ${clock(duration)}", style = CinemaStyle.LabelM,
                color = CinemaColors.TextSecondary, tabular = true)
            if (!tv) IconButton(onClose) { Icon(Icons.Default.Close, "Close trailer", tint = CinemaColors.TextPrimary) }
        }
    }
}

internal fun clock(ms: Long): String { val s = (ms / 1000).coerceAtLeast(0); return "%d:%02d".format(s / 60, s % 60) }
