package app.kleer.features

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp

/**
 * The Library's chips row. On TV it is one line that scrolls sideways when it overflows (it never wraps), and its
 * focus is chained in reading order ([link]): Right from each item goes to the next, Right from the last stays put,
 * Left from each goes to the one before, and Left from the first is left to the screen (the rail). Down is left to
 * geometry (the grid below); Up into the row is the caller's (its `enter`). On a phone it wraps as before.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun LibraryChipsRow(tv: Boolean, modifier: Modifier, content: @Composable () -> Unit) {
    if (tv) Row(modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) { content() }
    else FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}

/** The row's items' requesters, in reading order. */
internal class FocusChain(val links: List<FocusRequester>) {
    /** Item [index]'s place in the chain. */
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    fun link(index: Int): Modifier = Modifier.focusRequester(links[index]).focusProperties {
        if (index > 0) left = links[index - 1]
        right = links.getOrNull(index + 1) ?: FocusRequester.Cancel
    }
}
