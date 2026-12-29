package app.kleer.ui

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalFocusManager
import app.kleer.desktop.input.KeyRepeat

// Dialogs have a separate focus manager. Install this at each root, letting text fields, menus
// and card handlers consume keys first. Compose Desktop handles Tab itself.
@Composable internal fun Modifier.desktopNavigation(): Modifier {
    val focus = LocalFocusManager.current
    return onPreviewKeyEvent { KeyRepeat.record(it); false }.onKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown || event.isCtrlPressed || event.isMetaPressed ||
            event.isAltPressed || event.isShiftPressed) return@onKeyEvent false
        val direction = when (event.key) {
            Key.DirectionLeft -> FocusDirection.Left
            Key.DirectionRight -> FocusDirection.Right
            Key.DirectionUp -> FocusDirection.Up
            Key.DirectionDown -> FocusDirection.Down
            else -> return@onKeyEvent false
        }
        !KeyRepeat.allowFocusStep(event) || focus.moveFocus(direction)
    }
}

internal fun Modifier.scrollHomeRows(rows: LazyListState): Modifier =
    scrollable(rows, Orientation.Vertical, reverseDirection = true)
