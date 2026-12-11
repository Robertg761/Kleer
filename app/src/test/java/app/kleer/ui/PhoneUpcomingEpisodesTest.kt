package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/** The "New episodes" row and the Upcoming page on a phone, by touch. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneUpcomingEpisodesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var core: app.kleer.core.CoreFacade? = null

    @Before fun install() = UpcomingFixtures.install()
    @After fun tearDown() { core?.close(); UpcomingFixtures.remove(); TvShellDriver.forgetSharedPlayer() }

    private fun settle(ms: Long) {
        var left = ms
        // The looper's clock moves with Compose's: the browse model waits a short merge window on it before it shows new rows.
        while (left > 0) { compose.mainClock.advanceTimeBy(minOf(50, left)); left -= 50; Thread.sleep(5); ShadowLooper.idleMainLooper(50, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }
    private fun showing(text: String) = compose.onAllNodesWithText(text, substring = true, ignoreCase = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @Test fun theRowShowsAndSeeAllOpensTheCalendarWhereATapOpensTheSeries() {
        val standIn = TvShellDriver.standInCore().also { core = it }
        compose.mainClock.autoAdvance = false
        compose.setContent { KleerTheme(false) { PhoneShell(standIn, null, {}) } }
        settle(3_000)
        var tries = 0
        while (!showing("New episodes") && tries++ < 5) {
            compose.onAllNodes(hasScrollToKeyAction()).fetchSemanticsNodes().firstOrNull() ?: break
            compose.onAllNodes(hasScrollToKeyAction())[0].performScrollToIndex(tries); settle(500)
        }
        assertTrue(showing("New episodes"))
        assertTrue(showing("New S2 E5"))
        shot("14-upcoming-phone-home")
        // The phone's See all is the row heading's action.
        val seeAll = compose.onAllNodesWithContentDescription("New episodes", substring = true).fetchSemanticsNodes()
        val heading = if (seeAll.isNotEmpty()) compose.onAllNodesWithContentDescription("New episodes", substring = true)[0]
            else compose.onAllNodesWithText("New episodes", substring = true)[0]
        heading.performClick(); settle(1_500)
        assertTrue(showing("Upcoming episodes"))
        assertTrue(showing("S5 E1 · Missing"))
        shot("14-upcoming-phone-calendar")
        compose.onAllNodesWithText("S5 E1 · Missing", substring = true)[0].performClick(); settle(1_500)
        assertTrue(showing("The title's page"))
    }

    private fun shot(name: String) {
        val dir = System.getProperty("kleer.shots") ?: return
        settle(300)
        val window = compose.activity.window
        val bitmap = android.graphics.Bitmap.createBitmap(window.decorView.width, window.decorView.height, android.graphics.Bitmap.Config.ARGB_8888)
        var result = -1
        compose.runOnUiThread { android.view.PixelCopy.request(window, bitmap, { result = it }, android.os.Handler(android.os.Looper.getMainLooper())) }
        val deadline = System.currentTimeMillis() + 5_000
        while (result == -1 && System.currentTimeMillis() < deadline) settle(50)
        java.io.File(dir).mkdirs()
        java.io.File(dir, "$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }
}
