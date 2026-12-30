package app.kleer.ui

import androidx.compose.foundation.combinedClickable

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import kotlinx.coroutines.delay
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.kleer.core.SafeDiagnostics

/**
 * Artwork focus: spring lift, accent ring and an accent glow. Rows must pad by [CinemaMetrics.focusBleed] so the
 * lift and ring are never clipped. The ring stays brand mint: device tests sample it by color.
 * The mouse gets a smaller lift and a white edge, leaving the mint ring for keyboard focus.
 */
@Composable fun Modifier.artworkFocus(focused: Boolean, interaction: InteractionSource, shape: androidx.compose.ui.graphics.Shape = CinemaShapes.Card,
    scale: Float = cinemaMetrics().focusScale): Modifier {
    val motion = LocalMotion.current
    val hover = if (LocalDesktopHover.current) interaction.hoverAmount() else null
    val lift by animateFloatAsState(if (focused) 1f else 0f,
        if (motion.reduced) androidx.compose.animation.core.snap() else motion.tween(150, easing = Motion.Decelerate), label = "lift")
    val tv = LocalTelevision.current
    return this
        .graphicsLayer {
            val s = if (motion.reduced) 1f else 1f + (scale - 1f) * maxOf(lift, (hover?.value ?: 0f) * .6f)
            scaleX = s; scaleY = s
        }
        .then(if (focused && tv) Modifier.shadow(CinemaElevation.FocusGlow, shape, clip = false,
            ambientColor = CinemaColors.Accent, spotColor = CinemaColors.Accent) else Modifier)
        .drawBehind {
            // A halo ring just outside the artwork edge, so it never covers the image.
            if (focused || lift > 0.01f) {
                val stroke = 3.dp.toPx()
                val gap = 3.dp.toPx()
                drawOutline(focusRingOutline(shape, size, gap, layoutDirection, this),
                    CinemaColors.FocusRing.copy(alpha = if (focused) 1f else lift.coerceIn(0f, 1f)), style = Stroke(stroke))
            }
        }
        .then(if (hover == null) Modifier else Modifier.drawWithContent {
            drawContent()
            val amount = hover.value
            if (amount > 0f) {
                val edge = shape.createOutline(size, layoutDirection, this)
                if (tv) drawOutline(edge, Color.White, alpha = .07f * amount)
                if (!focused) drawOutline(edge, Color.White, alpha = .8f * amount, style = Stroke(2.dp.toPx()))
            }
        })
}

/**
 * The focus ring's outline: [shape] grown by [gap] on every side, with each corner radius grown by the same gap so the
 * ring stays concentric with the artwork's own corners (a 16dp tile gets a 16dp + gap ring, a 12dp card 12dp + gap).
 */
internal fun focusRingOutline(shape: androidx.compose.ui.graphics.Shape, size: androidx.compose.ui.geometry.Size, gap: Float,
    layoutDirection: androidx.compose.ui.unit.LayoutDirection, density: androidx.compose.ui.unit.Density): androidx.compose.ui.graphics.Outline {
    fun CornerRadius.grown() = if (x <= 0f && y <= 0f) this else CornerRadius(x + gap, y + gap)
    return when (val outline = shape.createOutline(size, layoutDirection, density)) {
        is androidx.compose.ui.graphics.Outline.Rectangle -> androidx.compose.ui.graphics.Outline.Rectangle(outline.rect.inflate(gap))
        is androidx.compose.ui.graphics.Outline.Rounded -> outline.roundRect.let { r ->
            androidx.compose.ui.graphics.Outline.Rounded(androidx.compose.ui.geometry.RoundRect(
                r.left - gap, r.top - gap, r.right + gap, r.bottom + gap,
                r.topLeftCornerRadius.grown(), r.topRightCornerRadius.grown(),
                r.bottomRightCornerRadius.grown(), r.bottomLeftCornerRadius.grown()))
        }
        is androidx.compose.ui.graphics.Outline.Generic -> androidx.compose.ui.graphics.Outline.Generic(
            androidx.compose.ui.graphics.Path().apply {
                addPath(shape.createOutline(androidx.compose.ui.geometry.Size(size.width + gap * 2, size.height + gap * 2), layoutDirection, density)
                    .let { (it as? androidx.compose.ui.graphics.Outline.Generic)?.path ?: outline.path },
                    androidx.compose.ui.geometry.Offset(-gap, -gap))
            })
    }
}

