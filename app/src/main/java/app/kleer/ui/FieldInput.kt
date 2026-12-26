package app.kleer.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.AutofillNode
import androidx.compose.ui.autofill.AutofillType
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalAutofill
import androidx.compose.ui.platform.LocalAutofillTree
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType

/**
 * What a text field holds. It picks the keyboard (an email keyboard, a number pad for a code), turns autocorrect and
 * auto-capitals off where they would mangle the value, and tells the system's autofill service what to offer.
 */
@OptIn(ExperimentalComposeUiApi::class)
enum class FieldInput(
    val keyboardType: KeyboardType,
    val capitalization: KeyboardCapitalization,
    val autoCorrect: Boolean,
    val autofill: List<AutofillType>,
) {
    /** Free text: a search, a label. */
    Text(KeyboardType.Text, KeyboardCapitalization.None, true, emptyList()),
    Email(KeyboardType.Email, KeyboardCapitalization.None, false, listOf(AutofillType.EmailAddress)),
    Password(KeyboardType.Password, KeyboardCapitalization.None, false, listOf(AutofillType.Password)),
    /** A one-time code from an email or text: digits only. */
    OneTimeCode(KeyboardType.NumberPassword, KeyboardCapitalization.None, false, listOf(AutofillType.SmsOtpCode)),
    /** A person's name (a profile): capital first letters, no autocorrect, and no autofill of the owner's own name. */
    Name(KeyboardType.Text, KeyboardCapitalization.Words, false, emptyList()),
    /** A service token should not be learned by the keyboard or offered to the password manager. */
    Token(KeyboardType.Password, KeyboardCapitalization.None, false, emptyList()),
    /** Links and magnets are typed exactly, never corrected. */
    Link(KeyboardType.Uri, KeyboardCapitalization.None, false, emptyList());

    fun keyboardOptions(imeAction: ImeAction): KeyboardOptions = KeyboardOptions(capitalization = capitalization,
        autoCorrectEnabled = autoCorrect, keyboardType = keyboardType, imeAction = imeAction)
}

/**
 * Lets the autofill service fill this field (a saved email, a password, a code from a text). It is offered only
 * while [active]: a TV field that is resting (not yet opened with OK) must not pop autofill on focus.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable internal fun Modifier.autofill(input: FieldInput, active: Boolean, onFill: (String) -> Unit): Modifier {
    if (input.autofill.isEmpty()) return this
    val fill by rememberUpdatedState(onFill)
    val node = remember(input) { AutofillNode(input.autofill, onFill = { fill(it) }) }
    val tree = LocalAutofillTree.current
    val autofill = LocalAutofill.current
    var focused by remember { mutableStateOf(false) }
    DisposableEffect(tree, node) { tree += node; onDispose { tree.children.remove(node.id) } }
    LaunchedEffect(autofill, node, focused, active) {
        if (autofill == null || node.boundingBox == null) return@LaunchedEffect
        if (focused && active) autofill.requestAutofillForNode(node) else autofill.cancelAutofillForNode(node)
    }
    return onGloballyPositioned { node.boundingBox = it.boundsInWindow() }.onFocusChanged { focused = it.isFocused }
}
