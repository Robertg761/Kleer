// Desktop override of app/src/main/java/app/kleer/ui/Billboard.kt: Coil 3 (multiplatform) instead of Coil 2; Skia pixels for the dark-logo check.
package app.kleer.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.SingletonImageLoader
import coil3.toBitmap
import coil3.Image
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.size.Precision
import coil3.size.Scale
import coil3.size.Size
import app.kleer.core.LibraryEntry
import app.kleer.core.MediaItem

/**
 * One title as the home billboard shows it. Built from a catalog [MediaItem] or, for Continue Watching,
 * from a [LibraryEntry]; [resume] being non-null turns the primary action into Resume.
 */
@Immutable data class HeroTitle(
    val key: String, val id: String, val type: String, val name: String,
    val backdrop: String?, val poster: String?, val logo: String?, val synopsis: String?,
    val facts: MetaFacts, val eyebrow: String?, val resume: LibraryEntry? = null)

private val YearPattern = Regex("""\d{4}""")

internal fun MediaItem.toHero(eyebrow: String?): HeroTitle = HeroTitle(
    key = "$type:$id", id = id, type = type, name = name.trim().ifEmpty { "Untitled" },
    backdrop = background, poster = poster, logo = logo, synopsis = description?.takeIf { it.isNotBlank() },
    facts = MetaFacts(year = releaseInfo?.let { YearPattern.find(it)?.value }, runtime = formatRuntime(runtime),
        rating = rating, genres = genres, kind = if (type == "series") "Series" else null),
    eyebrow = eyebrow)

/**
 * Match AsyncImage's Crop settings when preloading. The execute() defaults (FIT/EXACT) would decode
 * a portrait twice or enlarge a small source just to put it in the cache.
 */
internal fun heroRequest(context: coil3.PlatformContext, url: String, size: Size): ImageRequest =
    ImageRequest.Builder(context).data(url).size(size).scale(Scale.FILL).precision(Precision.INEXACT)
        .diskCachePolicy(CachePolicy.DISABLED).build()

/**
 * Backdrop that changes only once the next image is decoded, so a rotation or a focus change crossfades two
 * finished pictures and never shows a loading shimmer through the outgoing one.
 */
@Composable private fun rememberPreloaded(art: String?, size: Size): String? {
    val context = LocalPlatformContext.current
    var shown by remember { mutableStateOf(art) }
    LaunchedEffect(context, art, size) {
        if (art != shown) {
            // A picture that does not load leaves the one on screen in place rather than an empty frame.
            if (art == null || SingletonImageLoader.get(context).execute(heroRequest(context, art, size)) is SuccessResult) shown = art
        }
    }
    return shown
}

/** One slow push-in per picture that settles and then holds, so an idle billboard stops drawing frames. */
private const val KenBurnsMs = 7_000

@Composable private fun KenBurns(enabled: Boolean, content: @Composable () -> Unit) {
    if (!enabled) {
        content()
        return
    }
    val progress = remember { Animatable(0f) }
    LaunchedEffect(progress) { progress.animateTo(1f, tween(KenBurnsMs, easing = Motion.Decelerate)) }
    Box(Modifier.fillMaxSize().graphicsLayer {
        val scale = 1.04f + .05f * progress.value
        scaleX = scale; scaleY = scale
        translationX = -size.width * .012f * progress.value
        transformOrigin = TransformOrigin(.7f, .4f)
    }) { content() }
}

/**
 * Full-bleed billboard picture. No rounded box and no scrim: the caller layers [CinemaScrims] on top so the
 * moving layer stays the image alone.
 */
