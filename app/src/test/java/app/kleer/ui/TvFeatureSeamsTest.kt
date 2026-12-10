package app.kleer.ui

import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import app.kleer.features.FeatureRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlinx.coroutines.launch
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The feature seams (app.kleer.features) with a remote, through a test-only module: its Settings card, its page and
 * its title page button, and where Back and focus go from each.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvFeatureSeamsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val tv = TvShellDriver(compose)
    private val module = SeamTestModule()

    @Before fun install() { FeatureRegistry.installForTests(listOf(module)); app.kleer.features.FeatureStarter.resetForTests() }
    @After fun tearDown() { tv.close(); FeatureRegistry.installForTests(null); app.kleer.features.FeatureStarter.resetForTests() }

    private fun press(key: Int, expected: String, wait: Long = 800) {
        tv.press(key, wait)
        tv.awaitFocus(expected, 200)
    }
    private fun showing(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun openSettings(core: app.kleer.core.CoreFacade = TvShellDriver.standInCore()) {
        tv.start(core)
        press(KEYCODE_DPAD_LEFT, "Home")
        repeat(4) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        assertEquals("Settings", tv.focused())
        press(KEYCODE_DPAD_CENTER, SIGN_IN, 2_000)
    }

    /** Down through Settings until the test module's row (after Playback's). */
    private fun downToTheRow() {
        var presses = 0
        while (tv.focused() != SeamTestModule.ROW_FOCUS && presses++ < 30) tv.press(KEYCODE_DPAD_DOWN, 400)
        assertEquals(SeamTestModule.ROW_FOCUS, tv.focused())
    }

    @Test fun aSettingsCardOpensItsPageAndBackReturnsToItsRow() {
        openSettings()
        downToTheRow()
        assertTrue(showing("TEST FEATURE"))
        // Down from the card goes on to Addons, which comes after it.
        press(KEYCODE_DPAD_DOWN, "Manage addons, Catalogs and sources, their order and setup")
        press(KEYCODE_DPAD_UP, SeamTestModule.ROW_FOCUS)
        press(KEYCODE_DPAD_CENTER, SeamTestModule.OPEN_TITLE, 2_000)
        assertTrue(showing("Test page"))
        assertEquals(true, module.paneSawTelevision)
        // An unknown page does nothing.
        press(KEYCODE_DPAD_DOWN, SeamTestModule.OPEN_MISSING)
        press(KEYCODE_DPAD_CENTER, SeamTestModule.OPEN_MISSING, 1_500)
        press(KEYCODE_BACK, SeamTestModule.ROW_FOCUS, 2_500)
        assertFalse(showing("A page from a test module"))
        press(KEYCODE_BACK, "Settings", 1_500)
    }

    @Test fun aCardWithNothingToShowIsNotThere() {
        module.cardShown = false
        openSettings()
        // Down from the last Playback row (Clearer voices) goes straight to Addons, as without the module.
        var presses = 0
        var last = ""
        while (!tv.focused().startsWith("Manage addons") && presses++ < 30) { last = tv.focused(); tv.press(KEYCODE_DPAD_DOWN, 400) }
        assertTrue(tv.focused().startsWith("Manage addons"))
        assertTrue(last, last.startsWith(CLEARER_VOICES))
        assertFalse(showing("TEST FEATURE"))
        assertFalse(showing(SeamTestModule.PAGE_ROW))
        compose.runOnUiThread { module.cardShown = true }
        tv.settle(1_000)
        assertTrue(showing("TEST FEATURE"))
        press(KEYCODE_DPAD_UP, SeamTestModule.ROW_FOCUS)
    }

    @Test fun aTitleOpenedFromThePageReturnsToThePageOnItsButton() {
        openSettings()
        downToTheRow()
        press(KEYCODE_DPAD_CENTER, SeamTestModule.OPEN_TITLE, 2_000)
        press(KEYCODE_DPAD_DOWN, SeamTestModule.OPEN_MISSING)
        press(KEYCODE_DPAD_UP, SeamTestModule.OPEN_TITLE)
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        tv.awaitFocus("Play The title's page")
        press(KEYCODE_BACK, SeamTestModule.OPEN_TITLE, 2_500)
        assertTrue(showing("Test page"))
        press(KEYCODE_BACK, SeamTestModule.ROW_FOCUS, 2_500)
    }

    @Test fun aPageOpenedFromATitleButtonReturnsToTheTitleOnThatButton() {
        tv.start()
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        tv.awaitFocus("Play The title's page")
        var presses = 0
        while (tv.focused() != ACTION && presses++ < 8) tv.press(KEYCODE_DPAD_RIGHT, 400)
        assertEquals(ACTION, tv.focused())
        press(KEYCODE_DPAD_LEFT, "Mark The title's page watched")
        press(KEYCODE_DPAD_RIGHT, ACTION)
        press(KEYCODE_DPAD_CENTER, SeamTestModule.OPEN_TITLE, 2_000)
        press(KEYCODE_BACK, ACTION, 2_500)
        press(KEYCODE_BACK, "More info about Film 1", 2_500)
    }

    @Test fun aPageWhoseModuleIsGoneFallsBackToTheRoot() {
        openSettings()
        downToTheRow()
        press(KEYCODE_DPAD_CENTER, SeamTestModule.OPEN_TITLE, 2_000)
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        tv.awaitFocus("Play The title's page")
        // The module goes away (a newer build without it); Back from the title would return to its page.
        FeatureRegistry.installForTests(emptyList())
        tv.press(KEYCODE_BACK, 3_000)
        assertFalse(showing("A page from a test module"))
        assertTrue(showing("Settings"))
        tv.awaitFocusWhere { it != "(nothing)" }
    }

    /**
     * Two module buttons on a TV title not being resumed: the row has room for one more pill only, so both go under
     * More (offered though nothing resumes), the row's last stop. Right stays there, Down leaves the row.
     */
    @Test fun twoTitleButtonsGoUnderMore() {
        module.moreActions = listOf("Download")
        tv.start()
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        tv.awaitFocus("Play The title's page")
        assertFalse(showing("Download"))
        var presses = 0
        while (tv.focused() != MORE && presses++ < 8) tv.press(KEYCODE_DPAD_RIGHT, 400)
        assertEquals(MORE, tv.focused())
        press(KEYCODE_DPAD_RIGHT, MORE)
        press(KEYCODE_DPAD_LEFT, "Mark The title's page watched")
        press(KEYCODE_DPAD_RIGHT, MORE)
        tv.press(KEYCODE_DPAD_CENTER, 1_500)
        assertTrue(showing("Download"))
        assertTrue(showing("Test action"))
    }

    @Test fun downFromMoreLeavesTheRow() {
        module.moreActions = listOf("Download")
        tv.start()
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        tv.awaitFocus("Play The title's page")
        var presses = 0
        while (tv.focused() != MORE && presses++ < 8) tv.press(KEYCODE_DPAD_RIGHT, 400)
        tv.press(KEYCODE_DPAD_DOWN, 800)
        assertTrue(tv.focused(), tv.focused() != MORE && !tv.focused().startsWith("Download") && tv.focused() != "(nothing)")
    }

    /** A cast name on a title a feature page opened: Back to the title, then to the page, then to Settings. */
    @Test fun aCastSearchFromATitleThePageOpenedComesBackThroughIt() {
        openSettings(TvShellDriver.standInCore(cast = listOf("Ada Lovelace")))
        downToTheRow()
        press(KEYCODE_DPAD_CENTER, SeamTestModule.OPEN_TITLE, 2_000)
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        tv.awaitFocus("Play The title's page")
        var tries = 0
        while (!tv.focused().contains("Ada Lovelace") && tries++ < 12) tv.press(KEYCODE_DPAD_DOWN, 500)
        tv.press(KEYCODE_DPAD_CENTER, 2_500)
        assertTrue(tv.focused(), tv.focused().startsWith("Ada Lovelace"))
        tv.press(KEYCODE_BACK, 3_000)
        assertTrue(tv.focused(), tv.focused().contains("Ada Lovelace"))
        press(KEYCODE_BACK, SeamTestModule.OPEN_TITLE, 2_500)
        assertTrue(showing("A page from a test module"))
        press(KEYCODE_BACK, SeamTestModule.ROW_FOCUS, 2_500)
    }

    /** The page already showing opens nothing again; another argument is its own visit, and Back returns to the first. */
    @Test fun aPageTakesAnArgumentAndIsNotStackedOnItself() {
        openSettings()
        downToTheRow()
        press(KEYCODE_DPAD_CENTER, SeamTestModule.OPEN_TITLE, 2_000)
        assertEquals(null, module.paneArgument)
        var presses = 0
        while (tv.focused() != SeamTestModule.OPEN_SELF && presses++ < 6) tv.press(KEYCODE_DPAD_DOWN, 400)
        press(KEYCODE_DPAD_CENTER, SeamTestModule.OPEN_SELF, 1_500)
        press(KEYCODE_DPAD_DOWN, SeamTestModule.OPEN_ARGUMENT)
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        assertEquals("b?#&", module.paneArgument)
        // Back to the first visit, on the button that opened the second; then Settings (the self-open stacked nothing).
        press(KEYCODE_BACK, SeamTestModule.OPEN_ARGUMENT, 2_500)
        assertEquals(null, module.paneArgument)
        press(KEYCODE_BACK, SeamTestModule.ROW_FOCUS, 2_500)
    }

    /** onStart runs once when the shell first shows; a request from outside the shell opens the page. */
    @Test fun modulesStartOnceAndTheInboxOpensAPage() {
        tv.start()
        assertEquals(1, module.starts)
        assertEquals(true, module.startEnv?.television)
        compose.runOnUiThread { app.kleer.features.FeatureInbox.open(SeamTestModule.PAGE, "from outside") }
        tv.settle(1_500)
        assertTrue(showing("A page from a test module"))
        assertEquals("from outside", module.paneArgument)
        assertEquals(null, app.kleer.features.FeatureInbox.pending.value)
        tv.press(KEYCODE_BACK, 2_500)
        assertFalse(showing("A page from a test module"))
        assertEquals(1, module.starts)
    }

    /** Page, a title from it, the same page from the title's button: each visit keeps its own place on Back, Back. */
    @Test fun theSamePageOpenedAgainThroughATitleIsItsOwnVisit() {
        openSettings()
        downToTheRow()
        press(KEYCODE_DPAD_CENTER, SeamTestModule.OPEN_TITLE, 2_000)
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        tv.awaitFocus("Play The title's page")
        var presses = 0
        while (tv.focused() != ACTION && presses++ < 8) tv.press(KEYCODE_DPAD_RIGHT, 400)
        press(KEYCODE_DPAD_CENTER, SeamTestModule.OPEN_TITLE, 2_000)
        assertEquals(1, module.paneVisit)
        // The second visit moves on; the first must not take this place.
        press(KEYCODE_DPAD_DOWN, SeamTestModule.OPEN_MISSING)
        press(KEYCODE_BACK, ACTION, 2_500)
        press(KEYCODE_BACK, SeamTestModule.OPEN_TITLE, 2_500)
        // The first visit, with its own saved state (not the second's, and not made afresh).
        assertEquals(0, module.paneVisit)
        press(KEYCODE_BACK, SeamTestModule.ROW_FOCUS, 2_500)
    }

    /** A module whose onStart throws, and one whose start work throws later, stop neither the app nor the others. */
    @Test fun aModuleThatFailsAtStartStopsNothing() {
        val throwsAtOnce = object : app.kleer.features.FeatureModule {
            override fun onStart(env: app.kleer.features.FeatureStartEnv) { throw IllegalStateException("broken") }
        }
        val throwsLater = object : app.kleer.features.FeatureModule {
            override fun onStart(env: app.kleer.features.FeatureStartEnv) {
                env.scope.launch { kotlinx.coroutines.yield(); throw IllegalStateException("keystore") }
            }
        }
        FeatureRegistry.installForTests(listOf(throwsAtOnce, throwsLater, module))
        tv.start()
        assertEquals(1, module.starts)
        compose.runOnUiThread { app.kleer.features.FeatureInbox.open(SeamTestModule.PAGE, "after a failure") }
        tv.settle(1_500)
        assertTrue(showing("A page from a test module"))
    }

    private companion object {
        const val MORE = "More actions for The title's page"
        const val SIGN_IN = "Sign in to sync, Keep your place, Library and addons the same on your TV and phone"
        const val ACTION = "Test action for The title's page"
    }
}
