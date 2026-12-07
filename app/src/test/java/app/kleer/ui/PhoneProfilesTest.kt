package app.kleer.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import app.kleer.account.AccountRuntime
import app.kleer.account.StandInAccountService
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/** Profiles on a phone: "Who's watching?" at start, then the avatar in the top bar opens it again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneProfilesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var core: app.kleer.core.CoreFacade? = null

    @After fun tearDown() { core?.close(); AccountRuntime.install(null) }

    @Test fun whoIsWatchingAtStartAndFromTheTopBar() {
        val standIn = TvShellDriver.standInCore(signedInAs = "robert@example.com").also { core = it }
        runBlocking { StandInAccountService(listOf("Robert", "Sam", "Kids")).install(standIn).refreshProfiles() }
        compose.mainClock.autoAdvance = false
        compose.setContent { KleerTheme(false) { PhoneShell(standIn, null, {}) } }
        settle(2_000)
        compose.onNodeWithText("Who's watching?").assertIsDisplayed()
        shot("phone-whos-watching")
        compose.onNodeWithTag("profile-Robert").performSemanticsAction(SemanticsActions.OnClick)
        settle(2_000)
        assertTrue(compose.onAllNodesWithText("Who's watching?").fetchSemanticsNodes().isEmpty())
        shot("phone-home-avatar")
        compose.onAllNodes(hasContentDescription("Profile: Robert")).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        settle(1_500)
        compose.onNodeWithText("Who's watching?").assertIsDisplayed()
        compose.onNodeWithText("Manage profiles").performSemanticsAction(SemanticsActions.OnClick)
        settle(800)
        compose.onNodeWithTag("profile-Kids").performSemanticsAction(SemanticsActions.OnClick)
        settle(800)
        compose.onNodeWithText("Edit profile").assertIsDisplayed()
        shot("phone-edit-profile")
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
