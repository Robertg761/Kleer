@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package app.kleer.browse

import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.layout.layout
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.ui.unit.IntSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.lazy.LazyListState
import app.kleer.core.MediaItem
import app.kleer.core.SafeDiagnostics
import app.kleer.core.VideoInfo
import app.kleer.ui.*

/** Merged text for tests and screen readers that look a control up by its visible name. */
internal fun Modifier.lookupText(label: String) = semantics { text = AnnotatedString(SafeDiagnostics.displayText(label)) }

/**
 * Full-bleed title artwork behind the lazy list. It reads the list scroll offset in the layer block only, so
 * parallax never recomposes: the art drifts at 40 percent of content speed and fades as the header leaves.
 */
@Composable internal fun DetailBackdrop(url: String?, name: String, loading: Boolean, listState: LazyListState?,
    heightFraction: Float, modifier: Modifier = Modifier) {
    val tv = LocalTelevision.current
    val reduced = LocalMotion.current.reduced
    Box(modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().fillMaxHeight(heightFraction).graphicsLayer {
            val offset = when {
                listState == null -> 0f
                listState.firstVisibleItemIndex == 0 -> listState.firstVisibleItemScrollOffset.toFloat()
                else -> size.height
            }
            if (!reduced) translationY = -offset * 0.4f
            alpha = (1f - offset / (size.height * 0.9f)).coerceIn(0f, 1f)
        }) {
            if (loading) Box(Modifier.matchParentSize().shimmer(RectangleShape))
            else CinemaArtwork(url, name, Modifier.matchParentSize(), shape = RectangleShape, showName = false,
                alignment = Alignment.TopCenter)
            Box(Modifier.matchParentSize().cachedLayer()) {
                if (tv) Box(Modifier.matchParentSize().background(CinemaScrims.detailStart))
                Box(Modifier.matchParentSize().background(CinemaScrims.detailBottom))
                if (!tv) Box(Modifier.matchParentSize().background(CinemaScrims.topBar))
            }
        }
    }
}

/**
 * Compose's TV default pivots every focused child to 30% from the top, which dragged the details hero's buttons
 * up and cut its art. Here a child already in view stays put, one below the fold pivots as before, and one above
 * lands low on the screen, so going back up to the actions shows the whole hero again.
 */
internal class DetailScrollSpec(private val hidden: Float = 0f, reduced: Boolean = false) : BringIntoViewSpec {
    /**
     * Compose's default spring settles a whole-row move in about 150 ms, which on the TV read as a jump from the season
     * chips to an episode and from one episode to the next. A softer spring (about 300 ms) glides there; being a spring,
     * a second press mid-glide carries its speed on instead of restarting it.
     */
    override val scrollAnimationSpec: androidx.compose.animation.core.AnimationSpec<Float> =
        if (reduced) androidx.compose.animation.core.snap()
        else androidx.compose.animation.core.spring(dampingRatio = 1f, stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow)

    /** [hidden] is how much of the list's height lies below the screen's edge (see [DetailLookahead]). */
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val visible = (containerSize - hidden).coerceAtLeast(size)
        // TV buttons grow to 105% around their centre after focus moves. Leave the extra 2.5%
        // at either edge so a button flush with the viewport doesn't lose its top or bottom.
        val edge = minOf(kotlin.math.ceil(size * .025f), (visible - size) / 2)
        return when {
            offset >= 0f && offset + size <= visible -> offset - offset.coerceIn(edge, visible - size - edge)
            offset >= 0f -> offset - visible * .3f
            else -> offset + size - visible * .8f
        }
    }
}
internal val DetailScroll = DetailScrollSpec()

/**
 * How far a television list is laid out past the bottom of the screen. Focus search can only go to what is laid out:
 * a row below the screen's edge was composed on the spot when Down was pressed, and a nested horizontal row then handed
 * focus to a card at its far edge instead of its first. Measured this much taller (the excess clipped), the next row
 * is always placed. The list adds the same to its end padding, so its last row still scrolls into view.
 */