/**
 * On a television, makes a block of information under the screen's last control a focus stop, ringed while focused,
 * so the remote can scroll down to it: a list only scrolls as far as focus goes, and text with no control below it
 * (the version line, a title's About) was otherwise never brought on screen. OK on it does nothing. Off a television
 * it changes nothing. Only the last block needs it: bringing it into view shows whatever lies between.
 */
@Composable fun Modifier.tvReadingStop(shape: androidx.compose.ui.graphics.Shape = CinemaShapes.M, enabled: Boolean = true): Modifier {
    if (!LocalTelevision.current || !enabled) return this
    var focused by remember { mutableStateOf(false) }
    return this
        .focusTrail()
        .onFocusChanged { focused = it.isFocused }
        // Drawn just outside the block, like the artwork ring, so the text keeps its place on the page's gutter.
        .drawBehind {
            if (focused) drawOutline(focusRingOutline(shape, size, 8.dp.toPx(), layoutDirection, this), CinemaColors.FocusRing,
                style = androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx()))
        }
        .focusable()
}

/** Thin progress bar drawn inside the bottom of artwork. */
@Composable fun ArtworkProgress(progress: Float, modifier: Modifier = Modifier, height: Dp = 4.dp) {
    Box(modifier.fillMaxWidth().height(height).clip(RoundedCornerShape(50)).background(CinemaColors.ProgressTrack)) {
        Box(Modifier.fillMaxWidth(progress.coerceIn(0f, 1f)).fillMaxHeight().clip(RoundedCornerShape(50)).background(CinemaColors.Accent))
    }
}

/**
 * 2:3 poster. The card is the art: no box beneath it. [showTitle] renders a one-line title and caption under
 * the art (search, library); shelves on TV leave titles to the focused-title header instead.
 * Semantics: the whole card is one button named by its title.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable fun PosterCard(title: String, art: String?, onClick: () -> Unit, modifier: Modifier = Modifier,
    width: Dp = cinemaMetrics().posterWidth, caption: String? = null, progress: Float? = null, watched: Boolean = false,
    badge: String? = null, showTitle: Boolean = !LocalTelevision.current, externalTitle: Boolean = false, actions: (() -> Unit)? = null, onFocus: (Boolean) -> Unit = {}) {
    val tv = LocalTelevision.current
    val name = title.trim().ifEmpty { "Untitled" }
    var focused by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val bleed = cinemaMetrics().focusBleed
    Column(modifier.width(width + bleed * 2)
        .focusTrail()
        .onFocusChanged { focused = it.isFocused; onFocus(it.isFocused) }
        .semantics(mergeDescendants = true) { contentDescription = SafeDiagnostics.displayText(name) }
        // The click target includes the bleed so bring-into-view keeps the scaled ring visible.
        .then(if (tv && actions != null) Modifier.holdToAct(true, onClick, actions) else Modifier)
        .actionCursor()
        .combinedClickable(interactionSource = interaction, indication = null, role = Role.Button,
            onLongClickLabel = actions?.let { "Title actions" }, onLongClick = actions, onClick = onClick)
        .padding(horizontal = bleed, vertical = bleed),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).artworkFocus(focused, interaction)
            .then(if (tv) Modifier else Modifier.clip(CinemaShapes.Card).indication(interaction, LocalIndication.current))) {
            CinemaArtwork(art, name, Modifier.matchParentSize(), showName = !showTitle && !externalTitle)
            if (art.isNullOrBlank() && (showTitle || externalTitle)) Icon(KleerIcons.VideoLibrary, null,
                Modifier.align(Alignment.Center).size(32.dp), tint = CinemaColors.TextSecondary)
            if (badge != null) CinemaBadge(badge, Modifier.align(Alignment.TopStart).padding(8.dp), BadgeTone.Scrim)
            if (watched) Box(Modifier.align(Alignment.TopEnd).padding(8.dp).size(24.dp).clip(CinemaShapes.Circle)
                .background(Color.Black.copy(alpha = .6f)), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.Check, null, Modifier.size(16.dp), tint = CinemaColors.Accent)
            }
            if (progress != null) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .background(CinemaScrims.cardBottom, CinemaShapes.Card).padding(start = 8.dp, end = 8.dp, top = 18.dp, bottom = 8.dp)) {
                ArtworkProgress(progress)
            }
        }
        if (showTitle) Column(Modifier.clearAndSetSemantics { }) {
            CinemaText(name, style = CinemaStyle.TitleS, maxLines = 1)
            if (caption != null) CinemaText(caption, style = CinemaStyle.Caption, color = CinemaColors.TextTertiary, maxLines = 1)
        }
    }
}

/**
 * 16:9 card for Continue Watching, episodes and landscape results. Title and supporting line sit on a scrim
 * inside the art; remaining time and progress run along the bottom edge.
 */
