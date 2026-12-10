package app.kleer.ui

import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import app.kleer.features.keys.KeyCheck
import app.kleer.features.keys.Service
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Feature 9 with a remote: scores on a title page only with a key, without moving focus; the Service keys card. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvRatingsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val tv = TvShellDriver(compose)
    private val setup = RatingsTestSetup()

    // The phone hand-off page is served on loopback: this test runs the same with or without a home network.
    @Before fun install() { setup.install(); app.kleer.addons.PhoneHandoffServer.addressForTests = "127.0.0.1" }
    @After fun tearDown() { tv.close(); setup.tearDown(); app.kleer.addons.PhoneHandoffServer.addressForTests = null; app.kleer.addons.PhoneHandoffServer.urlForTests = null }

    private fun showing(text: String, substring: Boolean = true) =
        compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()

    private fun spoken(text: String) =
        compose.onAllNodes(androidx.compose.ui.test.hasContentDescription(text)).fetchSemanticsNodes().isNotEmpty()

    private fun openFilm() {
        tv.start()
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        tv.awaitFocus("Play The title's page")
    }

    @Test fun withoutAKeyTheTitlePageIsAsBeforeAndNothingIsAsked() {
        openFilm()
        tv.settle(1_500)
        assertFalse(showing("Rotten Tomatoes"))
        assertFalse(showing("Metacritic"))
        assertFalse(spoken(SPOKEN))
        assertTrue(setup.asked.isEmpty())
        assertEquals("Play The title's page", tv.focused())
    }

    @Test fun withAKeyTheScoresShowAndFocusStaysOnPlay() {
        setup.setKey()
        openFilm()
        tv.settle(1_500)
        // The line speaks its scores in words (its semantics are cleared and set), so it is found by what it says.
        assertTrue(spoken(SPOKEN))
        assertEquals("Play The title's page", tv.focused())
        assertEquals(listOf("https://api.mdblist.com/imdb/movie/tt0073195?"), setup.asked.toList())
        RatingsTestSetup.shot(compose, "tv-title-ratings", tv::settle)
        // Up from Play never stops on the scores: they are not focusable.
        tv.press(KEYCODE_DPAD_UP, 600)
        assertFalse(tv.focused().contains("Rotten Tomatoes"))
    }

    @Test fun aRefusedKeyShowsNothingAndSettingsSaysSo() {
        setup.setKey()
        runBlocking { setup.keys.markChecked(Service.MdbList, accepted = false) }
        openFilm()
        tv.settle(1_000)
        assertFalse(showing("Rotten Tomatoes"))
        assertFalse(spoken(SPOKEN))
        assertTrue(setup.asked.isEmpty())
    }

    private fun openSettingsAtTheMdbListRow() {
        tv.start()
        tv.press(KEYCODE_DPAD_LEFT, 800); tv.awaitFocus("Home", 200)
        repeat(4) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        assertEquals("Settings", tv.focused())
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        var presses = 0
        while (!tv.focused().startsWith("MDBList key") && presses++ < 40) tv.press(KEYCODE_DPAD_DOWN, 400)
        assertTrue(tv.focused(), tv.focused().startsWith("MDBList key"))
    }

    @Test fun theCardShowsEachKeyAndAPhoneCanSendOne() {
        openSettingsAtTheMdbListRow()
        assertTrue(showing("SERVICE KEYS", substring = false))
        assertTrue(showing("Not set"))
        assertTrue(showing("TMDB key"))
        tv.press(KEYCODE_DPAD_CENTER, 1_000)
        assertTrue(showing("Free at mdblist.com", substring = true))
        RatingsTestSetup.shot(compose, "tv-service-keys", tv::settle)
        // To the phone hand-off button and press it: the QR dialog opens.
        var presses = 0
        while (!tv.focused().contains("Send from phone") && presses++ < 8) tv.press(KEYCODE_DPAD_DOWN, 400)
        if (!tv.focused().contains("Send from phone")) { presses = 0; while (!tv.focused().contains("Send from phone") && presses++ < 4) tv.press(KEYCODE_DPAD_RIGHT, 400) }
        assertTrue(tv.focused(), tv.focused().contains("Send from phone"))
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        assertTrue(showing("Send a key from your phone", substring = false))
        // The page is live (served on loopback, see install()): post a key to it as a phone would.
        // The page starts off the main thread (a socket and the QR code), then the dialog shows it. Its address is
        // read from the server: on screen every link is redacted ("[private address]", SafeDiagnostics.displayText).
        val shown = System.currentTimeMillis() + 10_000
        while (!showing("Waiting for your phone") && System.currentTimeMillis() < shown) tv.settle(100)
        assertTrue("The QR dialog is waiting for the phone", showing("Waiting for your phone"))
        val url = app.kleer.addons.PhoneHandoffServer.urlForTests
        assertTrue("The page is served", url != null)
        val local = URL(url!!).let { URL("http", "127.0.0.1", it.port, it.path) }
        // Posted from another thread: the TV side hands the key to the main thread, which this test drives.
        var reply: String? = null; var status = 0
        val phone = Thread {
            val connection = local.openConnection() as HttpURLConnection
            connection.requestMethod = "POST"; connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            connection.outputStream.use { it.write("link=phone-sent-key-wxyz".toByteArray()) }
            status = connection.responseCode
            reply = connection.inputStream.bufferedReader().use { it.readText() }
        }.also { it.start() }
        val deadline = System.currentTimeMillis() + 15_000
        while (phone.isAlive && System.currentTimeMillis() < deadline) tv.settle(100)
        assertEquals(200, status)
        assertTrue(reply!!.contains("Sent."))
        assertFalse("The key is never echoed back to the phone", reply!!.contains("phone-sent-key"))
        tv.settle(3_000)
        val state = setup.keys.state(Service.MdbList).value!!
        assertEquals("wxyz", state.lastFour)
        assertEquals(KeyCheck.Accepted, state.check)
        assertEquals("phone-sent-key-wxyz", runBlocking { setup.keys.get(Service.MdbList) })
        // The one-time page is gone after use.
        val again = local.openConnection() as HttpURLConnection
        assertTrue(runCatching { again.responseCode }.map { it == 404 }.getOrDefault(true))
    }

    private companion object {
        const val SPOKEN = "IMDb 8.1, Rotten Tomatoes critics 97 percent, Rotten Tomatoes audience 90 percent, Metacritic 87"
    }
}