internal val DetailLookahead = 300.dp

/** Lays the list out [extra] taller than the space it is given, clipped to that space. */
internal fun Modifier.lookahead(extra: androidx.compose.ui.unit.Dp): Modifier = clipToBounds().layout { measurable, constraints ->
    if (!constraints.hasBoundedHeight) return@layout measurable.measure(constraints).let { layout(it.width, it.height) { it.place(0, 0) } }
    val tall = constraints.maxHeight + extra.roundToPx()
    val placeable = measurable.measure(constraints.copy(minHeight = tall, maxHeight = tall))
    layout(placeable.width, constraints.maxHeight) { placeable.place(0, 0) }
}

/** Compact glass pill with an arrow. The visible text stays "Back" (or a caller label) for tests and focus lookups. */
@Composable internal fun BackPill(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    CinemaButton(label, onClick, modifier, variant = ButtonVariant.Glass, size = ButtonSize.Compact,
        icon = Icons.AutoMirrored.Filled.ArrowBack)
}

/**
 * Title treatment: the logo when it loads, otherwise the headline. Both stay composed so the layout does not
 * jump and the title text remains in the accessibility tree.
 */
@Composable internal fun TitleBlock(name: String, logo: String?, modifier: Modifier = Modifier) {
    val tv = LocalTelevision.current
    var logoReady by remember(logo) { mutableStateOf(false) }
    Box(modifier.fillMaxWidth()) {
        CinemaText(name, Modifier.graphicsLayer { alpha = if (logoReady) 0f else 1f }, style = CinemaStyle.Headline,
            maxLines = 2, semanticHeading = true)
        // A TV logo is capped at 72dp: taller, it pushed the hero's actions off the bottom of the screen.
        if (logo != null) CinemaArtwork(logo, name, Modifier.fillMaxWidth(if (tv) .8f else 1f).height(if (tv) 72.dp else 64.dp)
            .graphicsLayer { alpha = if (logoReady) 1f else 0f }, shape = RectangleShape, showName = false,
            alignment = Alignment.CenterStart, fit = true, onReady = { logoReady = true })
    }
}

/** Facts for [MetadataLine] straight from the title payload. */
internal fun metaFacts(media: MediaItem): MetaFacts = MetaFacts(
    year = media.releaseInfo, runtime = formatRuntime(media.runtime), rating = media.rating,
    genres = media.genres,
    kind = when (media.type.lowercase()) {
        "series" -> "Series"; "movie" -> "Movie"
        else -> media.type.replaceFirstChar { it.uppercase() }.takeIf { it.isNotBlank() }
    })

@Composable internal fun Synopsis(text: String, title: String, expanded: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    var overflows by remember(text) { mutableStateOf(false) }
    val type = LocalCinemaType.current
    val motion = LocalMotion.current
    // TV: the opened text puts its button above itself. Below, the focused "Show less" was pushed under the screen's
    // edge by the text it had just opened. It is placed, not composed, there, so it stays the same focused control.
    val buttonFirst = LocalTelevision.current && expanded
    androidx.compose.ui.layout.Layout({
        androidx.compose.material3.Text(SafeDiagnostics.displayText(text), color = CinemaColors.TextSecondary, style = type.bodyL,
            maxLines = if (expanded) Int.MAX_VALUE else 3, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            onTextLayout = { layout -> if (!expanded) overflows = layout.hasVisualOverflow })
        if (expanded || overflows) CinemaButton(if (expanded) "Show less" else "Read more", onToggle,
            Modifier.actionDescription(if (expanded) "Show less synopsis for $title" else "Read full synopsis for $title"),
            variant = ButtonVariant.Ghost, size = ButtonSize.Compact,
            trailingIcon = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown)
    }, modifier.animateContentSize(motion.spring(spring<IntSize>(Spring.DampingRatioNoBouncy, Spring.StiffnessMediumLow)))) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val body = measurables[0].measure(loose)
        val button = measurables.getOrNull(1)?.measure(loose)
        val gap = if (button != null) 4.dp.roundToPx() else 0
        val width = maxOf(body.width, button?.width ?: 0).coerceAtLeast(constraints.minWidth)
        layout(width, body.height + gap + (button?.height ?: 0)) {
            if (buttonFirst && button != null) { button.place(0, 0); body.place(0, button.height + gap) }
            else { body.place(0, 0); button?.place(0, body.height + gap) }
        }
    }
}

