package app.kleer.browse

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.kleer.core.SafeDiagnostics
import app.kleer.ui.cinemaMetrics
import kotlin.math.roundToInt

/**
 * Column count and poster width for a poster grid that fills [availableWidth] exactly, so cards never leave a
 * ragged right edge. On TV every card carries its focus bleed (scale, ring and glow), so cells need no gap.
 */
@Immutable internal class PosterGridSpec(val columns: Int, val posterWidth: Dp, val padding: Dp, val columnGap: Dp,
    val rowGap: Dp, val bleed: Dp)

@Composable internal fun posterGridSpec(availableWidth: Dp): PosterGridSpec {
    val metrics = cinemaMetrics()
    val bleed = metrics.focusBleed
    val padding = (metrics.gutter - bleed).coerceAtLeast(0.dp)
    val columnGap = if (bleed > 0.dp) 0.dp else 12.dp
    val inner = (availableWidth - padding * 2).coerceAtLeast(160.dp)
    val ideal = metrics.posterWidth + bleed * 2 + columnGap
    val columns = ((inner + columnGap) / ideal).roundToInt().coerceAtLeast(2)
    val cell = (inner - columnGap * (columns - 1)) / columns
    return PosterGridSpec(columns, (cell - bleed * 2).coerceAtLeast(72.dp), padding, columnGap,
        if (bleed > 0.dp) 4.dp else 16.dp, bleed)
}

internal fun mediaTypePlural(type: String): String = when (type) {
    "movie" -> "Movies"
    "series" -> "Series"
    else -> type.trim().replaceFirstChar { it.uppercase() }.ifEmpty { "Titles" }
}

internal fun mediaTypeSingular(type: String): String = when (type) {
    "movie" -> "Movie"
    "series" -> "Series"
    else -> type.trim().replaceFirstChar { it.uppercase() }.ifEmpty { "Title" }
}

internal fun Modifier.describedAs(label: String): Modifier =
    semantics { contentDescription = SafeDiagnostics.displayText(label) }

internal fun Modifier.statusRegion(): Modifier = semantics { liveRegion = LiveRegionMode.Polite }
