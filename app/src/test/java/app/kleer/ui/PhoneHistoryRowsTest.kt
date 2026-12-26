package app.kleer.ui

import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performScrollToIndex
import org.robolectric.shadows.ShadowLooper
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import app.kleer.features.FeatureModule
import app.kleer.features.FeatureRegistry
import app.kleer.features.FeatureStarter
import app.kleer.features.HistoryCache
import app.kleer.features.HistoryPicks
import app.kleer.features.HistoryRow
import app.kleer.features.HistoryRowsStore
import app.kleer.features.HistoryRowsTransform
import app.kleer.features.HomeRowsArrangement
import app.kleer.features.HomeRowsTransform
import app.kleer.settings.AppSettings
import app.kleer.settings.AppSettingsRuntime
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.flowOf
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

/** A history row on a phone's Home, from the cache, below the first row. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneHistoryRowsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var core: app.kleer.core.CoreFacade? = null

    @Before fun install() = HistoryRowsFixtures.install()
    @After fun tearDown() { core?.close(); HistoryRowsFixtures.remove(); TvShellDriver.forgetSharedPlayer() }

    private fun settle(ms: Long) {
        var left = ms
        // The looper's clock moves with Compose's: the browse model waits a short merge window on it before it shows new rows.
        while (left > 0) { compose.mainClock.advanceTimeBy(minOf(50, left)); left -= 50; Thread.sleep(5); ShadowLooper.idleMainLooper(50, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }
    private fun showing(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    @Test fun theHistoryRowShowsOnHome() {
        val standIn = TvShellDriver.standInCore().also { core = it }
        compose.mainClock.autoAdvance = false
        compose.setContent { KleerTheme(false) { PhoneShell(standIn, null, {}) } }
        settle(3_000)
        var tries = 0
        while (!showing("Because you watched Dune") && tries++ < 5) {
            compose.onAllNodes(hasScrollToKeyAction()).fetchSemanticsNodes().firstOrNull() ?: break
            compose.onAllNodes(hasScrollToKeyAction())[0].performScrollToIndex(tries); settle(500)
        }
        assertTrue(showing("Because you watched Dune"))
        compose.onNodeWithContentDescription("Pick 1").assertIsDisplayed()
    }
}
