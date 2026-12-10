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
