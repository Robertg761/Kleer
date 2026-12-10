package app.kleer.ui

import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import app.kleer.features.FeatureInbox
import app.kleer.features.PublicLists
import app.kleer.features.publicListsKey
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

/** Feature 16 on the TV, by remote: a saved list is a Home row from memory, its page lists it, OK removes it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvPublicListsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val tv = TvShellDriver(compose)
    private val setup = PublicListsTestSetup()

    @Before fun install() = setup.install()
    @After fun tearDown() { tv.close(); setup.tearDown() }

    private fun showing(text: String) = compose.onAllNodesWithText(text, substring = true, ignoreCase = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @Test fun theListIsARowAndItsPageRemovesItWithOk() {
        setup.setTmdbKey()
        val core = TvShellDriver.standInCore()
        setup.withOscars(core)
        tv.start(core)
        tv.settle(1_500)
        val path = mutableListOf<String>()
        while (!tv.focused().contains("Everything Everywhere") && path.size < 6) { tv.press(KEYCODE_DPAD_DOWN, 700); path += tv.focused() }
        assertTrue(path.toString(), tv.focused().contains("Everything Everywhere"))
        assertTrue(showing("Oscar winners"))
        RatingsTestSetup.shot(compose, "16-lists-tv-home", tv::settle)
        // See all opens the page; the phone hand-off is offered for a link.
        compose.runOnUiThread { FeatureInbox.open("public-lists") }
        tv.settle(1_500)
        assertTrue(showing("Lists on Home"))
        assertTrue(showing("TMDB · 3 titles"))
        assertTrue(showing("Send from phone"))
        assertFalse("A key is set", showing("TMDB lists need your TMDB key"))
        RatingsTestSetup.shot(compose, "16-lists-tv-page", tv::settle)
        val walk = mutableListOf<String>()
        while (!tv.focused().contains("Oscar winners") && walk.size < 8) { tv.press(KEYCODE_DPAD_DOWN, 500); walk += tv.focused() }
        assertTrue(walk.toString(), tv.focused().contains("Oscar winners"))
        tv.press(KEYCODE_DPAD_CENTER, 1_000)
        assertFalse(showing("TMDB · 3 titles"))
        assertTrue(showing("Removed “Oscar winners” from Home"))
        assertEquals(emptyList<Any>(), PublicLists.decodeSaved(setup.settings.get(publicListsKey(app.kleer.settings.currentProfileId(core)))))
        tv.press(KEYCODE_BACK, 1_500)
        // The row's heading is gone (the toast, which names the list, may still show).
        assertTrue(compose.onAllNodesWithText("Oscar winners", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }

    @Test fun withoutATmdbKeyTheListStaysOffHomeAndThePageSaysWhy() {
        val core = TvShellDriver.standInCore()
        setup.withOscars(core)
        tv.start(core)
        tv.settle(2_000)
        assertFalse(showing("Oscar winners"))
        compose.runOnUiThread { FeatureInbox.open("public-lists") }
        tv.settle(1_500)
        assertTrue(showing("Hidden from Home until a TMDB key is added"))
        assertTrue(showing("TMDB lists need your TMDB key"))
        RatingsTestSetup.shot(compose, "16-lists-tv-needs-key", tv::settle)
    }
}
