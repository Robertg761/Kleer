package app.kleer.ui

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.autofill.AutofillType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalComposeUiApi::class)
class FieldInputTest {
    @Test fun emailGetsTheEmailKeyboardWithoutCorrectionAndOffersSavedEmails() {
        val options = FieldInput.Email.keyboardOptions(ImeAction.Send)
        assertEquals(KeyboardType.Email, options.keyboardType)
        assertEquals(KeyboardCapitalization.None, options.capitalization)
        assertFalse(options.autoCorrectEnabled!!)
        assertEquals(ImeAction.Send, options.imeAction)
        assertEquals(listOf(AutofillType.EmailAddress), FieldInput.Email.autofill)
    }

    @Test fun oneTimeCodeOpensANumberPadAndOffersTheCodeFromAText() {
        val options = FieldInput.OneTimeCode.keyboardOptions(ImeAction.Done)
        assertEquals(KeyboardType.NumberPassword, options.keyboardType)
        assertFalse(options.autoCorrectEnabled!!)
        assertEquals(listOf(AutofillType.SmsOtpCode), FieldInput.OneTimeCode.autofill)
    }

    @Test fun passwordIsNeverCorrectedAndOffersSavedPasswords() {
        val options = FieldInput.Password.keyboardOptions(ImeAction.Done)
        assertEquals(KeyboardType.Password, options.keyboardType)
        assertFalse(options.autoCorrectEnabled!!)
        assertEquals(listOf(AutofillType.Password), FieldInput.Password.autofill)
    }

    @Test fun linksAndTokensAreTypedExactly() {
        val options = FieldInput.Link.keyboardOptions(ImeAction.Go)
        assertEquals(KeyboardType.Uri, options.keyboardType)
        assertEquals(KeyboardCapitalization.None, options.capitalization)
        assertFalse(options.autoCorrectEnabled!!)
        assertTrue(FieldInput.Link.autofill.isEmpty())
    }

    @Test fun plainTextKeepsTheDefaultKeyboard() {
        val options = FieldInput.Text.keyboardOptions(ImeAction.Search)
        assertEquals(KeyboardType.Text, options.keyboardType)
        assertTrue(options.autoCorrectEnabled!!)
        assertEquals(ImeAction.Search, options.imeAction)
    }
}
