package app.kleer.ui

import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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

/** Feature 15 with a remote: a film's series as a row under its buttons, only with a TMDB key. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvFilmSeriesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val tv = TvShellDriver(compose)
    private val setup = FilmSeriesTestSetup()

    @Before fun install() = setup.install()
    @After fun tearDown() { tv.close(); setup.tearDown() }

    private fun showing(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun openFilm() {
        tv.start()
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        tv.awaitFocus("Play The title's page")
    }

    @Test fun withoutAKeyThePageIsAsBeforeAndNothingIsAsked() {
        openFilm()
        tv.settle(1_000)
        assertFalse(showing("Collection"))
        assertTrue(setup.tmdb.asked.isEmpty())
        // Down from the buttons goes to More like this, as before.
        var presses = 0
        while (tv.focused().startsWith("Play") || tv.focused().contains("Mark") || tv.focused().contains("Save")) {
            tv.press(KEYCODE_DPAD_DOWN, 600); if (presses++ > 4) break
        }
        assertFalse(tv.focused(), tv.focused().contains("Batman"))
    }

    @Test fun withAKeyTheSeriesShowsInOrderAndOkOpensTheNextFilmAndBackReturnsToIt() {
        setup.setKey()
        openFilm()
        tv.settle(1_500)
        assertEquals("Focus never moves when the row arrives", "Play The title's page", tv.focused())
        assertEquals(5, setup.tmdb.asked.size)
        // Down reaches the row (the first stop under the buttons), entering on its first film.
        var presses = 0
        while (!tv.focused().contains("Batman Begins") && presses++ < 4) tv.press(KEYCODE_DPAD_DOWN, 800)
        assertTrue(tv.focused(), tv.focused().contains("Batman Begins"))
        assertTrue(showing("The Dark Knight Collection"))
        assertTrue("The page's own film is marked", showing("THIS FILM"))
        app.kleer.ui.RatingsTestSetup.shot(compose, "tv-film-series", tv::settle)
        tv.press(KEYCODE_DPAD_RIGHT, 600)
        assertTrue(tv.focused(), tv.focused().contains("this film"))
        tv.press(KEYCODE_DPAD_RIGHT, 600)
        assertTrue(tv.focused(), tv.focused().contains("The Dark Knight Rises"))
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        tv.awaitFocus("Play The title's page")
        setup.tmdb.asked.clear()
        tv.press(KEYCODE_BACK, 2_000)
        tv.settle(1_000)
        assertTrue(tv.focused(), tv.focused().contains("The Dark Knight Rises"))
        assertTrue("Nothing asked again", setup.tmdb.asked.isEmpty())
    }
}
