package app.kleer.ui

import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The television shell driven with the remote across its screens: where each key leaves focus. Every case here was
 * wrong before 2026-11-12's navigation pass. Sheets (dialogs) are not covered: Robolectric gives their window no focus.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val tv = TvShellDriver(compose)
    @After fun closeCore() = tv.close()

    private fun press(key: Int, expected: String, wait: Long = 800) {
        tv.press(key, wait)
        assertEquals(expected, tv.focused())
    }

    @Test fun downAndUpBetweenShelvesKeepTheColumn() {
        tv.start(TvShellDriver.standInCore(withEpisodes = true))
        press(KEYCODE_DPAD_DOWN, "Resume War")
        press(KEYCODE_DPAD_DOWN, "Film 1")
        press(KEYCODE_DPAD_DOWN, "Show 1")
        press(KEYCODE_DPAD_DOWN, "Premiere 1")
        // The shelf below was not laid out yet: focus went to the seventh card of it.
        press(KEYCODE_DPAD_DOWN, "Pilot 1")
        press(KEYCODE_DPAD_UP, "Premiere 1")
        press(KEYCODE_DPAD_RIGHT, "Premiere 2", 400)
        press(KEYCODE_DPAD_RIGHT, "Premiere 3", 400)
        press(KEYCODE_DPAD_DOWN, "Pilot 3")
        press(KEYCODE_DPAD_UP, "Premiere 3")
        press(KEYCODE_DPAD_UP, "Show 3")
        press(KEYCODE_DPAD_UP, "Film 3")
    }

    @Test fun aTitlePageGoesFromItsEpisodesToItsSeasonsAndToMoreLikeThis() {
        tv.start(TvShellDriver.standInCore(withEpisodes = true))
        repeat(3) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        assertEquals("Show 1", tv.focused())
        tv.press(KEYCODE_DPAD_CENTER); tv.awaitFocus("Choose an episode of The title's page")
        press(KEYCODE_DPAD_CENTER, "Play The title's page, S1 · E1 · Chapter 1.1", 1_500)
        press(KEYCODE_DPAD_DOWN, "Play The title's page, S1 · E2 · Chapter 1.2")
        press(KEYCODE_DPAD_UP, "Play The title's page, S1 · E1 · Chapter 1.1")
        // Up reaches the season that is chosen, not the chip nearest by position.
        press(KEYCODE_DPAD_UP, "All seasons")
        press(KEYCODE_DPAD_RIGHT, "Season 1")
        press(KEYCODE_DPAD_RIGHT, "Season 2")
        press(KEYCODE_DPAD_CENTER, "Season 2", 1_500)
        press(KEYCODE_DPAD_DOWN, "Play The title's page, S2 · E1 · Chapter 2.1")
        press(KEYCODE_DPAD_UP, "Season 2")
        // Down from the last episode enters More like this at its first card, not the one under the episode's middle.
        press(KEYCODE_DPAD_DOWN, "Play The title's page, S2 · E1 · Chapter 2.1")
        repeat(7) { tv.press(KEYCODE_DPAD_DOWN, 300) }
        assertEquals("Play The title's page, S2 · E8 · Chapter 2.8", tv.focused())
        // (The page is Show 1's, so the row starts at Show 2.)
        press(KEYCODE_DPAD_DOWN, "Show 2")
        press(KEYCODE_DPAD_RIGHT, "Show 3", 400)
        press(KEYCODE_DPAD_UP, "Play The title's page, S2 · E8 · Chapter 2.8")
        // And back down to the card that was left there.
        press(KEYCODE_DPAD_DOWN, "Show 3")
    }

    @Test fun backInASectionGoesToItsRailItemThenHome() {
        tv.start()
        press(KEYCODE_DPAD_LEFT, "Home")
        press(KEYCODE_DPAD_DOWN, "Search", 500)
        press(KEYCODE_DPAD_DOWN, "Library", 500)
        press(KEYCODE_DPAD_CENTER, "Library", 2_000)
        press(KEYCODE_DPAD_RIGHT, "All")
        press(KEYCODE_BACK, "Library", 1_500)
        press(KEYCODE_BACK, "Home", 1_500)
    }

    @Test fun theLibraryGridHasOneStopPerTitle() {
        tv.start()
        press(KEYCODE_DPAD_LEFT, "Home")
        repeat(2) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        press(KEYCODE_DPAD_CENTER, "Library", 2_000)
        press(KEYCODE_DPAD_RIGHT, "All")
        press(KEYCODE_DPAD_DOWN, "Resume War")
        press(KEYCODE_DPAD_DOWN, "War")
        // Right goes along the posters; the actions button under each poster is no longer a stop of its own.
        press(KEYCODE_DPAD_RIGHT, "Dexter", 400)
        press(KEYCODE_DPAD_DOWN, "Dexter")
        press(KEYCODE_DPAD_UP, "Resume War")
    }

    @Test fun backFromAddonsOpenedOnTheRailReturnsToTheRail() {
        tv.start()
        press(KEYCODE_DPAD_LEFT, "Home")
        repeat(3) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        assertEquals("Addons", tv.focused())
        tv.press(KEYCODE_DPAD_CENTER, 2_500)
        tv.press(KEYCODE_BACK, 2_500)
        assertEquals("Addons", tv.focused())
        press(KEYCODE_DPAD_DOWN, "Settings", 500)
    }

    @Test fun backFromOpenTorrentReturnsToItsRow() {
        tv.start()
        press(KEYCODE_DPAD_LEFT, "Home")
        repeat(4) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        press(KEYCODE_DPAD_CENTER, "Settings", 2_000)
        press(KEYCODE_DPAD_RIGHT, "Open torrent, Play a magnet link or a .torrent file")
        tv.press(KEYCODE_DPAD_CENTER, 2_500)
        tv.press(KEYCODE_BACK, 2_500)
        assertEquals("Open torrent, Play a magnet link or a .torrent file", tv.focused())
        press(KEYCODE_BACK, "Settings", 1_500)
    }

    @Test fun downFromTheSearchFieldGoesToTheControlUnderIt() {
        tv.start()
        press(KEYCODE_DPAD_LEFT, "Home")
        press(KEYCODE_DPAD_DOWN, "Search", 500)
        press(KEYCODE_DPAD_CENTER, "Search", 2_000)
        press(KEYCODE_DPAD_RIGHT, "Search movies and series")
        press(KEYCODE_DPAD_DOWN, "Browse catalog filters")
        press(KEYCODE_DPAD_DOWN, "Film 1")
        press(KEYCODE_DPAD_UP, "Browse catalog filters")
        press(KEYCODE_DPAD_UP, "Search movies and series")
    }

    @Test fun heldRightAlongAShelfMovesOneCardPerRepeat() {
        tv.start()
        repeat(2) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        assertEquals("Film 1", tv.focused())
        // A held D-pad repeats about every 50 ms.
        tv.burst(KEYCODE_DPAD_RIGHT, 8, 50)
        assertEquals("Film 9", tv.focused())
    }

    @Test fun rightFromTheLastLibraryPosterStaysOnIt() {
        tv.start()
        press(KEYCODE_DPAD_LEFT, "Home")
        repeat(2) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        press(KEYCODE_DPAD_CENTER, "Library", 2_000)
        press(KEYCODE_DPAD_RIGHT, "All")
        press(KEYCODE_DPAD_RIGHT, "Movies")
        // Films only: Interstellar and Dune, one short row with nothing to its right but the filters above.
        press(KEYCODE_DPAD_CENTER, "Movies")
        tv.press(KEYCODE_DPAD_DOWN)
        val first = tv.focused()
        assertEquals(true, first in setOf("Interstellar", "Dune"))
        tv.press(KEYCODE_DPAD_RIGHT)
        val last = tv.focused()
        assertEquals(true, last in setOf("Interstellar", "Dune") && last != first)
        // It went up to a filter chip.
        press(KEYCODE_DPAD_RIGHT, last)
    }

    @Test fun homeKeepsItsCardAfterAnotherSectionAndBack() {
        tv.start()
        repeat(3) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        press(KEYCODE_DPAD_RIGHT, "Show 2", 400)
        press(KEYCODE_BACK, "Home", 1_500)
        repeat(2) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        press(KEYCODE_DPAD_CENTER, "Library", 2_000)
        press(KEYCODE_DPAD_RIGHT, "All")
        press(KEYCODE_BACK, "Library", 1_500)
        // Back on the rail goes Home with the rail focused; Right goes back to the card that was left (it went to the
        // first card of the nearest shelf).
        press(KEYCODE_BACK, "Home", 3_000)
        press(KEYCODE_DPAD_RIGHT, "Show 2")
        // And by the rail's own Home item.
        press(KEYCODE_DPAD_RIGHT, "Show 3", 400)
        press(KEYCODE_DPAD_LEFT, "Show 2", 400)
        press(KEYCODE_DPAD_LEFT, "Show 1", 400)
        press(KEYCODE_DPAD_LEFT, "Home")
        press(KEYCODE_DPAD_DOWN, "Search", 500)
        press(KEYCODE_DPAD_CENTER, "Search", 2_000)
        press(KEYCODE_DPAD_UP, "Home", 500)
        tv.press(KEYCODE_DPAD_CENTER, 3_000)
        assertEquals("Show 1", tv.focused())
    }
}
