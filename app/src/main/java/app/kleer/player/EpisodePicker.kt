package app.kleer.player

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.kleer.browse.PlayerEpisode
import app.kleer.browse.PlayerSeason
import app.kleer.browse.heading
import app.kleer.ui.*

/**
 * The episode picker: every season of the series that is playing, opened from the player's own Episodes button while
 * the video carries on beside (or above) it. It opens on the playing episode's season with that episode in view and
 * marked; the season chips swap the list underneath, and one press on an episode starts it.
 *
 * A television drives it with the remote: focus starts on the playing episode, Up from a season's first episode
 * reaches its chip, Left and Right move along the chips, OK picks, and Back closes (handled by the player).
 * [progress] is how far the playing episode is, read only by the small bar that draws it. [roomy] is the upright
 * phone's sheet, which has height to spare for a larger heading; beside the picture every line saved is a row gained.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable internal fun EpisodePicker(seasons: List<PlayerSeason>, show: String, playing: Boolean, progress: () -> Float?,
    onPlay: (String) -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier, roomy: Boolean = false) {
    val tv = LocalTelevision.current
    val motion = LocalMotion.current
    val home = seasons.indexOfFirst { it.current }.coerceAtLeast(0)
    var shown by rememberSaveable { mutableIntStateOf(home) }
    val season = seasons.getOrNull(shown) ?: seasons.getOrNull(home) ?: return
    val seasonRow = rememberLazyListState(initialFirstVisibleItemIndex = (home - 1).coerceAtLeast(0))
    val chosenChip = remember { FocusRequester() }
    val playingRow = remember { FocusRequester() }
    // The remote starts on the episode that is playing. Once only: coming back to this season through its chip leaves
    // focus on the chip.
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        var tries = 0
        while (tries++ < 12 && runCatching { playingRow.requestFocus() }.isFailure) withFrameNanos { }
        entered = true
    }
    Column(modifier) {
        Row(Modifier.fillMaxWidth().padding(start = if (tv) 12.dp else 8.dp, end = if (tv) 12.dp else 0.dp, bottom = if (tv) 6.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                CinemaText("Episodes", style = if (roomy) CinemaStyle.TitleL else CinemaStyle.TitleM, semanticHeading = true, maxLines = 1)
                val count = season.episodes.size.let { if (it == 1) "1 episode" else "$it episodes" }
                CinemaText(listOfNotNull(show.takeIf { it.isNotBlank() }, count).joinToString("  ·  "), style = CinemaStyle.BodyS,
                    color = CinemaColors.TextSecondary, maxLines = 1)
            }
            // A television has no closing button: the remote's Back does that.
            if (!tv) PlayerIconButton(Icons.Default.Close, "Close", onClose, size = 40.dp, iconSize = 20.dp)
        }
        if (seasons.size > 1) LazyRow(Modifier.fillMaxWidth().then(if (tv) Modifier.focusProperties {
            // Up from the episodes lands on the season that is showing, not on whichever chip is nearest.
            enter = { if (seasonRow.layoutInfo.visibleItemsInfo.any { it.index == shown }) chosenChip else FocusRequester.Default }
        }.focusGroup() else Modifier), state = seasonRow, horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(horizontal = if (tv) 12.dp else 8.dp, vertical = if (tv) 6.dp else 4.dp)) {
            itemsIndexed(seasons, key = { _, item -> "season:${item.number}" }) { index, item ->
                CinemaChip(item.label, index == shown, { shown = index },
                    if (index == shown) Modifier.focusRequester(chosenChip) else Modifier, role = Role.Tab)
            }
        }
        AnimatedContent(shown, Modifier.fillMaxWidth().weight(1f), transitionSpec = {
            // A later season comes in from the right and an earlier one from the left, like turning to it.
            val forward = targetState > initialState
            (fadeIn(motion.tween(Motion.Medium, Motion.Micro, Motion.Decelerate)) +
                slideInHorizontally(motion.tween(Motion.Medium, easing = Motion.Decelerate)) { if (forward) it / 6 else -it / 6 }) togetherWith
                (fadeOut(motion.tween(Motion.Short, easing = Motion.Linear)) +
                    slideOutHorizontally(motion.tween(Motion.Short, easing = Motion.Accelerate)) { if (forward) -it / 6 else it / 6 })
        }, label = "season episodes") { index ->
            val episodes = seasons.getOrNull(index)?.episodes.orEmpty()
            val current = episodes.indexOfFirst { it.current }
            // The playing episode sits just under the top, with the one before it still in sight.
            val list = rememberLazyListState(initialFirstVisibleItemIndex = (current - 1).coerceAtLeast(0))
            val currentId = episodes.getOrNull(current)?.id
            LazyColumn(Modifier.fillMaxSize().testTag("episode-list").inert(isExiting())
                // Touch: rows slip out of sight under a soft edge instead of being cut across. A television moves row by
                // row and keeps the focused one whole, and its GPU is spared the extra layer.
                .then(if (tv) Modifier else Modifier.fadingEdges(list))
                .then(if (tv) Modifier.focusProperties {
                // Down from the chips returns to the playing episode while it is in view; otherwise to the nearest row.
                enter = {
                    if (entered && currentId != null && list.layoutInfo.visibleItemsInfo.any { it.key == currentId }) playingRow
                    else FocusRequester.Default
                }
            }.focusGroup() else Modifier), state = list, verticalArrangement = Arrangement.spacedBy(if (tv) 2.dp else 4.dp),
                contentPadding = PaddingValues(horizontal = if (tv) 6.dp else 0.dp, vertical = if (tv) 6.dp else 8.dp)) {
                items(episodes, key = { it.id }) { episode ->
                    EpisodePickerRow(episode, playing, progress, { if (episode.current) onClose() else onPlay(episode.id) },
                        if (episode.current) Modifier.focusRequester(playingRow) else Modifier, roomy)
                }
            }
        }
    }
}

/**
 * One episode: its still, "3. Title", when it aired (or that it is playing, or watched) and two lines of what happens.
 * The playing episode wears the accent, moving level bars over its still and its progress along the still's foot.
 * Television focus is a lifted row with an accent ring, so the still and the text keep their colours.
 */
