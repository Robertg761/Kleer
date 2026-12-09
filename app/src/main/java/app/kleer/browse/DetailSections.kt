package app.kleer.browse

import androidx.compose.runtime.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import app.kleer.core.SafeDiagnostics
import app.kleer.core.CatalogRow
import app.kleer.core.MediaItem
import app.kleer.ui.*

/**
 * Titles worth suggesting beside [current], derived only from catalog rows that are already loaded: items sharing
 * at least one genre first (same type, then most shared genres), otherwise any other title of the same type.
 * The title itself and duplicate ids are excluded.
 */
internal fun similarTitles(current: MediaItem, rows: List<CatalogRow>, limit: Int = 20): List<MediaItem> {
    val candidates = rows.flatMap { it.items }
        .filterNot { it.id == current.id && it.type == current.type }
        .distinctBy { it.type + ":" + it.id }
    val wanted = current.genres.map { it.lowercase() }.toSet()
    if (wanted.isNotEmpty()) {
        val overlapping = candidates.map { it to it.genres.count { genre -> genre.lowercase() in wanted } }.filter { it.second > 0 }
        if (overlapping.isNotEmpty()) {
            return overlapping.sortedWith(compareByDescending<Pair<MediaItem, Int>> { it.first.type == current.type }
                .thenByDescending { it.second }).map { it.first }.take(limit)
        }
    }
    return candidates.filter { it.type == current.type }.take(limit)
}

internal fun similarFocusKey(item: MediaItem) = "more:${item.type}:${item.id}"

/** Released / runtime / country / crew as label-value pairs; empty when the addon supplied none of them. */
internal fun detailFacts(media: MediaItem): List<Pair<String, String>> = buildList {
    val released = formatAirDate(media.released)?.removePrefix("Premieres ") ?: media.releaseInfo
    released?.let { add("Released" to it) }
    formatRuntime(media.runtime)?.let { add("Runtime" to it) }
    media.country?.let { add("Country" to it) }
    media.directors.takeIf { it.isNotEmpty() }?.let { add((if (it.size == 1) "Director" else "Directors") to it.take(3).joinToString(", ")) }
    media.writers.takeIf { it.isNotEmpty() }?.let { add((if (it.size == 1) "Writer" else "Writers") to it.take(3).joinToString(", ")) }
}

/** About ends the page (no More like this under it): the only way a remote reaches it is as a stop of its own. */
internal fun aboutIsLastStop(rows: List<DetailRow>) = rows.lastOrNull() == DetailRow.About

internal fun hasAboutContent(media: MediaItem) = media.cast.isNotEmpty() || detailFacts(media).isNotEmpty()

internal fun castFocusKey(name: String) = "cast:$name"

/**
 * Cast chips plus a facts grid. With [onPerson] each name is a control that searches for that person (their movies
 * and series); without it the names are quiet text.
 */
