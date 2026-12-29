package app.kleer.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.kleer.core.SafeDiagnostics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.launch

/**
 * A short list of choices that rises from the bottom on phones and sits in a centred card on TV. [content]
 * receives a `dismiss` callback that closes the sheet with its exit motion; call it after acting on a row. On TV,
 * attach [SheetFocus] to the row that should receive focus when the card opens.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun CinemaSheet(title: String?, onDismiss: () -> Unit, focus: FocusRequester? = null,
    /** False when [content] scrolls a part of itself (a `weight`ed region) and keeps the rest, such as actions, in view. */
    scrolls: Boolean = true,
    content: @Composable ColumnScope.(dismiss: () -> Unit) -> Unit) {
    val tv = LocalTelevision.current
    if (tv) {
        Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            LaunchedEffect(focus) { if (focus != null) { withFrameNanos { }; runCatching { focus.requestFocus() } } }
            // A held OK that opened this sheet (Library's hold on a poster) keeps repeating and then comes up here:
            // that press began before the sheet existed and must not press its first row. OK counts only from a
            // fresh press.
            val armed = remember { booleanArrayOf(false) }
            BoxWithConstraints {
            val sheetMax = maxHeight * .9f
            Column(Modifier.desktopNavigation().onPreviewKeyEvent { event ->
                if (event.key != Key.DirectionCenter && event.key != Key.Enter && event.key != Key.NumPadEnter) false
                else {
                    if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) armed[0] = true
                    !armed[0]
                }
            // Kept inside the TV's safe area (5% at top and bottom): a sheet with long content, such as release notes,
            // otherwise ran from the screen's top edge to its bottom edge.
            }.widthIn(max = 480.dp).fillMaxWidth(.92f).heightIn(max = sheetMax).shadow(CinemaElevation.Overlay, CinemaShapes.Xl)
                .clip(CinemaShapes.Xl).background(CinemaColors.Surface3).border(1.dp, CinemaColors.Outline, CinemaShapes.Xl)
                .padding(16.dp).then(if (scrolls) Modifier.verticalScroll(rememberScrollState()) else Modifier),
                verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (title != null) CinemaText(title, Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 10.dp),
                    style = CinemaStyle.TitleL, maxLines = 2, semanticHeading = true)
                content(onDismiss)
            }
            }
        }
    } else {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val scope = rememberCoroutineScope()
        val dismiss: () -> Unit = { scope.launch { runCatching { sheetState.hide() }; onDismiss() } }
        ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = CinemaColors.Surface2,
            contentColor = CinemaColors.TextPrimary, scrimColor = Color.Black.copy(alpha = .6f), shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)) {
            Column(Modifier.fillMaxWidth().then(if (scrolls) Modifier.verticalScroll(rememberScrollState()) else Modifier).padding(horizontal = 12.dp)
                .navigationBarsPadding().padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (title != null) CinemaText(title, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                    style = CinemaStyle.TitleL, maxLines = 2, semanticHeading = true)
                content(dismiss)
            }
        }
    }
}

/** One row in a [CinemaSheet]: an action (icon, no check) or a radio choice ([selected] non-null). */
@Composable fun SheetRow(title: String, onClick: () -> Unit, modifier: Modifier = Modifier, description: String? = null,
    supporting: String? = null, icon: ImageVector? = null, selected: Boolean? = null, danger: Boolean = false) {
    CinemaListRow(title, modifier.then(if (description != null) Modifier.semantics {
        contentDescription = SafeDiagnostics.displayText(description) } else Modifier),
        supporting = supporting, icon = icon, selected = selected, chevron = false, danger = danger,
        role = if (selected != null) Role.RadioButton else Role.Button, onClick = onClick)
}

/**
 * A choice sheet: one radio row per option, the current one checked and focused first on TV. On a touch screen a long
 * list opens scrolled so the current choice is in sight (focusing it does that on TV).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable fun <T> ChoiceSheet(title: String, options: List<Pair<String, T>>, selected: T, onSelect: (T) -> Unit,
    onDismiss: () -> Unit) {
    val focus = remember { FocusRequester() }
    val reveal = remember { BringIntoViewRequester() }
    val tv = LocalTelevision.current
    CinemaSheet(title, onDismiss, focus) { dismiss ->
        val current = options.indexOfFirst { it.second == selected }.coerceAtLeast(0)
        if (!tv) LaunchedEffect(Unit) {
            withFrameNanos { } // laid out, so the row's place in the list is known
            runCatching { reveal.bringIntoView() }
        }
        options.forEachIndexed { index, (label, value) ->
            SheetRow(label, { onSelect(value); dismiss() },
                if (index == current) Modifier.focusRequester(focus).bringIntoViewRequester(reveal) else Modifier,
                selected = value == selected)
        }
    }
}
