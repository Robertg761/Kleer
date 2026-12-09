package app.kleer.core.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountClientTest {
    private fun clientAnswering(status: Int) = AccountClient(AccountConfig("https://service.test", "key", "https://web.test"),
        HttpTransport { _, _, _ -> status to "{}" })

    private fun requestFails(status: Int): AccountException =
        runCatching { clientAnswering(status).requestCode("someone@example.com") }.exceptionOrNull() as AccountException

    @Test fun askingForACodeNeverSaysTheCodeWasWrong() {
        assertTrue(requestFails(500) is AccountException.Service)
        assertTrue(requestFails(503) is AccountException.Service)
        assertTrue(requestFails(429) is AccountException.Service)
        val refused = requestFails(400)
        assertTrue(refused is AccountException.Refused)
        assertEquals("Kleer couldn't send a code to that address. Check the email and try again.", refused.message)
    }

    @Test fun aWrongCodeIsStillCalledThat() {
        val failure = runCatching { clientAnswering(403).verifyCode("someone@example.com", "123456") }.exceptionOrNull()
        assertTrue(failure is AccountException.WrongCode)
    }
}
