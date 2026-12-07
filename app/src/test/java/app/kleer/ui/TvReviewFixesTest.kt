package app.kleer.ui

import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Faults the app-wide review of 2026-12-07 found on the television's browsing screens, each driven with the remote
 * the way the review reproduced it. Every case here failed (or crashed) before its fix.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvReviewFixesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val tv = TvShellDriver(compose)
    @After fun closeCore() = tv.close()

    private fun press(key: Int, expected: String, wait: Long = 800) {
        tv.press(key, wait)
        assertEquals(expected, tv.focused())
    }

    /** The focused card left the tree with its page and the content area still named it as the way in: a crash. */
    @Test fun seeAllAtTheEndOfAShelfOpensItsCatalog() {
        tv.start()
        tv.press(KEYCODE_DPAD_DOWN); tv.press(KEYCODE_DPAD_DOWN)
        assertEquals("Film 1", tv.focused())
        repeat(20) { tv.press(KEYCODE_DPAD_RIGHT, 120) }
        tv.settle(600)
        assertTrue("on ${tv.focused()}", tv.focused().startsWith("Explore "))
        tv.press(KEYCODE_DPAD_CENTER, 3_000)
        assertNotEquals("(nothing)", tv.focused())
        compose.onNodeWithTextOrNull("Popular Movies")
    }

    @Test fun removingTheFocusedTitleFromTheLibraryKeepsTheRemoteWorking() {
        tv.start()
        press(KEYCODE_DPAD_LEFT, "Home")
        repeat(2) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        press(KEYCODE_DPAD_CENTER, "Library", 2_000)
        press(KEYCODE_DPAD_RIGHT, "All")
        press(KEYCODE_DPAD_DOWN, "Resume War")
        press(KEYCODE_DPAD_DOWN, "War")
        tv.hold(KEYCODE_DPAD_CENTER)
        tv.click("Remove War from library", 2_500)
        // Focus is on something in the page, and the D-pad still moves it.
        val after = tv.focused()
        assertNotEquals("(nothing)", after)
        tv.press(KEYCODE_DPAD_RIGHT, 600)
        assertNotEquals("(nothing)", tv.focused())
    }

    private fun androidx.compose.ui.test.junit4.ComposeTestRule.onNodeWithTextOrNull(text: String) =
        assertTrue("no '$text' on screen", onAllNodes(androidx.compose.ui.test.hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty())

    private fun rail(name: String) {
        tv.press(KEYCODE_DPAD_LEFT, 500)
        var tries = 0
        while (tv.focused() != name && tries++ < 7) tv.press(KEYCODE_DPAD_DOWN, 300)
        assertEquals(name, tv.focused())
    }

    /** Addons opened on "Back": the remote now starts on the first thing to do there. */
    @Test fun addonsOpensOnItsFirstControlAndASwitchLeadsToItsOwnActions() {
        tv.start()
        rail("Addons")
        tv.press(KEYCODE_DPAD_CENTER, 1_200)
        assertNotEquals("Back", tv.focused())
        var tries = 0
        while (!tv.focused().startsWith("Disable ") && tries++ < 8) tv.press(KEYCODE_DPAD_DOWN, 350)
        val addon = tv.focused().removePrefix("Disable ")
        assertTrue("no addon switch reached, on ${tv.focused()}", tv.focused().startsWith("Disable "))
        // By distance alone Down from the switch landed on "Remove".
        press(KEYCODE_DPAD_DOWN, "Edit label for $addon")
        press(KEYCODE_DPAD_UP, "Disable $addon")
    }

    /** Open torrent opened on "Back" too; it starts on the link field. */
    @Test fun openTorrentOpensOnTheLinkField() {
        tv.start()
        rail("Settings")
        tv.press(KEYCODE_DPAD_CENTER, 600)
        tv.press(KEYCODE_DPAD_RIGHT, 600)
        var tries = 0
        while (!tv.focused().startsWith("Open torrent") && tries++ < 8) tv.press(KEYCODE_DPAD_DOWN, 350)
        assertTrue("Open torrent not reached, on ${tv.focused()}", tv.focused().startsWith("Open torrent"))
        tv.press(KEYCODE_DPAD_CENTER, 1_200)
        assertEquals("Magnet link", tv.focused())
    }
}