@Composable fun BackdropCard(title: String, art: String?, onClick: () -> Unit, modifier: Modifier = Modifier,
    width: Dp = cinemaMetrics().backdropWidth, supporting: String? = null, remaining: String? = null,
    progress: Float? = null, playGlyph: Boolean = false, description: String = title, onFocus: (Boolean) -> Unit = {},
    artAlignment: Alignment = Alignment.Center) {
    val tv = LocalTelevision.current
    var focused by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val bleed = cinemaMetrics().focusBleed
    Box(modifier.width(width + bleed * 2)
        .focusTrail()
        .onFocusChanged { focused = it.isFocused; onFocus(it.isFocused) }
        .semantics(mergeDescendants = true) { contentDescription = SafeDiagnostics.displayText(description) }
        .actionCursor()
        .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
        .padding(bleed)) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).artworkFocus(focused, interaction, scale = if (tv) 1.06f else 1f)
            .clip(CinemaShapes.Card).then(if (tv) Modifier else Modifier.indication(interaction, LocalIndication.current))) {
            CinemaArtwork(art, title, Modifier.matchParentSize(), showName = false, alignment = artAlignment)
            Box(Modifier.matchParentSize().cachedLayer().background(CinemaScrims.cardBottom))
            Column(Modifier.matchParentSize().padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.Bottom)) {
                // Reserve the title and progress first. A centered play circle could cover the title on TV.
                if (playGlyph) {
                    val size = if (tv) 46.dp else 42.dp
                    Box(Modifier.align(Alignment.CenterHorizontally).weight(1f, fill = false).padding(bottom = 4.dp)
                        .sizeIn(maxWidth = size, maxHeight = size).aspectRatio(1f).clip(CinemaShapes.Circle)
                        .background(if (focused && tv) CinemaColors.FocusFill else Color.Black.copy(alpha = .5f))
                        .border(1.5.dp, Color.White.copy(alpha = .7f), CinemaShapes.Circle), contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.PlayArrow, null, Modifier.size(26.dp), tint = if (focused && tv) CinemaColors.OnLight else Color.White)
                    }
                }
                Row(verticalAlignment = Alignment.Bottom) {
                    Column(Modifier.weight(1f)) {
                        CinemaText(title, style = CinemaStyle.TitleS, maxLines = 1)
                        if (supporting != null) CinemaText(supporting, style = CinemaStyle.Caption, color = CinemaColors.TextSecondary, maxLines = 1)
                    }
                    if (remaining != null) CinemaText(remaining, Modifier.padding(start = 8.dp), style = CinemaStyle.Caption,
                        color = CinemaColors.TextSecondary, maxLines = 1, tabular = true)
                }
                if (progress != null) ArtworkProgress(progress, Modifier.padding(top = 6.dp), height = 3.dp)
            }
        }
    }
}

/** Shelf header: title, optional quiet provider tag and a phone "See all" affordance. */
@OptIn(ExperimentalLayoutApi::class)
@Composable fun SectionHeader(title: String, modifier: Modifier = Modifier, supporting: String? = null,
    actionLabel: String? = null, actionDescription: String? = null, onAction: (() -> Unit)? = null) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        // Beside the title when it fits, else on the line under it, where it may take two lines: never cut short.
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            CinemaText(title, Modifier.align(Alignment.Bottom), style = CinemaStyle.TitleL, maxLines = 1, semanticHeading = true)
            if (supporting != null) CinemaText(supporting, Modifier.align(Alignment.Bottom).padding(bottom = 2.dp), style = CinemaStyle.Caption,
                color = CinemaColors.TextTertiary, maxLines = 2)
        }
        if (actionLabel != null && onAction != null) {
            val state = rememberControlState()
            Row(Modifier.cinemaControl(state, CinemaShapes.Pill, Color.Transparent, null, true, Role.Button, null, onAction, glow = false)
                .then(if (actionDescription != null) Modifier.semantics { contentDescription = actionDescription } else Modifier)
                .heightIn(min = 40.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                CinemaText(actionLabel, style = CinemaStyle.LabelM, color = CinemaColors.Accent)
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(18.dp), tint = CinemaColors.Accent)
            }
        }
    }
}

