package app.kleer.ui

import android.graphics.Bitmap
import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import app.kleer.account.AccountRuntime
import app.kleer.account.StandInAccountService
import java.io.File
import java.util.concurrent.CountDownLatch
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

/**
 * Profiles with a remote: "Who's watching?" when the app starts, the rail's profile entry, switching, and adding,
 * editing and deleting. Every step says where focus is, because a remote that loses focus is a dead remote.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvProfilesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val driver = TvShellDriver(compose)
    private lateinit var core: app.kleer.core.CoreFacade
    private var held: CountDownLatch? = null
    /** What the viewer is told when the account service fails. */
    private val NO_ANSWER = app.kleer.core.account.AccountException.Service().message!!

    @After fun tearDown() { held?.countDown(); driver.close(); AccountRuntime.install(null) }

    private fun signedIn(vararg names: String, current: String = "p0", fetched: Boolean = true): StandInAccountService {
        core = TvShellDriver.standInCore(signedInAs = "robert@example.com")
        val service = StandInAccountService(names.toList(), current)
        val sync = service.install(core)
        if (fetched) runBlocking { sync.refreshProfiles() }
        return service
    }

    private fun right(to: String) { driver.press(KEYCODE_DPAD_RIGHT); driver.awaitFocus(to, 200) }
    private fun left(to: String) { driver.press(KEYCODE_DPAD_LEFT); driver.awaitFocus(to, 200) }
    private fun up(to: String) { driver.press(KEYCODE_DPAD_UP); driver.awaitFocus(to, 200) }
    private fun down(to: String) { driver.press(KEYCODE_DPAD_DOWN); driver.awaitFocus(to, 200) }
    private fun ok(to: String, settle: Long = 600) { driver.press(KEYCODE_DPAD_CENTER); driver.awaitFocus(to, settle) }
    private fun back(to: String) { driver.press(KEYCODE_BACK); driver.awaitFocus(to, 600) }
    private fun showing(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun onProfiles() = compose.onAllNodesWithTag("profiles-screen").fetchSemanticsNodes().isNotEmpty()

    /** Everything a remote can reach is on the screen whole: nothing sits under the bottom edge. */
    private fun assertWhollyOnScreen(vararg texts: String) {
        val screen = compose.onRoot().fetchSemanticsNode().boundsInRoot
        for (text in texts) {
            val bounds = compose.onNodeWithText(text).fetchSemanticsNode().boundsInRoot
            assertTrue("$text at $bounds is not wholly inside $screen", bounds.top >= 0f && bounds.bottom <= screen.bottom && bounds.left >= 0f && bounds.right <= screen.right)
        }
    }

    @Test fun externalSearchCannotDismissTheProfileChooser() {
        signedIn("Robert", "Sam")
        driver.start(core, initialFocus = "Robert")
        app.kleer.platform.PlatformInbox.post(app.kleer.platform.PlatformRequest.Search("Film"))
        driver.settle(600)
        assertTrue(app.kleer.platform.PlatformInbox.pending.value == null)
        assertTrue(onProfiles())
        assertEquals("Robert", driver.focused())
    }

    @Test fun whoIsWatchingAtStartKeepsFocusWithinReachAndBackLeavesTheApp() {
        signedIn("Robert", "Sam", "Kids")
        driver.start(core, initialFocus = "Robert")
        compose.onNodeWithText("Who's watching?").assertIsDisplayed()
        // Nobody is watching yet: the profile used last is only where focus starts.
        assertFalse(showing("Watching now"))
        shot("tv-whos-watching")
        right("Sam"); right("Kids"); right("Add profile")
        driver.press(KEYCODE_DPAD_RIGHT); assertEquals("Add profile", driver.focused())
        down("Manage profiles")
        // The button is alone on its line: Left and Right stay on it instead of jumping up into the tiles.
        driver.press(KEYCODE_DPAD_LEFT); assertEquals("Manage profiles", driver.focused())
        driver.press(KEYCODE_DPAD_RIGHT); assertEquals("Manage profiles", driver.focused())
        // Up returns to the tile focus came from, not to whichever is above the button's middle.
        up("Add profile")
        left("Kids"); left("Sam")
        down("Manage profiles"); up("Sam")
        left("Robert")
        driver.press(KEYCODE_DPAD_LEFT); assertEquals("Robert", driver.focused())
        // Nothing is behind the question at start: Back leaves the app, as on the big streaming apps.
        driver.press(KEYCODE_BACK)
        assertTrue(compose.activity.isFinishing)
    }

    @Test fun theProfileInUseGoesHomeAndTheRailEntryOpensAndGetsFocusBack() {
        signedIn("Robert", "Sam", "Kids")
        driver.start(core, initialFocus = "Robert")
        ok("More info about Film 1")
        assertFalse(onProfiles())
        // Left to the rail, Up to the profile at its top, OK: "Who's watching?" again, on the profile in use.
        left("Home"); up("Profile: Robert. Switch profile")
        shot("tv-rail-profile")
        ok("Robert")
        compose.onNodeWithText("Watching now").assertIsDisplayed()
        shot("tv-whos-watching-in-app")
        // Back leaves it with nothing switched, and focus is back on the rail entry that opened it.
        back("Profile: Robert. Switch profile")
        assertFalse(onProfiles())
        // OK on the profile already in use closes it the same way: it is not a trip to Home.
        ok("Robert"); right("Sam"); left("Robert")
        ok("Profile: Robert. Switch profile")
        assertFalse(onProfiles())
    }

    @Test fun switchingHoldsTheScreenThenLandsOnTheOtherPersonsHome() {
        val service = signedIn("Robert", "Sam", "Kids")
        driver.start(core, initialFocus = "Robert")
        right("Sam")
        service.hold = CountDownLatch(1).also { held = it }
        driver.press(KEYCODE_DPAD_CENTER, settleAfter = 900)
        // The tile keeps focus while the switch runs, and the screen says what is happening.
        assertEquals("Sam", driver.focused())
        compose.onNodeWithText("Switching to Sam…").assertIsDisplayed()
        shot("tv-switching")
        // Back and another OK wait for the switch: leaving in the middle would drop the viewer somewhere else when it ends.
        driver.press(KEYCODE_BACK); driver.press(KEYCODE_DPAD_RIGHT); driver.press(KEYCODE_DPAD_CENTER)
        assertTrue(onProfiles()); assertFalse(compose.activity.isFinishing)
        assertEquals("one switch, however often OK is pressed", 1, service.calls.count { it == "api/datastorePut" })
        service.hold = null; held?.countDown()
        driver.awaitFocus("More info about Film 1")
        assertEquals("p1", service.current)
        // Sam's Home: their Continue watching, and the rail says who is watching.
        assertTrue(showing("Bluey")); assertFalse(showing("Interstellar"))
        shot("tv-after-switch")
        left("Home"); up("Profile: Sam. Switch profile")
    }

    @Test fun aFailedSwitchLeavesFocusOnTheTileAndTheRemoteWorking() {
        val service = signedIn("Robert", "Sam", "Kids")
        driver.start(core, initialFocus = "Robert")
        right("Sam"); right("Kids")
        // Refused at once.
        service.failing += "api/datastorePut"
        driver.press(KEYCODE_DPAD_CENTER, settleAfter = 1_500)
        assertEquals("Kids", driver.focused())
        shot("tv-switch-failed")
        compose.onNodeWithText(NO_ANSWER).assertIsDisplayed()
        assertWhollyOnScreen("Manage profiles")
        left("Sam"); right("Kids")
        // Refused after a slow wait: the same.
        service.hold = CountDownLatch(1).also { held = it }
        driver.press(KEYCODE_DPAD_CENTER, settleAfter = 2_500)
        assertEquals("Kids", driver.focused())
        service.hold = null; held?.countDown()
        driver.settle(1_500)
        assertEquals("Kids", driver.focused())
        down("Manage profiles"); up("Kids")
        // And it works once the service is back.
        service.failing.clear()
        ok("More info about Film 1")
        assertEquals("p2", service.current)
    }

    @Test fun addingAProfile() {
        val service = signedIn("Robert", "Sam")
        driver.start(core, initialFocus = "Robert")
        right("Sam"); right("Add profile")
        ok("Name")
        compose.onNodeWithText("Add profile").assertIsDisplayed()
        // Back from the editor returns to the tile that opened it.
        back("Add profile")
        ok("Name")
        // Save with no name says so under the field, and focus stays put.
        down("Coral"); down("Save")
        driver.press(KEYCODE_DPAD_CENTER, settleAfter = 600)
        assertEquals("Save", driver.focused())
        compose.onNodeWithText("Give the profile a name.").assertIsDisplayed()
        up("Coral"); up("Name")
        // OK opens the field for typing; the keyboard's Done ends typing and moves on to Save. It does not save.
        driver.press(KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("profile-name").performTextInput("Ana")
        compose.onNodeWithTag("profile-name").performImeAction()
        driver.awaitFocus("Save", 300)
        assertEquals(listOf("Robert", "Sam"), service.profiles.map { it.name })
        assertFalse(showing("Give the profile a name."))
        // Up from Save arrives on the colour in use; moving along the row chooses, and the avatar shows it at once.
        up("Coral"); right("Amber"); right("Violet"); left("Amber")
        shot("tv-add-profile")
        assertWhollyOnScreen("Save")
        down("Save")
        // A failed save keeps focus on Save with the reason in view.
        service.failing += "profiles/save"
        driver.press(KEYCODE_DPAD_CENTER, settleAfter = 1_500)
        assertEquals("Save", driver.focused())
        shot("tv-save-failed")
        compose.onNodeWithText(NO_ANSWER).assertIsDisplayed()
        service.failing.clear()
        // Saved: back on "Who's watching?" with focus on the new profile.
        ok("Ana")
        assertEquals(listOf("Robert" to 0, "Sam" to 1, "Ana" to 3), service.profiles.map { it.name to it.color })
        compose.onNodeWithText("Who's watching?").assertIsDisplayed()
        shot("tv-after-add")
    }

    @Test fun managingEditingAndDeleting() {
        val service = signedIn("Robert", "Sam", "Kids")
        driver.start(core, initialFocus = "Robert")
        down("Manage profiles")
        // The button keeps focus as it becomes Done, so OK twice is Manage and back again, never something else.
        ok("Done")
        compose.onNodeWithText("Manage profiles").assertIsDisplayed()
        ok("Manage profiles")
        compose.onNodeWithText("Who's watching?").assertIsDisplayed()
        ok("Done")
        up("Robert"); right("Sam")
        shot("tv-manage-profiles")
        ok("Name")
        compose.onNodeWithText("Edit profile").assertIsDisplayed()
        // The whole editor is on one screen.
        assertWhollyOnScreen("Edit profile", "Save", "Delete profile")
        shot("tv-edit-profile")
        // Down the form: the colour in use, Save, Delete. Left and Right go nowhere from the full-width controls.
        driver.press(KEYCODE_DPAD_LEFT); assertEquals("Name", driver.focused())
        down("Blue"); down("Save"); down("Delete profile")
        driver.press(KEYCODE_DPAD_LEFT); driver.press(KEYCODE_DPAD_RIGHT); assertEquals("Delete profile", driver.focused())
        // The question opens on the safe answer and is on screen whole.
        ok("Keep profile")
        compose.onNodeWithText("Delete Sam?").assertIsDisplayed()
        assertWhollyOnScreen("Keep profile", "Delete")
        shot("tv-delete-confirm")
        // Back answers "keep"; so does the button, and both hand focus back to Delete profile.
        back("Delete profile")
        ok("Keep profile"); ok("Delete profile")
        ok("Keep profile"); right("Delete")
        // A failed delete leaves focus on Delete with the reason in view.
        service.failing += "profiles/remove"
        driver.press(KEYCODE_DPAD_CENTER, settleAfter = 1_500)
        assertEquals("Delete", driver.focused())
        compose.onNodeWithText(NO_ANSWER).assertIsDisplayed()
        service.failing.clear()
        // Deleted: back among the tiles, still managing, on the profile in use.
        ok("Robert")
        assertEquals(listOf("Robert", "Kids"), service.profiles.map { it.name })
        compose.onNodeWithText("Deleted Sam.").assertIsDisplayed()
        // Back from an editor returns to the tile that opened it.
        right("Kids"); ok("Name"); back("Kids")
        // Back from Manage is "Who's watching?".
        driver.press(KEYCODE_BACK); driver.settle(600)
        compose.onNodeWithText("Who's watching?").assertIsDisplayed()
        assertEquals("Kids", driver.focused())
    }

    @Test fun renamingKeepsFocusOnTheEditedProfile() {
        val service = signedIn("Robert", "Sam", "Kids")
        driver.start(core, initialFocus = "Robert")
        down("Manage profiles"); ok("Done"); up("Robert"); right("Sam"); right("Kids")
        ok("Name"); down("Coral"); right("Amber"); down("Save")
        ok("Kids")
        assertEquals(3, service.profiles.first { it.name == "Kids" }.color)
        compose.onNodeWithText("Manage profiles").assertIsDisplayed()
    }

    @Test fun sixProfilesFitOneRow() {
        signedIn("Robert", "Sam", "Kids", "Ana", "Bo", "Christopher Robin")
        driver.start(core, initialFocus = "Robert")
        // Six is the most there can be, so there is no Add tile; all six and the button are on screen at once.
        assertWhollyOnScreen("Robert", "Sam", "Kids", "Ana", "Bo", "Christopher Robin", "Manage profiles")
        assertTrue(compose.onAllNodesWithTag("profile-add").fetchSemanticsNodes().isEmpty())
        val tops = listOf("Robert", "Christopher Robin").map { compose.onNodeWithTag("profile-$it").fetchSemanticsNode().boundsInRoot.top }
        assertEquals(tops[0], tops[1], 0.5f)
        shot("tv-six-profiles")
        right("Sam"); right("Kids"); right("Ana"); right("Bo"); right("Christopher Robin")
        down("Manage profiles"); up("Christopher Robin")
    }

    @Test fun fiveProfilesAndAddFitOneRow() {
        signedIn("Robert", "Sam", "Kids", "Ana", "Bo")
        driver.start(core, initialFocus = "Robert")
        assertWhollyOnScreen("Robert", "Bo", "Add profile", "Manage profiles")
        driver.burst(KEYCODE_DPAD_RIGHT, 8)
        assertEquals("Add profile", driver.focused())
    }

    @Test fun theSettingsRowOpensWhoIsWatchingAndGetsFocusBack() {
        signedIn("Robert", "Sam")
        driver.start(core, initialFocus = "Robert")
        ok("More info about Film 1")
        left("Home"); down("Search"); down("Library"); down("Addons"); down("Settings")
        driver.press(KEYCODE_DPAD_CENTER); driver.settle(800)
        driver.press(KEYCODE_DPAD_RIGHT); driver.settle(400)
        repeat(6) { if (!driver.focused().startsWith("Watching as Robert")) driver.press(KEYCODE_DPAD_DOWN) }
        val row = driver.focused()
        assertTrue(row, row.startsWith("Watching as Robert"))
        shot("tv-settings-row")
        // The row opens "Who's watching?" itself, so one Back returns to it.
        ok("Robert")
        compose.onNodeWithText("Who's watching?").assertIsDisplayed()
        back(row)
        // Picking the profile in use returns to the row as well, not to Home.
        ok("Robert"); ok(row)
        // And on the next visit to Settings from the rail, OK enters the page where the remote left it.
        left("Settings"); up("Addons"); down("Settings")
        driver.press(KEYCODE_DPAD_CENTER); driver.settle(1_200)
        assertTrue("still on the rail: ${driver.focused()}", driver.focused() !in setOf("Home", "Search", "Library", "Addons", "Settings"))
    }

    @Test fun aProfileDeletedElsewhereMustChooseAndBackLeavesTheApp() {
        signedIn("Robert", "Sam", "Kids", current = "gone")
        driver.start(core, initialFocus = "Robert")
        compose.onNodeWithText("The profile this device was using was deleted. Choose who's watching.").assertIsDisplayed()
        shot("tv-must-choose")
        driver.press(KEYCODE_BACK)
        assertTrue(compose.activity.isFinishing)
    }

    @Test fun noListAndNoServiceOffersToTryAgain() {
        val service = signedIn("Robert", "Sam", fetched = false)
        service.failing += "profiles/list"
        driver.start(core)
        left("Home"); down("Search"); down("Library"); down("Addons"); down("Settings")
        driver.press(KEYCODE_DPAD_CENTER); driver.settle(800)
        driver.press(KEYCODE_DPAD_RIGHT); driver.settle(400)
        repeat(6) { if (!driver.focused().startsWith("Profiles")) driver.press(KEYCODE_DPAD_DOWN) }
        val row = driver.focused()
        assertTrue(row, row.startsWith("Profiles"))
        // No list on the device and none to be had: the reason, and a focused way to try again.
        ok("Try again", 1_000)
        compose.onNodeWithText(NO_ANSWER).assertIsDisplayed()
        assertFalse(showing("Loading profiles…"))
        shot("tv-load-failed")
        service.failing.clear()
        ok("Robert")
        // One Back returns to the Settings row, which now says who is watching.
        driver.press(KEYCODE_BACK)
        driver.awaitFocusWhere { it.startsWith("Watching as Robert") }
    }

    @Test fun oneProfileGoesStraightHome() {
        signedIn("Robert")
        driver.start(core)
        assertTrue(compose.onAllNodesWithText("Who's watching?").fetchSemanticsNodes().isEmpty())
        // The rail entry is the way to add someone.
        left("Home"); up("Profile: Robert. Add a profile")
        ok("Robert"); right("Add profile")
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
