package app.kleer.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.decode.DataSource
import coil.request.CachePolicy
import coil.request.ImageRequest
import kotlin.math.absoluteValue
import kotlinx.coroutines.flow.collectLatest

/**
 * One frame clock for every skeleton on screen. Each shimmer used to own an infinite transition (dozens during a
 * catalog load); with a host above them they share one, and it only ticks while at least one skeleton is composed.
 */
@Stable class ShimmerClock {
    var phase by mutableFloatStateOf(0f)
    var users by mutableIntStateOf(0)
}

val LocalShimmerClock = staticCompositionLocalOf<ShimmerClock?> { null }

@Composable fun ProvideShimmerClock(content: @Composable () -> Unit) {
    val clock = remember { ShimmerClock() }
    LaunchedEffect(clock) {
        snapshotFlow { clock.users > 0 }.collectLatest { active ->
            if (active) while (true) androidx.compose.animation.core.withInfiniteAnimationFrameNanos { clock.phase = ((it / 1_000_000L) % 1500L) / 1500f * 3f - 1f }
        }
    }
    CompositionLocalProvider(LocalShimmerClock provides clock, content = content)
}

/** Skeleton sweep. Animated value is read only in the draw phase; reduced motion shows a static tone. */
fun Modifier.shimmer(shape: Shape = CinemaShapes.Card): Modifier = composed {
    val reduced = LocalMotion.current.reduced
    val shared = LocalShimmerClock.current
    if (shared != null && !reduced) DisposableEffect(shared) { shared.users++; onDispose { shared.users-- } }
    val own = if (reduced || shared != null) null else rememberInfiniteTransition(label = "shimmer")
        .animateFloat(-1f, 2f, infiniteRepeatable(tween(1500, easing = LinearEasing), RepeatMode.Restart), label = "sweep")
    clip(shape).drawBehind {
        drawRect(CinemaColors.Surface1)
        val p = if (reduced) return@drawBehind else own?.value ?: shared?.phase ?: return@drawBehind
        val x = p * size.width
        drawRect(Brush.linearGradient(listOf(Color.Transparent, CinemaColors.Surface3.copy(alpha = .9f), Color.Transparent),
            start = Offset(x - size.width * .5f, 0f), end = Offset(x + size.width * .5f, size.height * .35f)))
    }
}

private enum class ArtState { Loading, Ready, Failed }

/** Deterministic, calm tint per title for the no-artwork card so a shelf of fallbacks is not a gray wall. */
private fun fallbackBrush(name: String): Brush {
    val hues = listOf(Color(0xFF16323A), Color(0xFF2A2440), Color(0xFF3A2622), Color(0xFF1D3326), Color(0xFF2C2F45), Color(0xFF3B2A35))
    val base = hues[name.hashCode().absoluteValue % hues.size]
    return Brush.linearGradient(listOf(base, CinemaColors.Surface1))
}

/**
 * The image primitive. Loading = shimmer, success = image revealed with a short fade (instant when the bitmap
 * comes from memory), failure/missing = tinted gradient with the full title. Never a letter flash.
 * Artwork remains in memory only: configured addon addresses can carry credentials.
 */
@Composable fun CinemaArtwork(url: String?, name: String, modifier: Modifier = Modifier, shape: Shape = CinemaShapes.Card,
    contentScale: ContentScale = ContentScale.Crop, alignment: Alignment = Alignment.Center, showName: Boolean = true,
    fit: Boolean = false, onReady: () -> Unit = {}, onFailed: () -> Unit = {}) {
    var state by remember(url) { mutableStateOf(if (url.isNullOrBlank()) ArtState.Failed else ArtState.Loading) }
    val reveal = remember(url) { Animatable(0f) }
    var instant by remember(url) { mutableStateOf(false) }
    val motion = LocalMotion.current
    Box(modifier.clip(shape).then(if (state == ArtState.Loading) Modifier.shimmer(shape) else Modifier), contentAlignment = Alignment.Center) {
        if (state == ArtState.Failed) {
            Box(Modifier.matchParentSize().background(fallbackBrush(name)))
            if (showName) BoxWithConstraints(Modifier.matchParentSize(), contentAlignment = Alignment.Center) {
                val label = name.trim().ifEmpty { "Untitled" }
                // A word wider than the card would be split mid-word ("Interstella / r"): step down a size instead.
                val room = with(LocalDensity.current) { (maxWidth - 24.dp).toPx() }
                val type = LocalCinemaType.current
                val measurer = rememberTextMeasurer()
                val (style, shown) = remember(label, room, type) {
                    val words = label.split(Regex("\\s+"))
                    fun fits(word: String, at: CinemaStyle) = measurer.measure(word, type.of(at), maxLines = 1, softWrap = false).size.width <= room
                    val longest = words.maxByOrNull { it.length }.orEmpty()
                    val chosen = listOf(CinemaStyle.TitleS, CinemaStyle.BodyM, CinemaStyle.LabelS).firstOrNull { fits(longest, it) } ?: CinemaStyle.LabelS
                    // Even the smallest size can't fit a long word in a narrow (three-column) poster: that word ends in
                    // "…" on its own line rather than being split in the middle.
                    chosen to words.joinToString(" ") { word ->
                        if (fits(word, chosen)) word
                        else (word.length - 1 downTo 1).firstNotNullOfOrNull { n -> (word.take(n) + "…").takeIf { fits(it, chosen) } } ?: word.take(1)
                    }
                }
                CinemaText(shown, Modifier.padding(12.dp), style = style,
                    color = CinemaColors.TextPrimary.copy(alpha = .86f), textAlign = TextAlign.Center, maxLines = 4)
            }
        }
        if (!url.isNullOrBlank()) AsyncImage(ImageRequest.Builder(LocalContext.current).data(url)
            .diskCachePolicy(CachePolicy.DISABLED).build(), null,
            Modifier.matchParentSize().graphicsLayer { alpha = if (instant) 1f else reveal.value }, contentScale = if (fit) ContentScale.Fit else contentScale,
            alignment = alignment,
            onSuccess = { result ->
                state = ArtState.Ready
                onReady()
                // Already decoded: show it on this frame rather than replaying a reveal.
                if (result.result.dataSource == DataSource.MEMORY_CACHE || motion.reduced) instant = true
            }, onError = { state = ArtState.Failed; onFailed() })
        LaunchedEffect(state) {
            if (state == ArtState.Ready && !instant) reveal.animateTo(1f, motion.tween(Motion.Medium, easing = Motion.Decelerate))
        }
    }
}

/** Legacy shape kept for callers that only pass a URL and a name. */
@Composable fun ArtworkBox(poster: String?, name: String, modifier: Modifier = Modifier) = CinemaArtwork(poster, name, modifier)

@Composable fun PosterSkeleton(modifier: Modifier = Modifier) {
    Box(modifier.width(cinemaMetrics().posterWidth).aspectRatio(2f / 3f).shimmer())
}

@Composable fun BackdropSkeleton(modifier: Modifier = Modifier) {
    Box(modifier.width(cinemaMetrics().backdropWidth).aspectRatio(16f / 9f).shimmer())
}

@Composable fun TextSkeleton(modifier: Modifier = Modifier, lines: Int = 2, lineHeight: androidx.compose.ui.unit.Dp = 14.dp) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        repeat(lines) { index ->
            Box(Modifier.fillMaxWidth(if (index == lines - 1 && lines > 1) .6f else 1f).height(lineHeight).shimmer(RoundedCornerShape(4.dp)))
        }
    }
}