/** Structured facts for a title. Parsed by callers from MediaItem accessors. */
@Immutable data class MetaFacts(val year: String? = null, val runtime: String? = null, val rating: Float? = null,
    val genres: List<String> = emptyList(), val kind: String? = null, val badges: List<String> = emptyList())

/** Rating · year · runtime · badges · genres, separated by drawn dots; one merged spoken description. */
@OptIn(ExperimentalLayoutApi::class)
@Composable fun MetadataLine(facts: MetaFacts, modifier: Modifier = Modifier, maxGenres: Int = 3,
    style: CinemaStyle = CinemaStyle.LabelM, color: Color = CinemaColors.TextSecondary) {
    val parts = buildList<@Composable () -> Unit> {
        facts.rating?.let { score -> add {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(Icons.Default.Star, null, Modifier.size(16.dp), tint = CinemaColors.Imdb)
                CinemaText(String.format(java.util.Locale.US, "%.1f", score), style = style, color = CinemaColors.TextPrimary, tabular = true)
            }
        } }
        facts.kind?.let { add { CinemaText(it, style = style, color = color, maxLines = 1) } }
        facts.year?.let { add { CinemaText(it, style = style, color = color, maxLines = 1, tabular = true) } }
        facts.runtime?.let { add { CinemaText(it, style = style, color = color, maxLines = 1) } }
        facts.badges.forEach { badge -> add { CinemaBadge(badge) } }
        facts.genres.take(maxGenres).takeIf { it.isNotEmpty() }?.let { add { CinemaText(it.joinToString(", "), style = style, color = color, maxLines = 1) } }
    }
    val spoken = listOfNotNull(facts.rating?.let { "Rated %.1f out of 10".format(java.util.Locale.US, it) }, facts.kind, facts.year,
        facts.runtime, *facts.badges.toTypedArray(), facts.genres.take(maxGenres).joinToString(", ").ifEmpty { null }).joinToString(", ")
    SeparatedFlow(parts, modifier.clearAndSetSemantics { contentDescription = SafeDiagnostics.displayText(spoken) })
}

/**
 * Lays [parts] out in lines like a flow row, with a drawn dot between neighbours on the same line only: a line never
 * starts or ends on a separator, however the parts wrap.
 */
@Composable private fun SeparatedFlow(parts: List<@Composable () -> Unit>, modifier: Modifier = Modifier,
    gap: Dp = 10.dp, lineGap: Dp = 6.dp) {
    Layout(content = {
        parts.forEach { part -> Box { part() } }
        repeat((parts.size - 1).coerceAtLeast(0)) {
            Box(Modifier.size(4.dp).clip(CinemaShapes.Circle).background(CinemaColors.TextTertiary))
        }
    }, modifier = modifier) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val items = measurables.take(parts.size).map { it.measure(loose) }
        val dots = measurables.drop(parts.size).map { it.measure(loose) }
        val gapPx = gap.roundToPx()
        // Width a part adds to its line: the dot before it (with a gap either side) unless it opens the line.
        fun joined(index: Int) = dots[index - 1].width + 2 * gapPx + items[index].width
        val lines = mutableListOf<MutableList<Int>>()
        var lineWidth = 0
        items.indices.forEach { index ->
            if (lines.isEmpty() || lineWidth + joined(index) > constraints.maxWidth) {
                lines += mutableListOf(index); lineWidth = items[index].width
            } else { lines.last() += index; lineWidth += joined(index) }
        }
        val heights = lines.map { line -> line.maxOf { items[it].height } }
        val widths = lines.map { line -> items[line.first()].width + line.drop(1).sumOf { joined(it) } }
        val lineGapPx = lineGap.roundToPx()
        val width = (widths.maxOrNull() ?: 0).coerceIn(constraints.minWidth, constraints.maxWidth)
        val height = (heights.sum() + lineGapPx * (lines.size - 1).coerceAtLeast(0)).coerceIn(constraints.minHeight, constraints.maxHeight)
        layout(width, height) {
            var y = 0
            lines.forEachIndexed { number, line ->
                val lineHeight = heights[number]
                var x = 0
                line.forEachIndexed { position, index ->
                    if (position > 0) {
                        val dot = dots[index - 1]
                        x += gapPx; dot.placeRelative(x, y + (lineHeight - dot.height) / 2); x += dot.width + gapPx
                    }
                    items[index].placeRelative(x, y + (lineHeight - items[index].height) / 2)
                    x += items[index].width
                }
                y += lineHeight + lineGapPx
            }
        }
    }
}