@Composable fun HeroBackdrop(art: String?, modifier: Modifier = Modifier, kenBurns: Boolean = false,
    alignment: Alignment = Alignment.CenterEnd, fadeMs: Int = Motion.Billboard, size: Size = Size(1600, 900)) {
    val motion = LocalMotion.current
    val context = LocalPlatformContext.current
    val url = rememberPreloaded(art, size)
    // The push-in scales past the picture's own bounds; never let it spill over the shelves below.
    AnimatedContent(url, modifier.clipToBounds(), label = "hero backdrop", transitionSpec = {
        // Incoming fades over a fully opaque outgoing picture; the outgoing one is removed afterwards.
        fadeIn(motion.tween(fadeMs, easing = Motion.Standard)) togetherWith fadeOut(motion.tween(1, delay = fadeMs))
    }) { current ->
        if (current == null) Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(CinemaColors.Surface2, CinemaColors.Canvas))))
        else KenBurns(kenBurns && !motion.reduced) {
            val request = remember(context, current, size) { heroRequest(context, current, size) }
            AsyncImage(request, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = alignment)
        }
    }
}

/** True when the opaque pixels of a logo are mostly near-black, which a dark billboard scrim would swallow. */
private fun isDarkLogo(image: Image): Boolean {
    val bitmap = runCatching { image.toBitmap() }.getOrNull() ?: return false
    if (bitmap.width == 0 || bitmap.height == 0) return false
    var weight = 0.0
    var luma = 0.0
    // A 24×24 sample grid, like the Android version's scaled copy.
    for (row in 0 until 24) for (column in 0 until 24) {
        val p = bitmap.getColor(column * bitmap.width / 24, row * bitmap.height / 24)
        val alpha = (p ushr 24) and 0xFF
        if (alpha < 96) continue
        val y = (.299 * ((p shr 16) and 0xFF) + .587 * ((p shr 8) and 0xFF) + .114 * (p and 0xFF)) / 255.0
        weight += alpha; luma += y * alpha
    }
    return weight > 8 * 255 && luma / weight < .30
}

/**
 * Logo picture. A near-black logo is drawn as a white silhouette (same alpha, light colour) so it never
 * disappears into the scrim; every other logo keeps its own colours.
 */
@Composable private fun HeroLogo(url: String, modifier: Modifier, alignment: Alignment, onReady: () -> Unit, onFailed: () -> Unit) {
    var dark by remember(url) { mutableStateOf(false) }
    val context = LocalPlatformContext.current
    val request = remember(context, url) { ImageRequest.Builder(context).data(url).diskCachePolicy(CachePolicy.DISABLED).build() }
    AsyncImage(request, null, modifier, contentScale = ContentScale.Fit, alignment = alignment,
        colorFilter = if (dark) ColorFilter.tint(Color.White, BlendMode.SrcIn) else null,
        onSuccess = { result -> dark = isDarkLogo(result.result.image); onReady() }, onError = { onFailed() })
}

/** Title treatment: the logo once it has loaded, the display title until then and whenever it never does. */
@Composable private fun HeroTitleOrLogo(hero: HeroTitle, centered: Boolean, maxLines: Int, logoWidth: Dp, logoHeight: Dp) {
    val motion = LocalMotion.current
    var ready by remember(hero.logo) { mutableStateOf(false) }
    var failed by remember(hero.logo) { mutableStateOf(false) }
    val logoAlpha by animateFloatAsState(if (ready) 1f else 0f, motion.tween(Motion.Medium), label = "logo")
    val reserve = hero.logo != null && !failed
    Box(Modifier.then(if (reserve) Modifier.height(logoHeight) else Modifier),
        contentAlignment = if (centered) Alignment.BottomCenter else Alignment.BottomStart) {
        CinemaText(hero.name, Modifier.graphicsLayer { alpha = 1f - logoAlpha }, style = CinemaStyle.Display,
            maxLines = if (reserve) 1 else maxLines, textAlign = if (centered) TextAlign.Center else null)
        if (hero.logo != null && !failed) HeroLogo(hero.logo,
            Modifier.size(logoWidth, logoHeight).graphicsLayer { alpha = logoAlpha }.clearAndSetSemantics { },
            if (centered) Alignment.BottomCenter else Alignment.BottomStart, onReady = { ready = true }, onFailed = { failed = true })
    }
}

/**
 * A synopsis short enough to show whole: it ends at a sentence or, failing that, at a whole word, never in the
 * middle of one. The text view still ellipsizes if a narrow screen cannot fit it.
 */
