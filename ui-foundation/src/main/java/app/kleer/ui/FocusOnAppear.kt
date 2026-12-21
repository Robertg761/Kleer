package app.kleer.ui

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onGloballyPositioned

/**
 * Requests focus once, the first time the node it is attached to is placed. For controls that appear on demand
 * (a confirmation, a review card) so a remote user lands on the safest or primary action. Lazy and dialog content
 * attaches after effects run, which is why this waits for placement instead of using a LaunchedEffect.
 */
@Composable fun rememberFocusOnAppear(active: Boolean): Modifier {
    val requester = remember { FocusRequester() }
    var pending by remember { mutableStateOf(active) }
    return if (!pending) Modifier else Modifier.focusRequester(requester).onGloballyPositioned {
        if (pending) { pending = false; runCatching { requester.requestFocus() } }
    }
}