/*
 * One way to write time everywhere (issue #20): lengths as "45m", "1h", "2h 5m"; a place in a video as time left
 * ("42m left"), or "Resume from 12m" when the video's length is unknown; seconds as "10s".
 */

/** A length in whole minutes: "45m", "1h", "2h 5m". Under a minute reads "1m". */
fun durationWords(minutes: Long): String {
    val m = minutes.coerceAtLeast(1)
    return when {
        m < 60 -> "${m}m"
        m % 60 == 0L -> "${m / 60}h"
        else -> "${m / 60}h ${m % 60}m"
    }
}

/** Seconds as "10s", or with [signed] as "+10s" / "−10s". */
fun secondsWords(seconds: Long, signed: Boolean = false): String = when {
    !signed -> "${seconds}s"
    seconds < 0 -> "−${-seconds}s"
    else -> "+${seconds}s"
}

/** "2h 15m" from "135 min", "2h 15min", "45m". Unknown formats pass through. */
fun formatRuntime(raw: String?): String? {
    val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return runtimeMs(text)?.let { durationWords(it / 60_000) } ?: text
}

/** An addon's runtime text ("169 min", "2h 49min", "1h") in milliseconds, or null when it is not a plain length. */
fun runtimeMs(raw: String?): Long? {
    val match = Regex("""^(?:(\d{1,2})\s*h(?:ours?|rs?)?\.?)?\s*(?:(\d{1,4})\s*m(?:in(?:utes?|s)?)?\.?)?$""", RegexOption.IGNORE_CASE)
        .find(raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null) ?: return null
    val hours = match.groupValues[1].toLongOrNull(); val minutes = match.groupValues[2].toLongOrNull()
    if (hours == null && minutes == null) return null
    return ((hours ?: 0) * 60 + (minutes ?: 0)).takeIf { it > 0 }?.let { it * 60_000 }
}

/** "42m left" style remaining time, or null when unknown. */
fun remainingLabel(positionMs: Long, durationMs: Long): String? {
    if (durationMs <= 0 || positionMs <= 0) return null
    return "${durationWords(((durationMs - positionMs).coerceAtLeast(0) + 59_999) / 60_000)} left"
}

/** A place in a video whose length is not known: "Resume from 12m". */
fun resumeFromLabel(positionMs: Long): String = "Resume from ${durationWords(positionMs / 60_000)}"

/** Centered empty state with an icon medallion. */
@OptIn(ExperimentalLayoutApi::class)
@Composable fun EmptyState(title: String, message: String, modifier: Modifier = Modifier, icon: ImageVector? = null,
    actions: @Composable RowScope.() -> Unit = {}) {
    Column(modifier.fillMaxWidth().padding(vertical = 32.dp, horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (icon != null) Box(Modifier.size(84.dp).clip(CinemaShapes.Circle).background(CinemaColors.Surface2)
            .border(1.dp, CinemaColors.Outline, CinemaShapes.Circle), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(38.dp), tint = CinemaColors.Accent)
        }
        CinemaText(title, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = CinemaStyle.TitleL, textAlign = TextAlign.Center, semanticHeading = true)
        CinemaText(message, Modifier.widthIn(max = 460.dp), style = CinemaStyle.BodyM, color = CinemaColors.TextSecondary, textAlign = TextAlign.Center)
        FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
    }
}

enum class FeedbackTone { Neutral, Success, Warning, Error, Info }

private fun FeedbackTone.colors(): Triple<Color, Color, ImageVector> = when (this) {
    FeedbackTone.Neutral -> Triple(CinemaColors.Surface3, CinemaColors.TextSecondary, Icons.Default.Info)
    FeedbackTone.Success -> Triple(CinemaColors.Surface3, CinemaColors.Accent, Icons.Default.CheckCircle)
    FeedbackTone.Warning -> Triple(CinemaColors.WarningContainer, CinemaColors.Warning, Icons.Default.Warning)
    FeedbackTone.Error -> Triple(CinemaColors.ErrorContainer, CinemaColors.Error, Icons.Default.Warning)
    FeedbackTone.Info -> Triple(CinemaColors.InfoContainer, CinemaColors.Info, Icons.Default.Info)
}

