package app.kleer.features

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import app.kleer.core.MediaItem

/**
 * One line of facts under a title page's metadata line (scores, "Part 2 of 4"). Not focusable: it is read, not used.
 * Draw nothing when there is nothing to say; a line whose answer arrives later should hold its height once it has
 * started showing, so the buttons below never move under a remote's focus.
 */
internal interface TitleFactLine {
    /** Unique among all title fact lines. */
    val key: String
    @Composable fun Content(target: TitleTarget, env: FeatureEnv)
}

/**
 * A [FeatureModule] that adds fact lines to title pages implements this as well (the module interface itself is left
 * alone); lines show in module order, then list order.
 */
internal interface TitleFactsSource {
    val titleFacts: List<TitleFactLine>
}

/** The modules' fact lines for a title page, drawn in place (inside the page's title column). Nothing outside the shell. */
@Composable internal fun FeatureTitleFacts(media: MediaItem) {
    val host = LocalFeatureHost.current ?: return
    val lines = FeatureRegistry.modules.flatMap { (it as? TitleFactsSource)?.titleFacts.orEmpty() }
    if (lines.isEmpty()) return
    val target = remember(media) { TitleTarget(media, null) }
    for (line in lines) key(line.key) { line.Content(target, host.env) }
}

/**
 * A row of posters on a title page (a film's series), between its episodes and "More like this". The page draws it
 * like its own rows (TV focus entry and memory, Back to the card), so a module only says what is in it. A row whose
 * answer arrives later appears below what is focused and never takes focus.
 */
internal interface TitleShelf {
    /** Unique among all title shelves: letters, digits and dashes. */
    val key: String
    /** The row for this title, or null for none (drawn as nothing, costing nothing). Composable so it can look up. */
    @Composable fun shelf(target: TitleTarget, env: FeatureEnv): FeatureShelf?
}

/** What a [TitleShelf] shows. [key] is its [TitleShelf.key]. */
internal class FeatureShelf(val key: String, val heading: String, val cards: List<ShelfCard>)

/**
 * One poster. [current]: this page's own title (marked, not openable). Opening any other opens its title page.
 * [caption] is a short line under the name (a year).
 */
internal class ShelfCard(val type: String, val id: String, val name: String, val poster: String?, val caption: String?,
    val current: Boolean = false)

/** A [FeatureModule] that adds title shelves implements this as well; shelves show in module order, then list order. */
internal interface TitleShelvesSource {
    val titleShelves: List<TitleShelf>
}

/** The modules' shelves for [media] that have something to show now. Empty outside the shell. */
@Composable internal fun featureTitleShelves(media: MediaItem?): List<FeatureShelf> {
    val host = LocalFeatureHost.current ?: return emptyList()
    if (media == null) return emptyList()
    val shelves = FeatureRegistry.modules.flatMap { (it as? TitleShelvesSource)?.titleShelves.orEmpty() }
    if (shelves.isEmpty()) return emptyList()
    val target = remember(media) { TitleTarget(media, null) }
    return shelves.mapNotNull { shelf -> key(shelf.key) { shelf.shelf(target, host.env) }?.takeIf { it.cards.isNotEmpty() } }
}
