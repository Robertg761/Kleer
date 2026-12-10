package app.kleer.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import app.kleer.features.FeatureRegistry
import app.kleer.features.FeatureStarter
import app.kleer.features.HomeFeatures
import app.kleer.settings.AppSettings
import app.kleer.settings.AppSettingsRuntime
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File

/** "Home rows" by touch: tap a row to hide it, the arrows to move one, Back, and Home shows them as chosen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneHomeRowsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var core: app.kleer.core.CoreFacade? = null

    @Before fun install() {
        FeatureRegistry.installForTests(listOf(HomeFeatures)); FeatureStarter.resetForTests()
        AppSettingsRuntime.install(AppSettings.inMemory())
    }
    @After fun tearDown() {
        core?.close(); FeatureRegistry.installForTests(null); FeatureStarter.resetForTests(); AppSettingsRuntime.install(null)
        TvShellDriver.forgetSharedPlayer()
    }

    private fun settle(ms: Long) {
        var left = ms
        // The looper's clock moves with Compose's: the browse model waits a short merge window on it before Home follows a change.
        while (left > 0) { compose.mainClock.advanceTimeBy(minOf(50, left)); left -= 50; Thread.sleep(5); ShadowLooper.idleMainLooper(50, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }
    private fun tap(text: String) {
        compose.onAllNodes(hasText(text) or hasContentDescription(text)).onFirst().performSemanticsAction(SemanticsActions.OnClick); settle(1_500)
    }
    private fun showing(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun top(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().first().boundsInRoot.top

    @Test fun tapToHideArrowsToMoveAndHomeFollows() {
        val standIn = TvShellDriver.standInCore().also { core = it }
        compose.mainClock.autoAdvance = false
        compose.setContent { KleerTheme(false) { PhoneShell(standIn, null, {}) } }
        settle(2_000)
        tap("Settings")
        compose.onNode(hasScrollToKeyAction()).performScrollToKey("feature:home")
        settle(500)
        tap("Home rows")
        assertTrue(showing("Tap a row to show or hide it. The arrows move it up or down."))
        tap("Popular Movies")
        assertTrue(showing("Provider · Hidden"))
        tap("Move New Movies up")
        tap("Move New Movies up")
        assertTrue(top("New Movies") < top("Popular Movies"))
        shot("12-home-rows-phone-page")
        tap("Back")
        assertTrue(showing("Home rows"))
        tap("Home")
        settle(1_500)
        assertFalse(showing("Popular Movies"))
        assertTrue(showing("New Movies"))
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