@OptIn(ExperimentalLayoutApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable internal fun AboutSection(media: MediaItem, modifier: Modifier = Modifier, onPerson: ((String) -> Unit)? = null,
    focus: () -> String = { "" }, onFocused: (String) -> Unit = {}) {
    val tv = LocalTelevision.current
    val cast = media.cast.take(if (tv) 10 else 8)
    val facts = remember(media) { detailFacts(media) }
    Column(modifier.fillMaxWidth(if (tv) .8f else 1f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (cast.isNotEmpty()) Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionHeader("Cast", supporting = if (onPerson != null) (if (tv) "Select a name to see their movies and series" else "Tap a name to see their movies and series") else null)
            // TV: the remote enters the names on the first one, from above and from below. Geometry alone picked the
            // name under the middle of a full-width episode row, so Down from the last episode skipped the first names.
            val firstName = remember { FocusRequester() }
            FlowRow((if (tv && onPerson != null) Modifier.focusProperties { enter = { firstName } }.focusGroup() else Modifier),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                cast.forEachIndexed { index, name ->
                    if (onPerson != null) CinemaChip(name, false, { onPerson(name) },
                        (if (tv) restorationFocus(castFocusKey(name), focus, onFocused)
                            .then(if (index == 0) Modifier.focusRequester(firstName) else Modifier) else Modifier)
                            .semantics { contentDescription = SafeDiagnostics.displayText("Movies and series with $name") })
                    else CinemaText(name, Modifier.background(CinemaColors.Surface2, CinemaShapes.Pill).padding(horizontal = 14.dp, vertical = 7.dp),
                        style = CinemaStyle.BodyS, color = CinemaColors.TextSecondary, maxLines = 1)
                }
            }
        }
        if (facts.isNotEmpty()) Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionHeader("Details")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(28.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                facts.forEach { (label, value) ->
                    Column(Modifier.widthIn(min = 96.dp, max = 260.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        CinemaText(label, style = CinemaStyle.Caption, color = CinemaColors.TextTertiary, maxLines = 1)
                        CinemaText(value, style = CinemaStyle.BodyM, color = CinemaColors.TextSecondary, maxLines = 2)
                    }
                }
            }
        }
    }
}

/**
 * A shelf of related posters; selecting one opens that title through [onOpen] (type, id). The row runs edge to edge
 * through the list's [gutter] so posters scroll off the screen, not off the content margin.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable internal fun MoreLikeThis(items: List<MediaItem>, focus: () -> String, onFocused: (String) -> Unit,
    onOpen: (String, String) -> Unit, gutter: Dp, modifier: Modifier = Modifier) {
    val tv = LocalTelevision.current
    val metrics = cinemaMetrics()
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(metrics.headerGap)) {
        SectionHeader("More like this")
        // Down from a full-width episode card went, by geometry, to the card under its middle (the third). The row is
        // entered at the card last focused in it, or else at its first.
        val first = remember { FocusRequester() }
        val last = remember { arrayOfNulls<FocusRequester>(1) }
        // The first card is only a way in while it is composed; a requester with nothing attached cannot take focus.
        val firstComposed = remember { booleanArrayOf(false) }
        // Coming back to this page from a related title, the card that opened it is the saved focus: it is the way
        // in then, or the request to give it focus back would be turned to the first card.
        val byKey = remember { mutableMapOf<String, FocusRequester>() }
        LazyRow(Modifier.layout { measurable, constraints ->
            val edge = gutter.roundToPx()
            val placeable = measurable.measure(constraints.copy(minWidth = constraints.maxWidth + edge * 2, maxWidth = constraints.maxWidth + edge * 2))
            layout(constraints.maxWidth, placeable.height) { placeable.place(-edge, 0) }
        }.then(if (tv) Modifier.focusProperties { enter = { last[0] ?: byKey[focus()] ?: if (firstComposed[0]) first else FocusRequester.Default } }.focusGroup() else Modifier), horizontalArrangement = Arrangement.spacedBy((metrics.cardGap - metrics.focusBleed * 2).coerceAtLeast(0.dp)),
            contentPadding = PaddingValues(start = gutter - metrics.focusBleed, end = gutter)) {
            itemsIndexed(items, key = { _, item -> similarFocusKey(item) }) { index, item ->
                val own = remember { FocusRequester() }
                val cardKey = similarFocusKey(item)
                DisposableEffect(own, index) {
                    if (index == 0) firstComposed[0] = true
                    byKey[cardKey] = own
                    onDispose { if (last[0] === own) last[0] = null; if (index == 0) firstComposed[0] = false; if (byKey[cardKey] === own) byKey.remove(cardKey) }
                }
                PosterCard(item.name, item.poster, { onOpen(item.type, item.id) },
                    if (tv) Modifier.focusRequester(own).then(if (index == 0) Modifier.focusRequester(first) else Modifier)
                        .onFocusChanged { if (it.isFocused) last[0] = own }
                        .then(restorationFocus(similarFocusKey(item), focus, onFocused)) else Modifier, showTitle = true)
            }
        }
    }
}

/** Phone overflow: the rarely needed actions, in one sheet. Rows keep the pinned action descriptions. */
@Composable internal fun DetailMoreSheet(onDismiss: () -> Unit, title: String, rows: @Composable (dismiss: () -> Unit) -> Unit) {
    CinemaSheet(title, onDismiss) { dismiss -> rows(dismiss) }
}
