package app.kleer.account

import app.kleer.core.account.AccountException
import org.junit.Assert.*
import org.junit.Test

/** Issue #9: an account failure carries an error tone, so it can't be shown like a success. */
class AccountMessageTest {
    @Test fun failuresAreErrorsInTheAccountErrorsOwnWords() {
        val offline = AccountMessage.failure(AccountException.Offline())
        assertEquals(AccountMessage.Tone.Error, offline.tone)
        assertEquals(AccountException.Offline().message, offline.text)
        val unknown = AccountMessage.failure(IllegalStateException("secret detail"))
        assertEquals(AccountMessage.Tone.Error, unknown.tone)
        assertFalse(unknown.text.contains("secret"))
    }

    @Test fun successesAreSuccesses() {
        assertEquals(AccountMessage.Tone.Success, AccountMessage.success(AccountController.importSummary(3, 1)).tone)
        assertNotEquals(AccountMessage.success("x"), AccountMessage.error("x"))
    }
}