/** "Starring A, B, C" and "Director X" in quiet text. */
@Composable internal fun CreditsLine(media: MediaItem, modifier: Modifier = Modifier) {
    val cast = media.cast.take(4)
    val directors = media.directors.take(2)
    if (cast.isEmpty() && directors.isEmpty()) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (cast.isNotEmpty()) CinemaText("Starring ${cast.joinToString(", ")}", style = CinemaStyle.BodyS,
            color = CinemaColors.TextTertiary, maxLines = 2)
        if (directors.isNotEmpty()) CinemaText("Director ${directors.joinToString(", ")}", style = CinemaStyle.BodyS,
            color = CinemaColors.TextTertiary, maxLines = 1)
    }
}

/** Skeleton of the real hero: title, metadata, actions and synopsis, with the status caption kept as live text. */
@Composable internal fun HeroSkeleton(status: String?, modifier: Modifier = Modifier) {
    val tv = LocalTelevision.current
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.fillMaxWidth(if (tv) .38f else .7f).height(if (tv) 40.dp else 34.dp).shimmer(CinemaShapes.S))
        Box(Modifier.fillMaxWidth(if (tv) .26f else .5f).height(18.dp).shimmer(CinemaShapes.Xs))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.width(if (tv) 190.dp else 170.dp).height(if (tv) 54.dp else 52.dp).shimmer(CinemaShapes.Pill))
            Box(Modifier.width(120.dp).height(if (tv) 46.dp else 48.dp).shimmer(CinemaShapes.Pill))
        }
        TextSkeleton(Modifier.fillMaxWidth(if (tv) .6f else 1f), lines = 3, lineHeight = 16.dp)
        if (status != null) CinemaText(status, Modifier.browseStatus(), style = CinemaStyle.Caption, color = CinemaColors.TextTertiary)
    }
}

/** Compact primary-style play glyph used on thumbnails. */
@Composable private fun PlayDisc(modifier: Modifier = Modifier) {
    Box(modifier.size(36.dp).clip(CinemaShapes.Circle).background(Color.Black.copy(alpha = .55f)), contentAlignment = Alignment.Center) {
        Icon(Icons.Default.PlayArrow, null, Modifier.size(22.dp), tint = Color.White)
    }
}

/**
 * One focusable episode card: 16:9 still, "E3 · Title", air date and runtime, a two-line overview and a progress
 * bar when partly watched. Focus is a lifted Surface3 card with an accent ring (no white slab), so the still and
 * the text keep their colors. [lookupLabel] is merged as text so the long episode label stays findable.
 */
/** Small tick over an episode's artwork once the library has it as watched. */
@Composable private fun WatchedTick(modifier: Modifier = Modifier) {
    Box(modifier.size(22.dp).clip(androidx.compose.foundation.shape.CircleShape).background(CinemaColors.Accent), contentAlignment = Alignment.Center) {
        CinemaText("\u2713", style = CinemaStyle.Caption, color = CinemaColors.OnAccent)
    }
}

