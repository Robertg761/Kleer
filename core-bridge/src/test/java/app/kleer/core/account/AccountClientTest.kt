package app.kleer.core.account

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountClientTest {
    private val config = AccountConfig("https://service.test", "key", "https://web.test")
    private fun clientAnswering(status: Int, body: String = "{}") = AccountClient(config, HttpTransport { _, _, _ -> status to body })

    private fun requestFails(status: Int): AccountException =
        runCatching { clientAnswering(status).requestCode("someone@example.com") }.exceptionOrNull() as AccountException

    @Test fun askingForACodeNeverSaysTheCodeWasWrong() {
        assertTrue(requestFails(500) is AccountException.Service)
        assertTrue(requestFails(503) is AccountException.Service)
        assertTrue(requestFails(429) is AccountException.RateLimited)
        val refused = requestFails(400)
        assertTrue(refused is AccountException.Refused)
        assertEquals("Kleer couldn't send a code to that address. Check the email and try again.", refused.message)
    }

    @Test fun aWrongCodeIsStillCalledThat() {
        val failure = runCatching { clientAnswering(403).verifyCode("someone@example.com", "123456") }.exceptionOrNull()
        assertTrue(failure is AccountException.WrongCode)
    }

    @Test fun verificationSendsTheWholeCodeAsDigitsIncludingLeadingZeros() {
        val sent = mutableListOf<String>()
        val client = AccountClient(config, HttpTransport { url, headers, body ->
            assertEquals("https://service.test/auth/v1/verify", url)
            assertEquals("key", headers["apikey"])
            val request = Json.parseToJsonElement(body).jsonObject
            assertEquals("email", request.getValue("type").jsonPrimitive.content)
            assertEquals("someone@example.com", request.getValue("email").jsonPrimitive.content)
            sent += request.getValue("token").jsonPrimitive.content
            200 to """{"access_token":"session"}"""
        })
        for (code in listOf("012 345", "٠١٢٣-٤٥٦٧", "0123456789")) {
            assertEquals("session", client.verifyCode(" someone@example.com ", code))
        }
        assertEquals(listOf("012345", "01234567", "0123456789"), sent)
        for (invalid in listOf("12345", "12345678901", "0123x4567")) {
            assertThrows(AccountException.WrongCode::class.java) { client.verifyCode("someone@example.com", invalid) }
        }
        assertEquals(3, sent.size)
    }

    @Test fun onlyAnInvalidOrExpiredCodeAsksForAnotherCode() {
        fun failure(status: Int, body: String) = assertThrows(AccountException::class.java) {
            clientAnswering(status, body).verifyCode("someone@example.com", "01234567")
        }
        assertTrue(failure(403, """{"error_code":"otp_expired"}""") is AccountException.WrongCode)
        assertTrue(failure(429, "{}") is AccountException.RateLimited)
        for (status in listOf(401, 500, 503)) {
            assertTrue(failure(status, """{"msg":"private server detail"}""") is AccountException.Service)
        }
        assertTrue(failure(403, """{"error_code":"otp_disabled"}""") is AccountException.Service)
        assertTrue(failure(500, """{"error_code":"otp_expired"}""") is AccountException.Service)
        for (body in listOf("{}", """{"access_token":""}""", """{"access_token":{}}""")) {
            assertTrue(failure(200, body) is AccountException.Service)
        }
    }

    @Test fun restrictedEmailDeliveryIsNotReportedAsAnAddressTypo() {
        val client = clientAnswering(400, """{"error_code":"email_address_not_authorized","msg":"private"}""")
        val failure = assertThrows(AccountException.Refused::class.java) { client.requestCode("someone@example.com") }
        assertEquals("Kleer can't send sign-in emails to this address yet.", failure.message)
        assertThrows(AccountException.Service::class.java) {
            clientAnswering(422, """{"error_code":"signup_disabled"}""").requestCode("someone@example.com")
        }
    }
}
