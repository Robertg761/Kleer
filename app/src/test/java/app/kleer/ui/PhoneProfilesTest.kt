package app.kleer.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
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

/** Profiles on a phone: "Who's watching?" at start, the avatar in the top bar, a visible way out, and the editor. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneProfilesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var core: app.kleer.core.CoreFacade? = null

    @After fun tearDown() { core?.close(); AccountRuntime.install(null); TvShellDriver.forgetSharedPlayer() }

    private fun start(vararg names: String): StandInAccountService {
        val standIn = TvShellDriver.standInCore(signedInAs = "robert@example.com").also { core = it }
        val service = StandInAccountService(names.toList())
        runBlocking { service.install(standIn).refreshProfiles() }
        compose.mainClock.autoAdvance = false
        compose.setContent { KleerTheme(false) { PhoneShell(standIn, null, {}) } }
        settle(2_000)
        return service
    }
    private fun tap(tag: String) { compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick); settle(1_000) }
    private fun tapText(text: String) { compose.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick); settle(1_000) }
    private fun tapLabelled(description: String) {
        compose.onAllNodes(hasContentDescription(description)).onFirst().performSemanticsAction(SemanticsActions.OnClick); settle(1_500)
    }
    private fun showing(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun labelled(description: String) = compose.onAllNodesWithContentDescription(description).fetchSemanticsNodes().isNotEmpty()
    private fun top(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.top

    @Test fun whoIsWatchingAtStartThenFromTheTopBarWithAWayOut() {
        start("Robert", "Sam", "Kids")
        compose.onNodeWithText("Who's watching?").assertIsDisplayed()
        // At start there is nothing to go back to, so there is no Close; the system's Back leaves the app.
        assertFalse(labelled("Close"))
        shot("phone-whos-watching")
        tap("profile-Robert")
        assertFalse(showing("Who's watching?"))
        shot("phone-home-avatar")
        // Opened from the avatar in the top bar, it can be closed again from a button in the corner.
        tapLabelled("Profile: Robert")
        compose.onNodeWithText("Who's watching?").assertIsDisplayed()
        compose.onNodeWithText("Watching now").assertIsDisplayed()
        shot("phone-whos-watching-in-app")
        tapLabelled("Close")
        assertFalse(showing("Who's watching?"))
        // Manage has a Back arrow of its own; tiles open their editors.
        tapLabelled("Profile: Robert")
        tapText("Manage profiles")
        compose.onNodeWithText("Done").assertIsDisplayed()
        shot("phone-manage-profiles")
        tapLabelled("Back")
        compose.onNodeWithText("Who's watching?").assertIsDisplayed()
        tapText("Manage profiles")
        tap("profile-Kids")
        compose.onNodeWithText("Edit profile").assertIsDisplayed()
        shot("phone-edit-profile")
        tapText("Delete profile")
        compose.onNodeWithText("Delete Kids?").assertIsDisplayed()
        shot("phone-delete-confirm")
        tapText("Keep profile")
        compose.onNodeWithText("Delete profile").assertIsDisplayed()
    }

    @Test fun threeToARowSoSixProfilesAreTwoRows() {
        start("Robert", "Sam", "Kids", "Ana", "Bo", "Christopher Robin")
        val screen = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertEquals(top("profile-Robert"), top("profile-Kids"), 0.5f)
        assertEquals(top("profile-Ana"), top("profile-Christopher Robin"), 0.5f)
        assertTrue(top("profile-Ana") > top("profile-Robert"))
        assertTrue(compose.onNodeWithText("Manage profiles").fetchSemanticsNode().boundsInRoot.bottom <= screen.bottom)
        shot("phone-six-profiles")
    }

    @Test fun addingAProfileAndSwitchingToIt() {
        val service = start("Robert", "Sam")
        tap("profile-add")
        compose.onNodeWithText("Add profile").assertIsDisplayed()
        shot("phone-add-profile")
        // No name: the reason shows under the field and nothing is saved.
        tap("profile-save")
        compose.onNodeWithText("Give the profile a name.").assertIsDisplayed()
        tapText("Back")
        compose.onNodeWithText("Who's watching?").assertIsDisplayed()
        // Sam's Home after the switch, with Sam's avatar in the top bar.
        tap("profile-Sam")
        settle(2_000)
        assertEquals("p1", service.current)
        assertFalse(showing("Who's watching?"))
        assertTrue(labelled("Profile: Sam"))
        assertTrue(showing("Bluey"))
        shot("phone-after-switch")
    }

    @Config(qualifiers = "w852dp-h393dp-land-xxhdpi")
    @Test fun onItsSideEverythingFitsOneScreen() {
        start("Robert", "Sam", "Kids", "Ana", "Bo")
        val screen = compose.onRoot().fetchSemanticsNode().boundsInRoot
        // One row of tiles with the button under it, nothing below the fold.
        assertEquals(top("profile-Robert"), top("profile-add"), 0.5f)
        assertTrue(compose.onNodeWithText("Manage profiles").fetchSemanticsNode().boundsInRoot.bottom <= screen.bottom)
        shot("phone-landscape-whos-watching")
        tapText("Manage profiles"); tap("profile-Sam")
        compose.onNodeWithText("Edit profile").assertIsDisplayed()
        // Save and Delete share a row, so neither is under the fold.
        assertTrue(compose.onNodeWithText("Delete profile").fetchSemanticsNode().boundsInRoot.bottom <= screen.bottom)
        assertEquals(top("profile-save"), compose.onNodeWithText("Delete profile").fetchSemanticsNode().boundsInRoot.top, 0.5f)
        shot("phone-landscape-edit-profile")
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