/**
 * Persistent inline notice: tinted container, tone icon, message and trailing actions. A [dismiss] control (an X) sits
 * apart at the banner's far end, not in among the actions after the text.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable fun InlineBanner(message: String, modifier: Modifier = Modifier, tone: FeedbackTone = FeedbackTone.Warning,
    dismiss: (@Composable () -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {}) {
    val (fill, accent, icon) = tone.colors()
    val body: @Composable (Modifier) -> Unit = { flowModifier ->
        FlowRow(flowModifier, horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.align(Alignment.CenterVertically).widthIn(max = 640.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(icon, null, Modifier.size(20.dp), tint = accent)
                CinemaText(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = CinemaStyle.BodyM)
            }
            Row(Modifier.align(Alignment.CenterVertically), horizontalArrangement = Arrangement.spacedBy(8.dp), content = actions)
        }
    }
    val box = modifier.fillMaxWidth().clip(CinemaShapes.L).background(fill)
    if (dismiss == null) body(box.padding(horizontal = 16.dp, vertical = 10.dp))
    else Row(box.padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        body(Modifier.weight(1f))
        dismiss()
    }
}

/**
 * Floating toast. On a phone it slides up from the bottom and never takes focus.
 *
 * On a television a toast with [actions] ("Undo") borrows focus for as long as it shows, because a remote had no way
 * to reach it: it sat outside every page's focus route. OK presses the action; Up or Down hands focus back and moves
 * on from where the remote was, so the toast never costs a key press; Back hands focus back; and when the toast
 * leaves, focus returns by itself. It sits at the top of the screen (see [toastPlace]), clear of the buttons that
 * raised it. Without [borrowsFocus] it is only a message.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable fun CinemaToast(visible: Boolean, message: String, modifier: Modifier = Modifier, tone: FeedbackTone = FeedbackTone.Neutral,
    borrowsFocus: Boolean = true, actions: @Composable RowScope.() -> Unit = {}) {
    val motion = LocalMotion.current
    val held = rememberHeld(message.takeIf { visible })
    val trail = LocalFocusTrail.current.takeIf { borrowsFocus }
    val group = remember { FocusRequester() }
    var inside by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    if (trail != null) {
        LaunchedEffect(visible) {
            // A moment first: the action that raised the toast is often still settling focus (a neighbour taking a
            // removed card's place), and that is where focus must return.
            if (visible) { delay(350); runCatching { group.requestFocus() } }
            else if (inside) trail.restore()
        }
        BackHandler(visible && inside) { trail.restore() }
    }
    val side = if (trail != null) -1 else 1
    AnimatedVisibility(visible, modifier,
        enter = fadeIn(motion.tween(Motion.Medium)) + slideInVertically(motion.tween(Motion.Long, easing = Motion.Decelerate)) { side * it / 2 },
        exit = fadeOut(motion.tween(Motion.Short)) + slideOutVertically(motion.tween(Motion.Short, easing = Motion.Accelerate)) { side * it / 2 }) {
        val (_, accent, icon) = tone.colors()
        Row(Modifier.widthIn(max = 640.dp).shadow(CinemaElevation.Overlay, CinemaShapes.L).clip(CinemaShapes.L)
            .background(CinemaColors.Surface3).border(1.dp, CinemaColors.Outline, CinemaShapes.L)
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(icon, null, Modifier.size(20.dp), tint = accent)
            CinemaText(held.orEmpty(), Modifier.weight(1f, fill = false).semantics { liveRegion = LiveRegionMode.Polite },
                style = CinemaStyle.BodyM, maxLines = 2)
            if (trail == null) actions()
            else Row(Modifier.focusRequester(group)
                .focusProperties { exit = { if (it == FocusDirection.Left || it == FocusDirection.Right) FocusRequester.Cancel else FocusRequester.Default } }
                .onFocusChanged { inside = it.hasFocus }
                .onPreviewKeyEvent { event ->
                    val direction = when (event.key) { Key.DirectionUp -> FocusDirection.Up; Key.DirectionDown -> FocusDirection.Down; else -> null }
                    if (direction == null) false
                    else { if (event.type == KeyEventType.KeyDown && trail.restore()) focusManager.moveFocus(direction); true }
                }.focusGroup(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                // The toast's own buttons stay off the trail: they are never where focus should return.
                CompositionLocalProvider(LocalFocusTrail provides null) { actions() }
            }
        }
    }
}

/** Where a toast sits: the top of a television's screen, clear of the buttons that raised it; else the bottom. */
@Composable fun BoxScope.toastPlace(phone: Alignment = Alignment.BottomCenter, phonePadding: PaddingValues = PaddingValues(16.dp)): Modifier =
    if (LocalTelevision.current) Modifier.align(Alignment.TopCenter).padding(top = 27.dp, start = 48.dp, end = 48.dp)
    else Modifier.align(phone).padding(phonePadding)

