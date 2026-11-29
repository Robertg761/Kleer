package app.kleer.ui

import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Searching an actor's name on the television: her films first, then her series, then titles about her. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvPersonSearchTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val tv = TvShellDriver(compose)
    @After fun closeCore() = tv.close()

    private fun search(query: String) {
        tv.start()
        tv.press(KEYCODE_DPAD_LEFT, 800)
        tv.press(KEYCODE_DPAD_DOWN, 500)
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        assertEquals("Search movies and series", tv.focused())
        // OK on the focused field starts editing it, as on the television.
        tv.press(KEYCODE_DPAD_CENTER, 500)
        compose.onNodeWithTag("search-field").performTextInput(query)
        compose.onNodeWithTag("search-field").performImeAction()
    }

    private fun press(key: Int, expected: String, wait: Long = 800) {
        tv.press(key, wait)
        assertEquals(expected, tv.focused())
    }

    @Test fun anActorsNameListsTheirMoviesThenSeriesThenTitlesAboutThem() {
        search(TvShellDriver.PERSON)
        // The keyboard's Search key lands on her first film, not on the documentary that carries her name.
        tv.awaitFocus("Night Train")
        compose.onNodeWithText("Movies with Ava Stone").assertExists()
        // Five posters a row: Down keeps the column through the films, into the series, then the titles about her.
        press(KEYCODE_DPAD_DOWN, "Glass Houses")
        press(KEYCODE_DPAD_DOWN, "Northern Line")
        compose.onNodeWithText("Series with Ava Stone").assertExists()
        press(KEYCODE_DPAD_DOWN, "Ava Stone: A Life")
        compose.onNodeWithText("About Ava Stone").assertExists()
        // Up retraces the same column, and from the first row reaches the type chips.
        press(KEYCODE_DPAD_UP, "Northern Line")
        press(KEYCODE_DPAD_UP, "Glass Houses")
        press(KEYCODE_DPAD_UP, "Night Train")
        press(KEYCODE_DPAD_UP, "All")
        press(KEYCODE_DPAD_DOWN, "Night Train")
        // A column the row below does not reach: Down goes to that row's last card, and Up back above it.
        press(KEYCODE_DPAD_RIGHT, "Harbor Lights", 400)
        press(KEYCODE_DPAD_RIGHT, "Paper Moon", 400)
        press(KEYCODE_DPAD_DOWN, "Iron Bay")
        press(KEYCODE_DPAD_DOWN, "Saltmarsh")
        press(KEYCODE_DPAD_UP, "Iron Bay")
        press(KEYCODE_DPAD_UP, "Paper Moon")
    }

    @Test fun upInALongTitleSearchKeepsTheColumn() {
        search("Dune")
        tv.awaitFocus("Dune 1")
        // No headings for a title search.
        assertEquals(0, compose.onAllNodesWithText("Movies with Dune").fetchSemanticsNodes().size)
        press(KEYCODE_DPAD_DOWN, "Dune 6")
        press(KEYCODE_DPAD_DOWN, "Dune 11")
        press(KEYCODE_DPAD_DOWN, "Dune 16")
        // Up from a scrolled grid drifted to the end of the row above (Dune 10, then Dune 5).
        press(KEYCODE_DPAD_UP, "Dune 11")
        press(KEYCODE_DPAD_UP, "Dune 6")
        press(KEYCODE_DPAD_UP, "Dune 1")
        press(KEYCODE_DPAD_UP, "All")
    }
}
