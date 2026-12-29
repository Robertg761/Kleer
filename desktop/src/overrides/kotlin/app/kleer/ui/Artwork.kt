// Desktop override of app/src/main/java/app/kleer/ui/Artwork.kt: Coil 3 (multiplatform) instead of Coil 2.
package app.kleer.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animate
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
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.compose.setSingletonImageLoaderFactory
import coil3.decode.DataSource
import coil3.request.CachePolicy
import coil3.request.ImageRequest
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
    // The theme wraps the whole desktop window, before any artwork (including player logos) is requested.
    setSingletonImageLoaderFactory { artworkLoaderBuilder(it).build() }
    val clock = remember { ShimmerClock() }
    LaunchedEffect(clock) {
        snapshotFlow { clock.users > 0 }.collectLatest { active ->
            if (active) while (true) androidx.compose.animation.core.withInfiniteAnimationFrameNanos { clock.phase = ((it / 1_000_000L) % 1500L) / 1500f * 3f - 1f }
        }
    }
    CompositionLocalProvider(LocalShimmerClock provides clock, content = content)
}

/** Skeleton sweep. Animated value is read only in the draw phase; reduced motion shows a static tone. */
fun Modifier.shimmer(shape: Shape = CinemaShapes.Card): Modifier = clip(shape).shimmerSweep()

private fun Modifier.shimmerSweep(): Modifier = composed {
    if (LocalMotion.current.reduced) return@composed background(CinemaColors.Surface1)
    val shared = LocalShimmerClock.current
    if (shared != null) DisposableEffect(shared) { shared.users++; onDispose { shared.users-- } }
    val own = if (shared != null) null else rememberInfiniteTransition(label = "shimmer")
        .animateFloat(-1f, 2f, infiniteRepeatable(tween(1500, easing = LinearEasing), RepeatMode.Restart), label = "sweep")
    drawWithCache {
        val sweep = Brush.linearGradient(listOf(Color.Transparent, CinemaColors.Surface3.copy(alpha = .9f), Color.Transparent),
            start = Offset(-size.width * .5f, 0f), end = Offset(size.width * .5f, size.height * .35f))
        onDrawBehind {
            drawRect(CinemaColors.Surface1)
            val p = own?.value ?: shared?.phase ?: return@onDrawBehind
            val x = p * size.width
            // Translate the cached shader, keeping the rectangle on the card.
            translate(left = x) { drawRect(sweep, topLeft = Offset(-x, 0f), size = size) }
        }
    }
}

private enum class ArtState { Loading, Ready, FadeIn, Failed }

private val fallbackHues = listOf(Color(0xFF16323A), Color(0xFF2A2440), Color(0xFF3A2622),
    Color(0xFF1D3326), Color(0xFF2C2F45), Color(0xFF3B2A35))

/** Deterministic, calm tint per title for a card without artwork. */
private fun fallbackBrush(name: String): Brush {
    val base = fallbackHues[(name.hashCode() % fallbackHues.size).absoluteValue]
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
    var opacity by remember(url) { mutableFloatStateOf(1f) }
    val motion = LocalMotion.current
    // Clip once. During the reveal only the image is drawn, so its alpha needs no extra offscreen surface.
    Box(modifier.graphicsLayer {
        this.shape = shape
        clip = true
        alpha = opacity
        compositingStrategy = CompositingStrategy.ModulateAlpha
    }.then(if (state == ArtState.Loading) Modifier.shimmerSweep() else Modifier), contentAlignment = Alignment.Center) {
        if (state == ArtState.Failed) {
            Box(Modifier.matchParentSize().background(remember(name) { fallbackBrush(name) }))
            if (showName) CinemaText(name.trim().ifEmpty { "Untitled" }, Modifier.padding(12.dp), style = CinemaStyle.TitleS,
                color = CinemaColors.TextPrimary.copy(alpha = .86f), textAlign = TextAlign.Center, maxLines = 4)
        }
        if (!url.isNullOrBlank()) {
            val context = LocalPlatformContext.current
            val request = remember(context, url) { ImageRequest.Builder(context).data(url).diskCachePolicy(CachePolicy.DISABLED).build() }
            AsyncImage(request, null, Modifier.matchParentSize(), contentScale = if (fit) ContentScale.Fit else contentScale,
                alignment = alignment, clipToBounds = false,
                onSuccess = { result ->
                    val fade = state == ArtState.Loading && result.result.dataSource != DataSource.MEMORY_CACHE && !motion.reduced
                    opacity = if (fade) 0f else 1f
                    state = if (fade) ArtState.FadeIn else ArtState.Ready
                    onReady()
                }, onError = { opacity = 1f; state = ArtState.Failed; onFailed() })
        }
        if (state == ArtState.FadeIn) LaunchedEffect(url) {
            animate(0f, 1f, animationSpec = motion.tween(Motion.Medium, easing = Motion.Decelerate)) { value, _ -> opacity = value }
            state = ArtState.Ready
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
