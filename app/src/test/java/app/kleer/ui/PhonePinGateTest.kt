package app.kleer.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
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
import org.robolectric.shadows.ShadowLooper

/** A protected profile by touch: the PIN pad on "Who's watching?", a wrong PIN, Cancel, and leaving a kids profile. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhonePinGateTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var core: app.kleer.core.CoreFacade? = null

    @After fun tearDown() { core?.close(); AccountRuntime.install(null); TvShellDriver.forgetSharedPlayer(); uninstallPins() }

    /** Pins are installed before the shell starts: its profiles screen takes the guard in use then. */
    private fun start(vararg names: String, current: String = "p0", pins: () -> Unit): StandInAccountService {
        pins()
        val standIn = TvShellDriver.standInCore(signedInAs = "robert@example.com").also { core = it }
        val service = StandInAccountService(names.toList(), current)
        runBlocking { service.install(standIn).refreshProfiles() }
        compose.mainClock.autoAdvance = false
        compose.setContent { KleerTheme(false) { PhoneShell(standIn, null, {}) } }
        settle(2_000)
        return service
    }
    private fun tap(tag: String) { compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick); settle(300) }
    private fun type(pin: String) { pin.forEach { tap("pin-key-$it") }; settle(1_500) }
    private fun showing(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun padShows() = compose.onAllNodesWithTag("pin-pad").fetchSemanticsNodes().isNotEmpty()

    @Test fun aProtectedProfileAsksItsPinByTouch() {
        val service = start("Robert", "Sam") { installPins("p1" to "2580") }
        tap("profile-Sam")
        assertTrue(padShows()); assertTrue(showing("Enter Sam's PIN"))
        shot("phone-pin-pad")
        type("1111")
        assertTrue(showing("Wrong PIN. 4 tries left.")); assertEquals("p0", service.current)
        tap("pin-cancel")
        assertFalse(padShows()); assertEquals("p0", service.current)
        tap("profile-Sam")
        type("2580")
        assertEquals("p1", service.current); assertFalse(padShows())
    }

    @Test fun fiveWrongTriesLockThePad() {
        val service = start("Robert", "Sam") { installPins("p1" to "2580") }
        tap("profile-Sam")
        repeat(5) { type("0000") }
        assertTrue(showing("Too many wrong tries. Try again in 30 seconds."))
        type("2580")
        assertEquals("locked: even the right PIN waits", "p0", service.current)
    }

    @Test fun leavingAKidsProfileNeedsTheMainProfilesPin() {
        val service = start("Robert", "Mia", "Sam", current = "p1") { installPins("p0" to "1357", kids = listOf("p1")) }
        // At start Mia (a kids profile with no PIN of her own) is chosen freely.
        tap("profile-Mia"); settle(1_000)
        assertFalse(padShows()); assertFalse(showing("Who's watching?"))
        // From Mia to Sam (no PIN): Robert's PIN, because Mia is a kids profile.
        compose.onAllNodes(androidx.compose.ui.test.hasContentDescription("Profile: Mia"))[0].performSemanticsAction(SemanticsActions.OnClick); settle(1_500)
        tap("profile-Sam")
        assertTrue(showing("Enter Robert's PIN"))
        type("1357")
        assertEquals("p2", service.current)
    }

    private fun settle(ms: Long) {
        var left = ms
        while (left > 0) { compose.mainClock.advanceTimeBy(minOf(50, left)); left -= 50; Thread.sleep(5); ShadowLooper.idleMainLooper() }
    }

    private fun shot(name: String) {
        val dir = System.getProperty("kleer.shots") ?: return
        settle(300)
        val window = compose.activity.window
        val bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
        var result = -1
        compose.runOnUiThread { android.view.PixelCopy.request(window, bitmap, { result = it }, android.os.Handler(android.os.Looper.getMainLooper())) }
        val deadline = System.currentTimeMillis() + 5_000
        while (result == -1 && System.currentTimeMillis() < deadline) settle(50)
        File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
