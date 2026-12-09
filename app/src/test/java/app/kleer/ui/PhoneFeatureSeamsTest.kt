package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.performSemanticsAction
import app.kleer.features.FeatureRegistry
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
import org.robolectric.shadows.ShadowLooper

/** The feature seams on a phone: a module's Settings row opens its page, and Back (the button or the system's) closes it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneFeatureSeamsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var core: app.kleer.core.CoreFacade? = null
    private val module = SeamTestModule()

    @Before fun install() = FeatureRegistry.installForTests(listOf(module))
    @After fun tearDown() { core?.close(); FeatureRegistry.installForTests(null); TvShellDriver.forgetSharedPlayer() }

    private fun settle(ms: Long) {
        var left = ms
        while (left > 0) { compose.mainClock.advanceTimeBy(minOf(50, left)); left -= 50; Thread.sleep(5); ShadowLooper.idleMainLooper() }
    }
    private fun tap(text: String) {
        compose.onAllNodes(hasText(text) or hasContentDescription(text)).onFirst().performSemanticsAction(SemanticsActions.OnClick); settle(1_500)
    }
    private fun showing(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun start() {
        val standIn = TvShellDriver.standInCore().also { core = it }
        compose.mainClock.autoAdvance = false
        compose.setContent { KleerTheme(false) { PhoneShell(standIn, null, {}) } }
        settle(2_000)
        tap("Settings")
        compose.onNode(hasScrollToKeyAction()).performScrollToKey("feature:seam-test")
        settle(500)
    }

    @Test fun theRowOpensThePageAndItsBackButtonReturnsToSettings() {
        start()
        tap(SeamTestModule.PAGE_ROW)
        assertTrue(showing("A page from a test module"))
        assertEquals(false, module.paneSawTelevision)
        // A full-screen page: no tab bar under it.
        assertFalse(compose.onAllNodes(hasText("Library")).fetchSemanticsNodes().isNotEmpty())
        tap("Back")
        assertFalse(showing("A page from a test module"))
        assertTrue(showing(SeamTestModule.PAGE_ROW))
    }

    @Test fun theSystemBackClosesThePageAndATitleItOpenedReturnsToIt() {
        start()
        tap(SeamTestModule.PAGE_ROW)
        tap(SeamTestModule.OPEN_TITLE)
        assertTrue(showing("The title's page"))
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        settle(1_500)
        assertTrue(showing("A page from a test module"))
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        settle(1_500)
        assertFalse(showing("A page from a test module"))
        assertTrue(showing(SeamTestModule.PAGE_ROW))
    }
}
