package app.kleer.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

// Android already handles D-pad navigation. The desktop override adds unhandled arrow keys
// to each focus root and forwards wheel gestures over the fixed Home artwork to the shelves.
@Composable internal fun Modifier.desktopNavigation(): Modifier = this
@Suppress("UNUSED_PARAMETER")
internal fun Modifier.scrollHomeRows(rows: LazyListState): Modifier = this
