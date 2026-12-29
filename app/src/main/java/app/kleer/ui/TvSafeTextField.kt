package app.kleer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * Text field that is safe to put on a Google TV screen.
 *
 * On phones it is exactly [CinemaTextField]. With a remote it behaves like a button until it is activated:
 *  - focus arriving from any direction never opens the keyboard (the field is read-only while resting);
 *  - Up, Down, Left and Right move focus away (a focused text field otherwise swallows every D-pad key);
 *  - OK / Enter starts editing and opens the keyboard;
 *  - the keyboard's action key, or dismissing the keyboard, returns the field to its resting state with
 *    D-pad navigation restored.
 *
 * TV keyboards do not reliably report their visibility through window insets (a dismissed keyboard can still read
 * as visible), so the field never depends on that signal alone: a vertical D-pad key that reaches the field means
 * the keyboard is not consuming input, so the field hands focus on; Back reaching the field ends editing.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable fun TvSafeTextField(value: String, onValueChange: (String) -> Unit, label: String, modifier: Modifier = Modifier,
    fieldModifier: Modifier = Modifier, focusRequester: FocusRequester? = null, placeholder: String? = null,
    leadingIcon: ImageVector? = null, onClear: (() -> Unit)? = null, enabled: Boolean = true, singleLine: Boolean = true,
    imeAction: ImeAction = ImeAction.Done, onImeAction: () -> Unit = {},
    visualTransformation: VisualTransformation = VisualTransformation.None, showLabel: Boolean = true,
    input: FieldInput = FieldInput.Text) {
    if (!LocalTelevision.current) {
        CinemaTextField(value, onValueChange, label, modifier,
            fieldModifier = if (focusRequester != null) fieldModifier.focusRequester(focusRequester) else fieldModifier,
            placeholder = placeholder, leadingIcon = leadingIcon, onClear = onClear, enabled = enabled, singleLine = singleLine,
            imeAction = imeAction, onImeAction = onImeAction, visualTransformation = visualTransformation, showLabel = showLabel,
            input = input)
        return
    }
    val type = LocalCinemaType.current
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val requester = focusRequester ?: remember { FocusRequester() }
    var editing by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    app.kleer.features.PairedText.register(enabled && focused && editing &&
        visualTransformation == VisualTransformation.None, input, onValueChange)
    var keyboardSeen by remember { mutableStateOf(false) }
    val imeVisible = WindowInsets.isImeVisible
    fun stopEditing() { editing = false; keyboardSeen = false; keyboard?.hide() }
    // Switched off (a code being checked, a link being opened) the field cannot be typed in, but it stays a place the
    // remote's focus can rest: a disabled text field drops focus, and the window then hands it to the first control
    // on screen. So on a television the field itself is never disabled, only read-only and deaf to OK.
    LaunchedEffect(enabled) { if (!enabled && editing) stopEditing() }

    // A read-only field starts no input session on focus. Re-focusing after it becomes editable starts one
    // (and opens the keyboard) exactly once, on explicit activation.
    LaunchedEffect(editing) {
        if (editing) {
            focusManager.clearFocus(force = true)
            requester.requestFocus()
        }
    }
    // The keyboard being dismissed (Back, or the action key) ends editing so the D-pad works again.
    LaunchedEffect(editing, imeVisible) {
        if (!editing) keyboardSeen = false
        else if (imeVisible) keyboardSeen = true
        else if (keyboardSeen) { keyboardSeen = false; editing = false }
    }
    // Losing focus ends editing. The short delay absorbs the transient blur of the re-focus above.
    LaunchedEffect(focused) {
        if (!focused && editing) { delay(160); if (!focused) editing = false }
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (showLabel) CinemaText(label, style = CinemaStyle.LabelM, color = CinemaColors.TextSecondary)
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(CinemaShapes.M)
            .background(if (focused) CinemaColors.Surface3 else CinemaColors.Surface2)
            .fieldHover(enabled)
            .border(if (focused) 2.dp else 1.dp, if (focused) CinemaColors.Accent else CinemaColors.Outline, CinemaShapes.M)
            .padding(start = 16.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            leadingIcon?.let { Icon(it, null, Modifier.size(22.dp), tint = if (focused) CinemaColors.Accent else CinemaColors.TextTertiary) }
            Box(Modifier.weight(1f).padding(vertical = 14.dp)) {
                if (value.isEmpty() && placeholder != null) CinemaText(placeholder, style = CinemaStyle.BodyL,
                    color = CinemaColors.TextTertiary, maxLines = 1)
                BasicTextField(value, onValueChange,
                    fieldModifier.fillMaxWidth()
                        .focusRequester(requester)
                        .semantics { contentDescription = label; if (!enabled) disabled() }
                        .autofill(input, active = editing && enabled, onFill = onValueChange)
                        .onFocusChanged { focused = it.isFocused }
                        .onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            val free = !editing || !imeVisible
                            // Only a single-line field has no use for Up/Down itself; a visible keyboard consumes them
                            // before they get here, so seeing one means the keyboard is gone (or never opened).
                            val vertical = singleLine || free
                            fun leave(direction: FocusDirection): Boolean {
                                if (editing) stopEditing()
                                focusManager.moveFocus(direction)
                                return true
                            }
                            when (event.key) {
                                Key.DirectionCenter, Key.Enter, Key.NumPadEnter ->
                                    if (!editing && enabled) { editing = true; true } else false
                                Key.DirectionUp -> if (vertical) leave(FocusDirection.Up) else false
                                Key.DirectionDown -> if (vertical) leave(FocusDirection.Down) else false
                                Key.DirectionLeft -> if (free) leave(FocusDirection.Left) else false
                                Key.DirectionRight -> if (free) leave(FocusDirection.Right) else false
                                // Back that reaches the field means the keyboard already closed: stop editing, and let
                                // the screen see the key (the keyboard consumed the press that closed it).
                                Key.Back -> { if (editing) stopEditing(); false }
                                else -> false
                            }
                        },
                    enabled = true, readOnly = !editing || !enabled, singleLine = singleLine, maxLines = if (singleLine) 1 else 3,
                    textStyle = type.bodyL.copy(color = if (enabled) CinemaColors.TextPrimary else CinemaColors.TextDisabled),
                    cursorBrush = SolidColor(CinemaColors.Accent),
                    visualTransformation = visualTransformation,
                    keyboardOptions = input.keyboardOptions(imeAction),
                    keyboardActions = KeyboardActions(onAny = { stopEditing(); onImeAction() }))
            }
            if (focused && !editing && enabled) CinemaText("OK to type", style = CinemaStyle.Caption, color = CinemaColors.TextTertiary, maxLines = 1)
            if (onClear != null && value.isNotEmpty()) CinemaIconButton(Icons.Default.Close, "Clear $label", onClear,
                variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
        }
    }
}
