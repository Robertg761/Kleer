// Desktop override of app/.../ui/TvSafeTextField.kt. A computer has a hardware keyboard even
// when Kleer is using the TV layout. A focused field is editable and arrows move the caret.
package app.kleer.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.VisualTransformation

@Composable fun TvSafeTextField(value: String, onValueChange: (String) -> Unit, label: String, modifier: Modifier = Modifier,
    fieldModifier: Modifier = Modifier, focusRequester: FocusRequester? = null, placeholder: String? = null,
    leadingIcon: ImageVector? = null, onClear: (() -> Unit)? = null, enabled: Boolean = true, singleLine: Boolean = true,
    imeAction: ImeAction = ImeAction.Done, onImeAction: () -> Unit = {},
    visualTransformation: VisualTransformation = VisualTransformation.None, showLabel: Boolean = true,
    input: FieldInput = FieldInput.Text) {
    CinemaTextField(value, onValueChange, label, modifier,
        fieldModifier = if (focusRequester != null) fieldModifier.focusRequester(focusRequester) else fieldModifier,
        placeholder = placeholder, leadingIcon = leadingIcon, onClear = onClear, enabled = enabled, singleLine = singleLine,
        imeAction = imeAction, onImeAction = onImeAction, visualTransformation = visualTransformation, showLabel = showLabel,
        input = input)
}