@Composable private fun EpisodePickerRow(episode: PlayerEpisode, playing: Boolean, progress: () -> Float?, onClick: () -> Unit,
    modifier: Modifier = Modifier, roomy: Boolean = false) {
    val tv = LocalTelevision.current
    val state = rememberControlState()
    val pressed by state.interaction.collectIsPressedAsState()
    val focusedTv = state.focused && tv
    val container = when {
        focusedTv -> CinemaColors.Surface4
        episode.current -> CinemaColors.AccentContainer.copy(alpha = .62f)
        pressed -> CinemaColors.Surface4.copy(alpha = .6f)
        else -> Color.Transparent
    }
    val protected = !episode.current && !episode.watched && app.kleer.features.preference(app.kleer.features.Comfort.spoilers)
    val name = episode.heading()
    val status = when {
        episode.current -> if (playing) "Now playing" else "Paused"
        episode.upcoming -> episode.airDate ?: "Not aired yet"
        else -> listOfNotNull(episode.airDate, "Watched".takeIf { episode.watched }).joinToString("  ·  ").ifEmpty { null }
    }
    Row(modifier.fillMaxWidth().graphicsLayer { alpha = if (episode.upcoming) .55f else 1f }
        .cinemaControl(state, CinemaShapes.L, container, null, !episode.upcoming, Role.Button, episode.current, onClick,
            focusScale = 1.02f, glow = false)
        .then(when {
            focusedTv -> Modifier.border(2.dp, CinemaColors.Accent, CinemaShapes.L)
            episode.current -> Modifier.border(1.dp, CinemaColors.Accent.copy(alpha = .42f), CinemaShapes.L)
            else -> Modifier
        })
        .semantics { if (episode.upcoming) stateDescription = "Not aired yet" }
        .padding(8.dp),
        horizontalArrangement = Arrangement.spacedBy(if (tv) 14.dp else 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(if (tv) 136.dp else if (roomy) 116.dp else 104.dp).aspectRatio(16f / 9f).clip(CinemaShapes.M)) {
            if (protected) CinemaText("Hidden", Modifier.align(Alignment.Center), muted = true)
            else CinemaArtwork(episode.thumbnail, name, Modifier.matchParentSize(), shape = CinemaShapes.M, showName = false,
                contentScale = ContentScale.Crop)
            if (episode.current) {
                Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = .52f)))
                LevelBars(playing, Modifier.align(Alignment.Center))
                PlayingProgress(progress, Modifier.align(Alignment.BottomCenter).padding(horizontal = 6.dp, vertical = 5.dp))
            } else if (episode.watched) Box(Modifier.align(Alignment.TopEnd).padding(5.dp).size(20.dp).clip(CinemaShapes.Circle)
                .background(CinemaColors.Accent), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.Check, null, Modifier.size(14.dp), tint = CinemaColors.OnAccent)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            CinemaText(name, style = CinemaStyle.TitleS, maxLines = if (episode.overview == null) 2 else 1)
            if (status != null) CinemaText(status, style = CinemaStyle.Caption, maxLines = 1,
                color = if (episode.current) CinemaColors.Accent else CinemaColors.TextSecondary)
            if (!protected) episode.overview?.let { CinemaText(it, style = CinemaStyle.BodyS, color = CinemaColors.TextTertiary, maxLines = 2) }
        }
    }
}

