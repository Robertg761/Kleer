@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package app.kleer.browse

import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp

/**
 * Minimal-distance scroll for a horizontal row nested inside the pivoting list, kept inside the row's own gutters.
 * A TV row runs under the rail, so "in view" has to mean clear of [lead] and [trail]: measured against the bare
 * viewport, the first card came back to rest behind the rail after a trip along the row.
 */
class RowScroll(private val lead: Float, private val trail: Float) : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val start = lead.coerceIn(0f, containerSize / 2)
        val end = (containerSize - trail).coerceAtLeast(start)
        val trailing = offset + size
        return when {
            offset >= start && trailing <= end -> 0f
            offset < start && trailing > end -> 0f
            kotlin.math.abs(offset - start) < kotlin.math.abs(trailing - end) -> offset - start
            else -> trailing - end
        }
    }
}

@Composable fun rememberRowScroll(start: Dp, end: Dp): RowScroll {
    val density = LocalDensity.current
    return remember(start, end, density) { with(density) { RowScroll(start.toPx(), end.toPx()) } }
}