/**
 * Row used for settings, sources, files and menus. Whole row is the control; [trailing] defaults to a chevron
 * when clickable, a check when [selected].
 */
@Composable fun CinemaListRow(title: String, modifier: Modifier = Modifier, supporting: String? = null,
    icon: ImageVector? = null, leading: (@Composable () -> Unit)? = null, trailing: (@Composable () -> Unit)? = null,
    selected: Boolean? = null, enabled: Boolean = true, role: Role = Role.Button, chevron: Boolean = selected == null,
    /** A shorter row for menus drawn over video, where every row covers picture. */
    dense: Boolean = false,
    /** Removes or signs out: drawn in the error tone, like [ButtonVariant.Danger]. */
    danger: Boolean = false,
    /** Working in place: a spinner instead of the chevron, and presses do nothing until it is done. Stays focusable. */
    busy: Boolean = false, onClick: (() -> Unit)? = null) {
    val tv = LocalTelevision.current
    val state = rememberControlState()
    val focusedTv = state.focused && tv
    val content = when { !enabled -> CinemaColors.TextDisabled; focusedTv -> CinemaColors.OnLight; danger -> CinemaColors.Error
        else -> CinemaColors.TextPrimary }
    val secondary = when { !enabled -> CinemaColors.TextDisabled; focusedTv -> CinemaColors.OnLight.copy(alpha = .72f); else -> CinemaColors.TextSecondary }
    val interactive = if (onClick != null) Modifier.cinemaControl(state, CinemaShapes.M,
        if (focusedTv) CinemaColors.FocusFill else if (selected == true) CinemaColors.AccentContainer.copy(alpha = .55f) else Color.Transparent,
        null, enabled, role, selected, { if (!busy) onClick() }, focusScale = 1.02f, glow = false, busy = busy)
        .then(if (busy) Modifier.semantics { stateDescription = "Working" } else Modifier) else Modifier
    Row(modifier.fillMaxWidth().heightIn(min = if (dense) 42.dp else if (tv) 60.dp else 56.dp).then(interactive)
        .padding(horizontal = if (dense) 12.dp else 16.dp, vertical = if (dense) 6.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (dense) 12.dp else 14.dp)) {
        if (leading != null) leading()
        else if (icon != null) Box(Modifier.size(if (dense) 30.dp else 36.dp).clip(CinemaShapes.S).background(when {
                focusedTv -> CinemaColors.OnLight.copy(alpha = .08f); danger -> CinemaColors.ErrorContainer; else -> CinemaColors.Surface3 }),
            contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(if (dense) 18.dp else 20.dp), tint = when {
                focusedTv -> CinemaColors.OnLight; danger -> CinemaColors.Error; else -> CinemaColors.Accent })
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            CinemaText(title, style = CinemaStyle.TitleS, color = content, maxLines = 2)
            if (supporting != null) CinemaText(supporting, style = CinemaStyle.BodyS, color = secondary, maxLines = 3)
        }
        when {
            busy -> CircularProgressIndicator(Modifier.size(20.dp), color = if (focusedTv) CinemaColors.OnLight else CinemaColors.Accent,
                strokeWidth = 2.dp)
            trailing != null -> CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides secondary,
                LocalRowFocused provides focusedTv) { trailing() }
            selected == true -> Icon(Icons.Default.Check, null, Modifier.size(22.dp), tint = if (focusedTv) CinemaColors.OnLight else CinemaColors.Accent)
            onClick != null && chevron -> Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(22.dp), tint = secondary)
        }
    }
}

/** True inside a [CinemaListRow] trailing slot while that row holds TV focus (white fill): use dark content. */
val LocalRowFocused = staticCompositionLocalOf { false }

/** Grouped panel with an optional caption heading; rows inside are separated by hairlines. */
@Composable fun SettingsGroup(title: String? = null, modifier: Modifier = Modifier, footer: String? = null,
    content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (title != null) CinemaText(title.uppercase(), Modifier.padding(start = 4.dp), style = CinemaStyle.LabelS,
            color = CinemaColors.TextTertiary, semanticHeading = true)
        Column(Modifier.fillMaxWidth().clip(CinemaShapes.L).background(CinemaColors.Surface1)
            .border(1.dp, CinemaColors.Outline, CinemaShapes.L).padding(6.dp), verticalArrangement = Arrangement.spacedBy(2.dp), content = content)
        if (footer != null) CinemaText(footer, Modifier.padding(horizontal = 4.dp), style = CinemaStyle.BodyS, color = CinemaColors.TextTertiary)
    }
}

