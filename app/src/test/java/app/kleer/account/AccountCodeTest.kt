package app.kleer.account

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.kleer.core.account.AccountClient
import app.kleer.core.account.AccountConfig
import app.kleer.core.account.AccountSync
import app.kleer.core.account.HttpTransport
import app.kleer.ui.KleerTheme
import app.kleer.ui.TvShellDriver
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
class AccountCodeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun phoneSubmitsTheEntireEmailCodeAndClearsItOnResend() {
        val sent = CopyOnWriteArrayList<String>()
        val transport = HttpTransport { url, _, body ->
            when {
                url.endsWith("/otp") -> 200 to "{}"
                url.endsWith("/verify") -> {
                    val code = Json.parseToJsonElement(body).jsonObject.getValue("token").jsonPrimitive.content
                    sent += code
                    if (code == "009988") 200 to """{"access_token":"session"}""" else 403 to """{"error_code":"otp_expired"}"""
                }
                else -> 503 to "{}"
            }
        }
        val scope = MainScope()
        val core = TvShellDriver.standInCore()
        try {
            val client = AccountClient(AccountConfig("https://service.test", "key", "https://web.test"), transport)
            val controller = AccountController(scope, AccountSync(core, client), false)
            compose.setContent { KleerTheme(false) { AccountScreen(controller) {} } }
            compose.onNodeWithText("Sign in with email").performClick()
            compose.onNodeWithTag("account-email").performTextInput("someone@example.com")
            compose.onNodeWithText("Email me a code").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("account-code").fetchSemanticsNodes().isNotEmpty() }
            val field = compose.onNodeWithTag("account-code")
            val submit = compose.onNodeWithText("Sign in")
            field.performTextInput("12345")
            submit.assertIsNotEnabled()
            field.performTextReplacement("01234567890")
            submit.assertIsNotEnabled()
            field.performTextReplacement("0123x4567")
            submit.assertIsNotEnabled()
            field.performTextReplacement("0123 4567")
            submit.performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("account-message").fetchSemanticsNodes().isNotEmpty() }
            assertEquals("01234567", sent.single())

            compose.onNodeWithText("Send a new code").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithText("A new code is on its way", substring = true).fetchSemanticsNodes().isNotEmpty() }
            submit.assertIsNotEnabled()
            field.performTextInput("001234")
            field.performImeAction()
            compose.waitUntil(5_000) { compose.onAllNodesWithText("invalid or expired", substring = true).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(listOf("01234567", "001234"), sent.toList())

            field.performTextReplacement("009988")
            submit.performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithText("Your code worked", substring = true).fetchSemanticsNodes().isNotEmpty() }
            submit.assertIsNotEnabled()
            field.assertTextEquals("")
        } finally {
            scope.cancel()
            core.close()
        }
    }
}