/** How far the playing episode is. It reads the ticking position itself, so a tick redraws this bar and nothing else. */
@Composable private fun PlayingProgress(progress: () -> Float?, modifier: Modifier = Modifier) {
    progress()?.let { ArtworkProgress(it, modifier, height = 3.dp) }
}

/**
 * Three level bars, the mark of the episode that is playing. They move while the video does and rest low while it is
 * paused (or when the system has animation switched off). Drawn straight to the canvas: each frame redraws these few
 * rectangles and recomposes nothing.
 */
@Composable private fun LevelBars(moving: Boolean, modifier: Modifier = Modifier) {
    val bars = Modifier.size(width = 22.dp, height = 18.dp).clearAndSetSemantics { }
    if (moving && !LocalMotion.current.reduced) {
        val loop = rememberInfiniteTransition(label = "playing")
        val levels = listOf(520 to (.30f to 1f), 690 to (.95f to .25f), 430 to (.45f to .85f)).map { (ms, range) ->
            loop.animateFloat(range.first, range.second, infiniteRepeatable(tween(ms, easing = Motion.Standard), RepeatMode.Reverse), label = "level")
        }
        Canvas(modifier.then(bars)) { levels.forEachIndexed { index, level -> levelBar(index, level.value) } }
    } else Canvas(modifier.then(bars)) { listOf(.34f, .58f, .42f).forEachIndexed { index, level -> levelBar(index, level) } }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.levelBar(index: Int, level: Float) {
    val width = size.width / 4.4f
    val gap = (size.width - width * 3) / 2
    val height = size.height * level.coerceIn(0f, 1f)
    drawRoundRect(CinemaColors.Accent, Offset(index * (width + gap), size.height - height), Size(width, height),
        CornerRadius(width / 2, width / 2))
}

/** Fades the list's top and bottom edges while there is more of it that way. */
private fun Modifier.fadingEdges(list: androidx.compose.foundation.lazy.LazyListState): Modifier =
    graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        val fade = 20.dp.toPx()
        if (list.canScrollBackward) drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black), 0f, fade),
            size = Size(size.width, fade), blendMode = BlendMode.DstIn)
        if (list.canScrollForward) drawRect(Brush.verticalGradient(listOf(Color.Black, Color.Transparent), size.height - fade, size.height),
            topLeft = Offset(0f, size.height - fade), size = Size(size.width, fade), blendMode = BlendMode.DstIn)
    }