/**
 * BasicTextField keeps leanback keyboards working on TV. The label renders as text above the field (tests and
 * TalkBack both read it); leading icon, inline clear button and an accent focus ring.
 */
@Composable fun CinemaTextField(value: String, onValueChange: (String) -> Unit, label: String, modifier: Modifier = Modifier,
    fieldModifier: Modifier = Modifier, placeholder: String? = null, leadingIcon: ImageVector? = null, onClear: (() -> Unit)? = null,
    enabled: Boolean = true, singleLine: Boolean = true, imeAction: ImeAction = ImeAction.Search, onImeAction: () -> Unit = {},
    visualTransformation: VisualTransformation = VisualTransformation.None, showLabel: Boolean = true,
    input: FieldInput = FieldInput.Text) {
    var focused by remember { mutableStateOf(false) }
    val type = LocalCinemaType.current
    // A tap anywhere in the box starts typing. Only the line of text itself did: the icon, the padding above and
    // below it and the rest of the 56dp box looked like the field and did nothing.
    app.kleer.features.PairedText.register(LocalTelevision.current && focused && enabled &&
        visualTransformation == VisualTransformation.None, input, onValueChange)
    val field = remember { FocusRequester() }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (showLabel) CinemaText(label, style = CinemaStyle.LabelM, color = CinemaColors.TextSecondary)
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(CinemaShapes.M)
            .then(if (enabled) Modifier.pointerInput(Unit) {
                detectTapGestures { runCatching { field.requestFocus() }; keyboard?.show() }
            } else Modifier)
            .background(if (focused) CinemaColors.Surface3 else CinemaColors.Surface2)
            .fieldHover(enabled)
            .border(if (focused) 2.dp else 1.dp, if (focused) CinemaColors.Accent else CinemaColors.InputOutline, CinemaShapes.M)
            .padding(start = 16.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            leadingIcon?.let { Icon(it, null, Modifier.size(22.dp), tint = if (focused) CinemaColors.Accent else CinemaColors.TextTertiary) }
            Box(Modifier.weight(1f).padding(vertical = 14.dp)) {
                if (value.isEmpty() && placeholder != null) CinemaText(placeholder, style = CinemaStyle.BodyL, color = CinemaColors.TextTertiary, maxLines = 1)
                BasicTextField(value, onValueChange, fieldModifier.fillMaxWidth().focusRequester(field).semantics { contentDescription = label }
                    .autofill(input, active = enabled, onFill = onValueChange)
                    .onFocusChanged { focused = it.isFocused }, enabled = enabled, singleLine = singleLine,
                    textStyle = type.bodyL.copy(color = CinemaColors.TextPrimary), cursorBrush = SolidColor(CinemaColors.Accent),
                    visualTransformation = visualTransformation,
                    keyboardOptions = input.keyboardOptions(imeAction),
                    keyboardActions = KeyboardActions(onAny = { onImeAction() }))
            }
            if (onClear != null && value.isNotEmpty()) CinemaIconButton(Icons.Default.Close, "Clear $label", onClear,
                variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
        }
    }
}

/**
 * A screen's header (its Back control and title). On a phone it stays pinned at the top while the page scrolls under
 * it, so the way back never scrolls away; on a television, where Back is a key and the header a focus stop, it is an
 * ordinary first item.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
fun androidx.compose.foundation.lazy.LazyListScope.pinnedHeader(television: Boolean, key: String = "header",
    content: @Composable () -> Unit) {
    if (television) item(key = key) { content() }
    else stickyHeader(key = key) {
        Box(Modifier.fillMaxWidth().background(CinemaColors.Canvas).padding(vertical = 6.dp), contentAlignment = Alignment.Center) { content() }
    }
}

/**
 * True once [waiting] has stayed true for [afterMs]. A wait that long gets a second line saying so, and where it makes
 * sense a way on, so a slow addon never looks the same at 8 seconds as at one (issue #41).
 */
@Composable fun rememberLongWait(waiting: Boolean, afterMs: Long = LongWaitMs): Boolean {
    var long by remember { mutableStateOf(false) }
    LaunchedEffect(waiting) { long = false; if (waiting) { delay(afterMs); long = true } }
    return long && waiting
}

const val LongWaitMs = 8_000L

/** The second line of a long wait: quiet, announced politely. */
@Composable fun LongWaitNote(text: String, modifier: Modifier = Modifier) =
    CinemaText(text, modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = CinemaStyle.BodyS, color = CinemaColors.TextTertiary)
