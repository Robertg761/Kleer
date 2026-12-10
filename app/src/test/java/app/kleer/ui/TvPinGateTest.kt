package app.kleer.ui

import android.graphics.Bitmap
import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import app.kleer.account.AccountRuntime
import app.kleer.account.StandInAccountService
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A protected profile with a remote: the number pad on "Who's watching?", wrong PINs, Back, and the rail's switcher. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvPinGateTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val driver = TvShellDriver(compose)
    private lateinit var core: app.kleer.core.CoreFacade

    @After fun tearDown() { driver.close(); AccountRuntime.install(null); uninstallPins() }

    private fun signedIn(vararg names: String): StandInAccountService {
        core = TvShellDriver.standInCore(signedInAs = "robert@example.com")
        val service = StandInAccountService(names.toList())
        runBlocking { service.install(core).refreshProfiles() }
        return service
    }
    private fun key(code: Int, to: String) { driver.press(code); driver.awaitFocus(to, 200) }
    private fun showing(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun padShows() = compose.onAllNodesWithTag("pin-pad").fetchSemanticsNodes().isNotEmpty()

    @Test fun aProtectedProfileAsksItsPinOnANumberPadDrivenByTheRemote() {
        val service = signedIn("Robert", "Sam")
        installPins("p1" to "1236")
        driver.start(core, initialFocus = "Robert")
        key(KEYCODE_DPAD_RIGHT, "Sam")
        driver.press(KEYCODE_DPAD_CENTER); driver.awaitFocus("1", 300)
        assertTrue(padShows()); assertTrue(showing("Enter Sam's PIN"))
        shot("tv-pin-pad")
        // Back cancels: the tiles again, focus on Sam, nothing switched.
        driver.press(KEYCODE_BACK); driver.awaitFocus("Sam", 300)
        assertFalse(padShows()); assertEquals("p0", service.current)
        driver.press(KEYCODE_DPAD_CENTER); driver.awaitFocus("1", 300)
        // A wrong PIN by the pad's keys: 1, 1, 1, 1.
        repeat(4) { driver.press(KEYCODE_DPAD_CENTER, 150) }
        driver.settle(600)
        assertTrue(showing("Wrong PIN. 4 tries left."))
        assertEquals("p0", service.current)
        shot("tv-pin-wrong")
        // 1, 2, 3, then Down to 6.
        driver.press(KEYCODE_DPAD_CENTER, 150)
        key(KEYCODE_DPAD_RIGHT, "2"); driver.press(KEYCODE_DPAD_CENTER, 150)
        key(KEYCODE_DPAD_RIGHT, "3"); driver.press(KEYCODE_DPAD_CENTER, 150)
        key(KEYCODE_DPAD_DOWN, "6"); driver.press(KEYCODE_DPAD_CENTER, 150)
        driver.settle(2_000)
        assertEquals("p1", service.current)
        assertFalse(padShows())
    }

    @Test fun theRemotesDigitKeysWorkAndTheRailSwitcherAsksToo() {
        val service = signedIn("Robert", "Sam")
        installPins("p1" to "4321")
        driver.start(core, initialFocus = "Robert")
        driver.press(KEYCODE_DPAD_CENTER)
        driver.awaitFocus("More info about Film 1")
        // The rail's profile entry opens "Who's watching?"; Sam still asks.
        driver.press(KEYCODE_DPAD_LEFT); driver.awaitFocus("Home", 200)
        driver.press(KEYCODE_DPAD_UP); driver.awaitFocus("Profile: Robert. Switch profile", 200)
        driver.press(KEYCODE_DPAD_CENTER); driver.awaitFocus("Robert", 300)
        key(KEYCODE_DPAD_RIGHT, "Sam")
        driver.press(KEYCODE_DPAD_CENTER); driver.awaitFocus("1", 300)
        listOf(KEYCODE_4, KEYCODE_3, KEYCODE_2, KEYCODE_1).forEach { driver.press(it, 100) }
        driver.settle(2_000)
        assertEquals("p1", service.current)
    }

    @Test fun aSingleProtectedProfileAsksAtStart() {
        signedIn("Robert")
        installPins("p0" to "1111")
        driver.start(core, initialFocus = null)
        driver.awaitFocusWhere { it == "Robert" || it == "1" }
        if (driver.focused() == "Robert") driver.press(KEYCODE_DPAD_CENTER)
        driver.awaitFocus("1", 300)
        assertTrue(showing("Enter Robert's PIN"))
        repeat(4) { driver.press(KEYCODE_DPAD_CENTER, 150) }
        driver.settle(2_000)
        assertFalse(padShows())
    }

    private fun shot(name: String) {
        val dir = System.getProperty("kleer.shots") ?: return
        driver.settle(300)
        val window = compose.activity.window
        val bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
        var result = -1
        compose.runOnUiThread { android.view.PixelCopy.request(window, bitmap, { result = it }, android.os.Handler(android.os.Looper.getMainLooper())) }
        val deadline = System.currentTimeMillis() + 5_000
        while (result == -1 && System.currentTimeMillis() < deadline) driver.settle(50)
        File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
