package app.kleer.ui

import android.graphics.Bitmap
import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.semantics.SemanticsActions
import app.kleer.account.AccountRuntime
import app.kleer.account.StandInAccountService
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Profiles on the television: "Who's watching?" at start, the rail's profile entry, and adding a profile. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvProfilesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val driver = TvShellDriver(compose)

    @After fun tearDown() { driver.close(); AccountRuntime.install(null) }

    private fun signedIn(vararg names: String): StandInAccountService {
        val core = TvShellDriver.standInCore(signedInAs = "robert@example.com")
        val service = StandInAccountService(names.toList())
        runBlocking { service.install(core).refreshProfiles() }
        coreUnderTest = core
        return service
    }
    private lateinit var coreUnderTest: app.kleer.core.CoreFacade

    @Test fun severalProfilesAskWhoIsWatchingAtStartAndTheRailOpensItAgain() {
        signedIn("Robert", "Sam", "Kids")
        driver.start(coreUnderTest, initialFocus = "Robert")
        compose.onNodeWithText("Who's watching?").assertIsDisplayed()
        shot("tv-whos-watching")
        driver.press(KEYCODE_DPAD_RIGHT); driver.awaitFocus("Sam", 300)
        driver.press(KEYCODE_DPAD_RIGHT); driver.awaitFocus("Kids", 300)
        driver.press(KEYCODE_DPAD_RIGHT); driver.awaitFocus("Add profile", 300)
        driver.press(KEYCODE_DPAD_DOWN); driver.awaitFocus("Manage profiles", 300)
        driver.press(KEYCODE_DPAD_UP)
        driver.awaitFocusWhere { it in setOf("Robert", "Sam", "Kids", "Add profile") }
        driver.press(KEYCODE_DPAD_LEFT); driver.press(KEYCODE_DPAD_LEFT); driver.press(KEYCODE_DPAD_LEFT)
        driver.awaitFocus("Robert", 300)
        // The profile already in use goes straight to Home.
        driver.press(KEYCODE_DPAD_CENTER)
        driver.awaitFocus("More info about Film 1")
        assertTrue(compose.onAllNodesWithText("Who's watching?").fetchSemanticsNodes().isEmpty())
        // Left to the rail, Up to the profile at its top, OK: "Who's watching?" again.
        driver.press(KEYCODE_DPAD_LEFT)
        driver.awaitFocus("Home", 300)
        driver.press(KEYCODE_DPAD_UP)
        driver.awaitFocus("Profile: Robert. Switch profile", 300)
        shot("tv-rail-profile")
        driver.press(KEYCODE_DPAD_CENTER)
        driver.awaitFocus("Robert")
        // Back leaves it without switching.
        driver.press(KEYCODE_BACK)
        driver.awaitFocusWhere { it != "(nothing)" && it != "Robert" }
        assertTrue(compose.onAllNodesWithText("Who's watching?").fetchSemanticsNodes().isEmpty())
    }

    @Test fun oneProfileGoesStraightHome() {
        signedIn("Robert")
        driver.start(coreUnderTest)
        assertTrue(compose.onAllNodesWithText("Who's watching?").fetchSemanticsNodes().isEmpty())
    }

    @Test fun addingAProfileFromWhoIsWatching() {
        val service = signedIn("Robert", "Sam")
        driver.start(coreUnderTest, initialFocus = "Robert")
        driver.press(KEYCODE_DPAD_RIGHT); driver.press(KEYCODE_DPAD_RIGHT)
        driver.awaitFocus("Add profile", 300)
        driver.press(KEYCODE_DPAD_CENTER)
        driver.settle(800)
        compose.onNodeWithText("Add profile").assertIsDisplayed()
        // The name field has focus; OK opens it for typing, as on the TV.
        driver.press(KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("profile-name").performTextInput("Ana")
        driver.settle(300)
        shot("tv-add-profile")
        compose.onNodeWithTag("profile-save").performSemanticsAction(SemanticsActions.OnClick)
        driver.settle(1_000)
        assertEquals(listOf("Robert", "Sam", "Ana"), service.profiles.map { it.name })
        compose.onNodeWithText("Who's watching?").assertIsDisplayed()
        driver.awaitFocusWhere { it == "Robert" }
        // Manage: each tile opens its editor; the main profile can't be deleted.
        driver.press(KEYCODE_DPAD_DOWN); driver.awaitFocus("Manage profiles", 300)
        driver.press(KEYCODE_DPAD_CENTER)
        driver.awaitFocus("Robert")
        compose.onNodeWithText("Manage profiles").assertIsDisplayed()
        shot("tv-manage-profiles")
        driver.press(KEYCODE_DPAD_RIGHT); driver.awaitFocus("Sam", 300)
        driver.press(KEYCODE_DPAD_CENTER)
        driver.settle(800)
        compose.onNodeWithText("Edit profile").assertIsDisplayed()
        compose.onNodeWithText("Delete profile").assertIsDisplayed()
        shot("tv-edit-profile")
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
