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
        press(KEYCODE_DPAD_CENTER, "All", 2_000)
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
        tv.press(KEYCODE_DPAD_CENTER, 1_200)
        var tries = 0
        while (!tv.focused().startsWith("Open torrent") && tries++ < 8) tv.press(KEYCODE_DPAD_DOWN, 350)
        assertTrue("Open torrent not reached, on ${tv.focused()}", tv.focused().startsWith("Open torrent"))
        tv.press(KEYCODE_DPAD_CENTER, 1_200)
        assertEquals("Magnet link", tv.focused())
    }

    private fun toTheWatchedButton(): String {
        tv.start()
        tv.press(KEYCODE_DPAD_DOWN); tv.press(KEYCODE_DPAD_DOWN); tv.press(KEYCODE_DPAD_CENTER, 1_500)
        repeat(3) { tv.press(KEYCODE_DPAD_RIGHT) }
        assertTrue("not on the watched button: ${tv.focused()}", tv.focused().startsWith("Mark ") && tv.focused().endsWith(" watched"))
        return tv.focused()
    }

    /** "Undo" on a toast sat outside every page's focus route: no key reached it. It now takes focus while it shows. */
    @Test fun undoOnAToastIsUnderTheRemoteAndGivesFocusBack() {
        val button = toTheWatchedButton()
        tv.press(KEYCODE_DPAD_CENTER, 150); tv.settle(700)
        assertTrue("Undo did not take focus: ${tv.focused()}", tv.focused().startsWith("Undo "))
        // OK undoes, and focus is back on the button that was pressed.
        tv.press(KEYCODE_DPAD_CENTER, 900)
        assertEquals(button, tv.focused())
        // Down never costs a press: it carries on from where the remote was.
        tv.press(KEYCODE_DPAD_CENTER, 150); tv.settle(700)
        assertTrue(tv.focused().startsWith("Undo "))
        tv.press(KEYCODE_DPAD_DOWN, 600)
        assertTrue("Down stayed in the toast or on the button: ${tv.focused()}", !tv.focused().startsWith("Undo ") && !tv.focused().endsWith(" watched"))
    }

    @Test fun aToastThatLeavesHandsFocusBack() {
        toTheWatchedButton()
        tv.press(KEYCODE_DPAD_CENTER, 150); tv.settle(700)
        assertTrue(tv.focused().startsWith("Undo "))
        tv.settle(7_000)
        assertTrue("focus was not handed back: ${tv.focused()}", tv.focused().endsWith(" watched") && !tv.focused().startsWith("Undo "))
        // And Back while it shows closes nothing: it only gives focus back.
        tv.press(KEYCODE_DPAD_CENTER, 150); tv.settle(700)
        assertTrue(tv.focused().startsWith("Undo "))
        tv.press(KEYCODE_BACK, 800)
        assertTrue("Back left the page or the toast kept focus: ${tv.focused()}", tv.focused().endsWith(" watched") && !tv.focused().startsWith("Undo "))
    }

    /** Library and Settings left focus on the open rail after OK, where Home and Search moved into the page. One rule now. */
    @Test fun okOnARailItemEntersItsPage() {
        tv.start()
        rail("Library")
        press(KEYCODE_DPAD_CENTER, "All", 2_000)
        rail("Settings")
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        assertTrue("still on the rail: ${tv.focused()}", tv.focused() !in setOf("Home", "Search", "Library", "Addons", "Settings"))
        tv.press(KEYCODE_DPAD_LEFT, 500)
        repeat(4) { tv.press(KEYCODE_DPAD_UP, 300) }
        assertEquals("Home", tv.focused())
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        assertTrue("still on the rail: ${tv.focused()}", tv.focused() !in setOf("Home", "Search", "Library", "Addons", "Settings"))
    }

    /** Every control is a place the page remembers: Left to the rail and Right again used to restart Settings at its first row. */
    @Test fun aPageRemembersItsRowAcrossTheRail() {
        tv.start()
        rail("Settings")
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        repeat(3) { tv.press(KEYCODE_DPAD_DOWN, 400) }
        val row = tv.focused()
        tv.press(KEYCODE_DPAD_LEFT, 600)
        assertEquals("Settings", tv.focused())
        press(KEYCODE_DPAD_RIGHT, row, 800)
        tv.press(KEYCODE_DPAD_LEFT, 600)
        repeat(4) { if (tv.focused() != "Library") tv.press(KEYCODE_DPAD_UP, 300) }
        assertEquals("Library", tv.focused())
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        press(KEYCODE_DPAD_RIGHT, "Movies")
        tv.press(KEYCODE_DPAD_LEFT, 400); tv.press(KEYCODE_DPAD_LEFT, 600)
        assertEquals("Library", tv.focused())
        press(KEYCODE_DPAD_RIGHT, "All", 800)
    }

    /** Back from a related title used to start the first title's page over at the top, on its Play button. */
    @Test fun backFromARelatedTitleReturnsToItsCard() {
        tv.start(TvShellDriver.standInCore(withEpisodes = true))
        repeat(3) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        tv.press(KEYCODE_DPAD_CENTER); tv.awaitFocus("Choose an episode of The title's page")
        press(KEYCODE_DPAD_CENTER, "Play The title's page, S1 · E1 · Chapter 1.1", 1_500)
        repeat(20) { if (tv.focused() != "Show 2") tv.press(KEYCODE_DPAD_DOWN, 300) }
        assertEquals("Show 2", tv.focused())
        press(KEYCODE_DPAD_RIGHT, "Show 3", 400)
        tv.press(KEYCODE_DPAD_CENTER, 2_500)
        assertTrue("the related title did not open: ${tv.focused()}", tv.focused() != "Show 3")
        press(KEYCODE_BACK, "Show 3", 3_500)
    }
}