@Composable internal fun EpisodeCard(title: String, lookupLabel: String, art: String?, airDate: String?, overview: String?,
    progress: Float?, resumeText: String?, onClick: () -> Unit, modifier: Modifier = Modifier, runtime: String? = null,
    watched: Boolean = false, onToggleWatched: (() -> Unit)? = null, onHold: (() -> Unit)? = onToggleWatched) {
    val tv = LocalTelevision.current
    val state = rememberControlState()
    val focusedTv = state.focused && tv
    val protected = !watched && app.kleer.features.preference(app.kleer.features.Comfort.spoilers)
    val thumbWidth: Dp = if (tv) 208.dp else 124.dp
    Row(modifier.fillMaxWidth().lookupText(lookupLabel)
        .cinemaControl(state, CinemaShapes.L, if (focusedTv) CinemaColors.Surface3 else CinemaColors.Surface1.copy(alpha = .82f),
            null, true, Role.Button, null, onClick, focusScale = 1.02f, glow = false, onLongClick = onHold,
            onLongClickLabel = if (watched) "Mark unwatched" else "Mark watched")
        .then(if (focusedTv) Modifier.border(2.dp, CinemaColors.Accent, CinemaShapes.L) else Modifier)
        .padding(if (tv) 10.dp else 8.dp),
        horizontalArrangement = Arrangement.spacedBy(if (tv) 16.dp else 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(thumbWidth).aspectRatio(16f / 9f).clip(CinemaShapes.M)) {
            if (protected) CinemaText("Hidden", Modifier.align(Alignment.Center), muted = true)
            else CinemaArtwork(art, title, Modifier.matchParentSize(), showName = false, contentScale = ContentScale.Crop)
            if (focusedTv) PlayDisc(Modifier.align(Alignment.Center))
            if (watched) WatchedTick(Modifier.align(Alignment.TopEnd).padding(6.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            CinemaText(title, style = CinemaStyle.TitleS, color = CinemaColors.TextPrimary, maxLines = 2)
            val facts = listOfNotNull(airDate, runtime, resumeText
                ?: "Watched".takeIf { watched })
            if (facts.isNotEmpty()) CinemaText(facts.joinToString("  ·  "), style = CinemaStyle.Caption,
                color = if (resumeText != null) CinemaColors.Accent else CinemaColors.TextSecondary, maxLines = 1)
            if (!protected && !overview.isNullOrBlank()) CinemaText(overview, style = CinemaStyle.BodyS, color = CinemaColors.TextSecondary,
                maxLines = if (tv) 3 else 2)
            if (progress != null) ArtworkProgress(progress, Modifier.padding(top = 4.dp), height = 3.dp)
        }
        // On a touch screen the tick is a visible button too, so a long press is not the only way to it. (The remote
        // holds OK on the card: a second stop in each row would only lengthen the walk down the list.)
        if (!tv && onToggleWatched != null) CinemaIconButton(watchedIcon(watched),
            if (watched) "Mark $lookupLabel unwatched" else "Mark $lookupLabel watched", onToggleWatched,
            variant = if (watched) ButtonVariant.Secondary else ButtonVariant.Ghost, size = ButtonSize.Compact)
    }
}

/** TV: Right stops at this control, the last of its row. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal fun Modifier.rowEnd(): Modifier = focusProperties { right = androidx.compose.ui.focus.FocusRequester.Cancel }

/** TV: Left and Right stay inside this row. At its ends they did what geometry found: another row, or "Back". */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal fun Modifier.rowStopsAtEnds(): Modifier = focusProperties {
    exit = {
        if (it == androidx.compose.ui.focus.FocusDirection.Left || it == androidx.compose.ui.focus.FocusDirection.Right)
            androidx.compose.ui.focus.FocusRequester.Cancel
        else androidx.compose.ui.focus.FocusRequester.Default
    }
}

/**
 * Right from the last poster of a grid row stays put. With nothing to its right, focus search took the nearest control
 * anywhere to the right, such as a filter chip above the grid. ([index] counts from a row's start.)
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal fun gridRowEnd(index: Int, count: Int, columns: Int): Modifier =
    if (index % columns.coerceAtLeast(1) == columns - 1 || index == count - 1)
        Modifier.focusProperties { right = androidx.compose.ui.focus.FocusRequester.Cancel } else Modifier