internal fun heroSynopsis(text: String, maxChars: Int): String {
    val clean = text.replace(Regex("""\s+"""), " ").trim()
    if (clean.length <= maxChars) return clean
    val window = clean.substring(0, maxChars)
    val sentence = window.lastIndexOfAny(charArrayOf('.', '!', '?'))
    if (sentence >= maxChars * 40 / 100) return window.substring(0, sentence + 1)
    val space = window.lastIndexOf(' ')
    val cut = if (space > maxChars / 2) window.substring(0, space) else window
    return cut.trimEnd(' ', ',', ';', ':', '-', '\u2013', '\u2014', '.') + "\u2026"
}

@Composable private fun HeroCopyBody(title: HeroTitle, centered: Boolean, titleLines: Int, synopsisLines: Int, synopsisChars: Int,
    logoWidth: Dp, logoHeight: Dp, showSynopsis: Boolean) {
    Column(Modifier.then(if (centered) Modifier.fillMaxWidth() else Modifier), verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start) {
        title.eyebrow?.let { CinemaText(it.uppercase(), style = CinemaStyle.LabelS, color = CinemaColors.Accent, maxLines = 1) }
        HeroTitleOrLogo(title, centered, titleLines, logoWidth, logoHeight)
        if (title.facts != MetaFacts()) MetadataLine(title.facts)
        val synopsis = remember(title.synopsis, synopsisChars) { title.synopsis?.let { heroSynopsis(it, synopsisChars) } }
        if (showSynopsis && synopsis != null) CinemaText(synopsis, style = CinemaStyle.BodyL,
            color = CinemaColors.TextSecondary, maxLines = synopsisLines, textAlign = if (centered) TextAlign.Center else null)
    }
}

/**
 * Eyebrow, title or logo, metadata and synopsis for one billboard title. With [animate] the copy swaps with a
 * short rise and fade (TV, where the hero follows focus); without it the copy is static so a pager can carry it
 * along with its picture.
 */
@Composable fun HeroCopy(hero: HeroTitle, modifier: Modifier = Modifier, centered: Boolean = false, titleLines: Int = 2,
    synopsisLines: Int = 2, logoWidth: Dp = 300.dp, logoHeight: Dp = 72.dp, showSynopsis: Boolean = true,
    animate: Boolean = true, synopsisChars: Int = 120) {
    if (!animate) {
        Box(modifier) { HeroCopyBody(hero, centered, titleLines, synopsisLines, synopsisChars, logoWidth, logoHeight, showSynopsis) }
        return
    }
    val motion = LocalMotion.current
    val rise = with(androidx.compose.ui.platform.LocalDensity.current) { 14.dp.roundToPx() }
    AnimatedContent(hero, modifier, label = "hero copy", contentAlignment = if (centered) Alignment.BottomCenter else Alignment.BottomStart,
        contentKey = { it.key }, transitionSpec = {
            (fadeIn(motion.tween(Motion.Long, Motion.Short, Motion.Decelerate)) +
                slideInVertically(motion.tween(Motion.Long, Motion.Short, Motion.Decelerate)) { if (motion.reduced) 0 else rise }) togetherWith
                fadeOut(motion.tween(Motion.Short, easing = Motion.Linear)) using SizeTransform(clip = false) { _, _ -> androidx.compose.animation.core.snap() }
        }) { title ->
        HeroCopyBody(title, centered, titleLines, synopsisLines, synopsisChars, logoWidth, logoHeight, showSynopsis)
    }
}

/** Decorative pager dots: the active one stretches into a pill. Not focusable, not announced. */
@Composable fun BillboardDots(count: Int, selected: Int, modifier: Modifier = Modifier) {
    val motion = LocalMotion.current
    Row(modifier.clearAndSetSemantics { }, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        repeat(count) { index ->
            val active = index == selected
            val width by animateDpAsState(if (active) 18.dp else 6.dp, motion.tween(Motion.Medium), label = "dot width")
            val color by animateColorAsState(if (active) CinemaColors.Accent else Color.White.copy(alpha = .38f), motion.tween(Motion.Medium), label = "dot color")
            Box(Modifier.size(width, 6.dp).clip(CinemaShapes.Pill).background(color))
        }
    }
}
