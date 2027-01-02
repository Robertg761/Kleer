package app.kleer.ui

import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
        // OK on a rail item enters its page.
        press(KEYCODE_DPAD_CENTER, "All", 2_000)
        press(KEYCODE_BACK, "Library", 1_500)
        press(KEYCODE_BACK, "Home", 1_500)
    }

    @Test fun theLibraryGridHasOneStopPerTitle() {
        tv.start()
        press(KEYCODE_DPAD_LEFT, "Home")
        repeat(2) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        // OK on a rail item enters its page.
        press(KEYCODE_DPAD_CENTER, "All", 2_000)
        press(KEYCODE_DPAD_DOWN, "Resume War")
        press(KEYCODE_DPAD_DOWN, "War")
        // Right goes along the posters; the actions button under each poster is no longer a stop of its own.
        press(KEYCODE_DPAD_RIGHT, "Dexter", 400)
        press(KEYCODE_DPAD_DOWN, "Dexter")
        press(KEYCODE_DPAD_UP, "Resume War")
    }

    @Test fun titlesWithTheSameJoinedTypeAndIdStayReachableInLibraryAndHome() {
        // Both used to have the key "movies42". Library crashed and Home silently dropped the second.
        tv.start(TvShellDriver.standInCore(library = listOf(
            TvShellDriver.watching("s42", "movie", "First", null, 2, "2026-11-14T05:00:00Z"),
            TvShellDriver.watching("42", "movies", "Second", null, 2, "2026-11-13T05:00:00Z")
        )))
        press(KEYCODE_DPAD_LEFT, "Home")
        repeat(2) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        press(KEYCODE_DPAD_CENTER, "All", 2_000)
        press(KEYCODE_DPAD_DOWN, "Resume First")
        press(KEYCODE_DPAD_RIGHT, "Resume Second")
        press(KEYCODE_DPAD_LEFT, "Resume First")
        press(KEYCODE_DPAD_DOWN, "First")
        press(KEYCODE_DPAD_RIGHT, "Second")
        press(KEYCODE_BACK, "Library", 1_500)
        press(KEYCODE_BACK, "Home", 1_500)
        compose.onNodeWithContentDescription("Resume First").assertIsDisplayed()
        compose.onNodeWithContentDescription("Resume Second").assertIsDisplayed()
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
        // OK on a rail item enters its page.
        press(KEYCODE_DPAD_CENTER, SIGN_IN_ROW, 2_000)
        press(KEYCODE_DPAD_DOWN, "Open torrent, Play a magnet link or a .torrent file")
        tv.press(KEYCODE_DPAD_CENTER, 2_500)
        tv.press(KEYCODE_BACK, 2_500)
        assertEquals("Open torrent, Play a magnet link or a .torrent file", tv.focused())
        press(KEYCODE_BACK, "Settings", 1_500)
    }

    @Test fun menuOnTheRailStillOpensQuickSettings() {
        tv.start()
        press(KEYCODE_DPAD_LEFT, "Home")
        tv.press(KEYCODE_MENU, 800)
        compose.onNodeWithText("Quick settings").assertIsDisplayed()
    }

    @Test fun menuOnALibraryPosterOpensThatTitlesActions() {
        tv.start()
        press(KEYCODE_DPAD_LEFT, "Home")
        repeat(2) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        press(KEYCODE_DPAD_CENTER, "All", 2_000)
        press(KEYCODE_DPAD_DOWN, "Resume War")
        press(KEYCODE_DPAD_DOWN, "War")
        tv.press(KEYCODE_MENU, 800)
        compose.onNodeWithContentDescription("View details for War").assertIsDisplayed()
        compose.onNodeWithText("Quick settings").assertDoesNotExist()
    }

    @Test fun rewindSubtitlesAreTheSameSwitchInAudioAndSkippingSettings() {
        tv.start()
        press(KEYCODE_DPAD_LEFT, "Home")
        repeat(4) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        press(KEYCODE_DPAD_CENTER, SIGN_IN_ROW, 2_000)
        fun downTo(label: String) {
            var presses = 0
            while (!tv.focused().startsWith(label) && presses++ < 10) tv.press(KEYCODE_DPAD_DOWN)
            compose.onNodeWithText(label).assertIsDisplayed().assertIsFocused()
        }
        downTo("Audio & subtitles")
        tv.press(KEYCODE_DPAD_CENTER)
        downTo("Subtitles after skipping back")
        val row = compose.onNodeWithText("Subtitles after skipping back")
        row.assertIsOff()
        tv.press(KEYCODE_DPAD_CENTER)
        row.assertIsFocused().assertIsOn()
        downTo("Skipping & resume")
        tv.press(KEYCODE_DPAD_CENTER)
        downTo("Subtitles after skipping back")
        row.assertIsOn()
        tv.press(KEYCODE_DPAD_CENTER)
        row.assertIsFocused().assertIsOff()
    }

    @Test fun loudnessEqualizationIsReachableWithoutOpeningAPlaybackSubmenu() {
        tv.start()
        press(KEYCODE_DPAD_LEFT, "Home")
        repeat(4) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        press(KEYCODE_DPAD_CENTER, SIGN_IN_ROW, 2_000)
        var presses = 0
        while (!tv.focused().startsWith("Loudness equalization") && presses++ < 10) tv.press(KEYCODE_DPAD_DOWN, 500)
        val row = compose.onNodeWithText("Loudness equalization")
        row.assertIsDisplayed().assertIsFocused().assertIsOff()
        tv.press(KEYCODE_DPAD_CENTER, 800)
        row.assertIsFocused().assertIsOn()
        tv.press(KEYCODE_DPAD_CENTER, 800)
        row.assertIsFocused().assertIsOff()
    }

    /**
     * Issue #13: the privacy note and version line sit under the last control; Down has to bring them on screen.
     * Issue #47: the version line is plain text, not a focus stop: reaching the last control scrolls them into view.
     */
    @Test fun downPastSettingsLastControlShowsThePrivacyNoteAndVersion() {
        tv.start()
        press(KEYCODE_DPAD_LEFT, "Home")
        repeat(4) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        press(KEYCODE_DPAD_CENTER, SIGN_IN_ROW, 2_000)
        var last = ""
        var presses = 0
        while (tv.focused() != last && presses++ < 30) { last = tv.focused(); tv.press(KEYCODE_DPAD_DOWN, 500) }
        assertTrue("focus went to the version line", !tv.focused().startsWith("Kleer ·"))
        assertTrue("focus stopped at ${tv.focused()}", tv.focused().startsWith("Check"))
        tv.settle(1_000)
        compose.onNodeWithText("Kleer ·", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Private on this device").assertIsDisplayed()
    }

    @Test fun accountOpensOnItsMainActionAndBackReturnsToItsRow() {
        tv.start()
        press(KEYCODE_DPAD_LEFT, "Home")
        repeat(4) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        // OK on a rail item enters its page.
        press(KEYCODE_DPAD_CENTER, SIGN_IN_ROW, 2_000)
        // A TV signs in with a phone: the QR code is the first thing offered, not Back.
        press(KEYCODE_DPAD_CENTER, "Sign in with your phone", 2_500)
        press(KEYCODE_DPAD_DOWN, "Use email on this TV")
        press(KEYCODE_BACK, SIGN_IN_ROW, 2_500)
    }

    @Test fun downFromTheSearchFieldGoesToTheControlUnderIt() {
        tv.start()
        press(KEYCODE_DPAD_LEFT, "Home")
        press(KEYCODE_DPAD_DOWN, "Search", 500)
        // OK on Search goes straight into the field, so the rail folds away.
        press(KEYCODE_DPAD_CENTER, "Search movies and series", 2_000)
        press(KEYCODE_DPAD_DOWN, "Catalogs")
        press(KEYCODE_DPAD_DOWN, "Film 1")
        press(KEYCODE_DPAD_UP, "Catalogs")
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
        // OK on a rail item enters its page.
        press(KEYCODE_DPAD_CENTER, "All", 2_000)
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
        // OK on a rail item enters its page.
        press(KEYCODE_DPAD_CENTER, "All", 2_000)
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
        press(KEYCODE_DPAD_CENTER, "Search movies and series", 2_000)
        press(KEYCODE_DPAD_LEFT, "Search", 500)
        press(KEYCODE_DPAD_UP, "Home", 500)
        tv.press(KEYCODE_DPAD_CENTER, 3_000)
        assertEquals("Show 1", tv.focused())
    }

    @Test fun searchOnTheRailAlwaysOpensTheSearchPage() {
        tv.start()
        press(KEYCODE_DPAD_LEFT, "Home")
        press(KEYCODE_DPAD_DOWN, "Search", 500)
        press(KEYCODE_DPAD_CENTER, "Search movies and series", 2_000)
        // Open a catalog page from the filters (the way a genre opens one).
        press(KEYCODE_DPAD_DOWN, "Catalogs")
        tv.press(KEYCODE_DPAD_CENTER, 800)
        tv.press(KEYCODE_DPAD_DOWN, 800)
        val chip = tv.focused()
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        assertEquals("$chip opened a catalog page", 0, compose.onAllNodesWithText("Search movies and series").fetchSemanticsNodes().size)
        // Search on the rail: the search page, field at the top and focused, not the catalog page left open.
        repeat(8) { if (tv.focused() != "Search") tv.press(KEYCODE_DPAD_LEFT, 600) }
        assertEquals("Search", tv.focused())
        press(KEYCODE_DPAD_CENTER, "Search movies and series", 2_000)
        compose.onNodeWithText("Search movies and series").assertExists()
        val top = compose.onNodeWithText("Search movies and series").fetchSemanticsNode().boundsInRoot.top
        assertEquals("field near the top: $top", true, top < 120f * compose.density.density)
    }

    @Test fun pickingASeasonLeavesThePageWhereItIs() {
        tv.start(TvShellDriver.standInCore(withEpisodes = true))
        repeat(3) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        tv.press(KEYCODE_DPAD_CENTER); tv.awaitFocus("Choose an episode of The title's page")
        press(KEYCODE_DPAD_CENTER, "Play The title's page, S1 · E1 · Chapter 1.1", 1_500)
        press(KEYCODE_DPAD_UP, "All seasons")
        press(KEYCODE_DPAD_RIGHT, "Season 1")
        press(KEYCODE_DPAD_RIGHT, "Season 2")
        val before = compose.onNodeWithText("Season 2").fetchSemanticsNode().boundsInRoot.top
        press(KEYCODE_DPAD_CENTER, "Season 2", 1_500)
        val after = compose.onNodeWithText("Season 2").fetchSemanticsNode().boundsInRoot.top
        // It used to jump its row to the top of the screen.
        assertEquals(before, after, 1f)
        compose.onNodeWithText("E1 · Chapter 2.1", substring = true).assertExists()
        assertEquals(0, compose.onAllNodesWithText("Chapter 1.1", substring = true).fetchSemanticsNodes().size)
        press(KEYCODE_DPAD_DOWN, "Play The title's page, S2 · E1 · Chapter 2.1")
        press(KEYCODE_DPAD_UP, "Season 2")
        press(KEYCODE_DPAD_LEFT, "Season 1")
        press(KEYCODE_DPAD_CENTER, "Season 1", 1_500)
        press(KEYCODE_DPAD_DOWN, "Play The title's page, S1 · E1 · Chapter 1.1")
    }

    @Test fun upFromTheEpisodesReachesTheSeasonInProgressFarAlongItsRow() {
        // Eleven seasons, in progress in season 9: its chip starts beyond the right edge of the chips' row.
        tv.start(TvShellDriver.standInCore(withEpisodes = true, seasons = 11, perSeason = 12, showAt = "top-series-0:9:4"))
        repeat(3) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        assertEquals("Show 1", tv.focused())
        press(KEYCODE_DPAD_CENTER, "Resume The title's page", 3_000)
        // The actions are one row (issue #34): Down enters the seasons on the one chosen (it went to "All seasons").
        press(KEYCODE_DPAD_DOWN, "Season 9")
        press(KEYCODE_DPAD_DOWN, "Play The title's page, S9 · E1 · Chapter 9.1")
        // Far enough down that the chips' row leaves the page.
        for (episode in 2..10) press(KEYCODE_DPAD_DOWN, "Play The title's page, S9 · E$episode · Chapter 9.$episode", 600)
        for (episode in 9 downTo 1) press(KEYCODE_DPAD_UP, "Play The title's page, S9 · E$episode · Chapter 9.$episode", 600)
        // Up from the first episode did nothing, however often it was pressed.
        press(KEYCODE_DPAD_UP, "Season 9")
        press(KEYCODE_DPAD_LEFT, "Season 8", 500)
        press(KEYCODE_DPAD_CENTER, "Season 8", 1_500)
        press(KEYCODE_DPAD_DOWN, "Play The title's page, S8 · E1 · Chapter 8.1")
        press(KEYCODE_DPAD_UP, "Season 8")
    }

    @Test fun aSeasonPickedFarAlongIsStillThereAfterScrollingTheEpisodes() {
        tv.start(TvShellDriver.standInCore(withEpisodes = true, seasons = 11, perSeason = 12))
        repeat(3) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        tv.press(KEYCODE_DPAD_CENTER); tv.awaitFocus("Choose an episode of The title's page")
        press(KEYCODE_DPAD_CENTER, "Play The title's page, S1 · E1 · Chapter 1.1", 1_500)
        press(KEYCODE_DPAD_UP, "All seasons")
        for (number in 1..10) press(KEYCODE_DPAD_RIGHT, "Season $number", 500)
        press(KEYCODE_DPAD_CENTER, "Season 10", 1_500)
        press(KEYCODE_DPAD_DOWN, "Play The title's page, S10 · E1 · Chapter 10.1")
        for (episode in 2..11) press(KEYCODE_DPAD_DOWN, "Play The title's page, S10 · E$episode · Chapter 10.$episode", 600)
        for (episode in 10 downTo 1) press(KEYCODE_DPAD_UP, "Play The title's page, S10 · E$episode · Chapter 10.$episode", 600)
        press(KEYCODE_DPAD_UP, "Season 10")
    }
}

private const val SIGN_IN_ROW = "Sign in to sync, Keep your place, Library and addons the same on your TV and phone"
