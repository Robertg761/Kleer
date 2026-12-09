package app.kleer.ui

import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Back and entry points found in the navigation pass of 2026-12-09, driven with the remote on the television shell. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvBackNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val tv = TvShellDriver(compose)
    @After fun closeCore() = tv.close()

    private val trail = mutableListOf<String>()
    private fun step(key: Int, wait: Long = 800): String { tv.press(key, wait); return tv.focused().also { trail += "${keyName(key)} -> $it" } }
    private fun keyName(key: Int) = when (key) { KEYCODE_DPAD_UP -> "Up"; KEYCODE_DPAD_DOWN -> "Down"; KEYCODE_DPAD_LEFT -> "Left"
        KEYCODE_DPAD_RIGHT -> "Right"; KEYCODE_DPAD_CENTER -> "OK"; KEYCODE_BACK -> "Back"; else -> "$key" }
    private fun expect(expected: String, actual: String) = assertEquals("trail: ${trail.joinToString(" ; ")}", expected, actual)

    /** A cast name's search, Back to the title, then Back again: Home, on the card that opened the title (not the search). */
    @Test fun backFromACastSearchThenFromTheTitleReturnsHome() {
        tv.start(TvShellDriver.standInCore(cast = listOf("Ada Lovelace", "Alan Turing")))
        step(KEYCODE_DPAD_DOWN); expect("Film 1", step(KEYCODE_DPAD_DOWN))
        expect("Film 2", step(KEYCODE_DPAD_RIGHT))
        step(KEYCODE_DPAD_CENTER, 2_500)
        var tries = 0
        while (!tv.focused().contains("Ada Lovelace") && tries++ < 12) step(KEYCODE_DPAD_DOWN, 500)
        step(KEYCODE_DPAD_CENTER, 2_500)
        assertTrue("trail: $trail", tv.focused().startsWith("Ada Lovelace"))
        assertTrue("trail: $trail", step(KEYCODE_BACK, 3_000).contains("Movies and series with Ada Lovelace"))
        expect("Film 2", step(KEYCODE_BACK, 3_000))
    }

    /** The same from a related title: Back walks back through the titles, then Home. */
    @Test fun backFromACastSearchKeepsTheTitlesBehindIt() {
        tv.start(TvShellDriver.standInCore(cast = listOf("Ada Lovelace")))
        step(KEYCODE_DPAD_DOWN); expect("Film 1", step(KEYCODE_DPAD_DOWN))
        step(KEYCODE_DPAD_CENTER, 2_500)
        // Down past the cast to More like this, and open a related title.
        var tries = 0
        while (!tv.focused().contains("Ada Lovelace") && tries++ < 12) step(KEYCODE_DPAD_DOWN, 500)
        val related = step(KEYCODE_DPAD_DOWN, 600)
        assertFalse("trail: $trail", related.contains("Ada Lovelace"))
        step(KEYCODE_DPAD_CENTER, 2_500)
        tries = 0
        while (!tv.focused().contains("Ada Lovelace") && tries++ < 12) step(KEYCODE_DPAD_DOWN, 500)
        step(KEYCODE_DPAD_CENTER, 2_500)
        assertTrue("trail: $trail", step(KEYCODE_BACK, 3_000).contains("Ada Lovelace"))
        expect(related, step(KEYCODE_BACK, 3_000))
        expect("Film 1", step(KEYCODE_BACK, 3_000))
    }

    /** Back from Addons lands on Addons in the rail; another Back goes to Home's entry instead of leaving the app. */
    @Test fun backOnTheRailsAddonsEntryGoesToHomeBeforeLeaving() {
        tv.start()
        expect("Home", step(KEYCODE_DPAD_LEFT))
        var tries = 0
        while (tv.focused() != "Addons" && tries++ < 6) step(KEYCODE_DPAD_DOWN, 500)
        expect("Addons", tv.focused())
        step(KEYCODE_DPAD_CENTER, 2_500)
        expect("Addons", step(KEYCODE_BACK, 2_500))
        expect("Home", step(KEYCODE_BACK, 1_000))
        assertFalse("trail: $trail", compose.activity.isFinishing)
    }

    /** Down from the last episode enters the cast on the first name, as Up from More like this does. */
    @Test fun theCastIsEnteredOnTheFirstName() {
        tv.start(TvShellDriver.standInCore(withEpisodes = true, seasons = 1, perSeason = 2,
            cast = listOf("Ada Lovelace", "Alan Turing", "Grace Hopper", "Katherine Johnson")))
        step(KEYCODE_DPAD_DOWN); step(KEYCODE_DPAD_DOWN); expect("Show 1", step(KEYCODE_DPAD_DOWN))
        step(KEYCODE_DPAD_CENTER, 2_500)
        var tries = 0
        while (!tv.focused().contains("Movies and series with") && tries++ < 10) step(KEYCODE_DPAD_DOWN, 600)
        expect("Movies and series with Ada Lovelace", tv.focused())
        step(KEYCODE_DPAD_DOWN, 600)
        expect("Movies and series with Ada Lovelace", step(KEYCODE_DPAD_UP, 600))
    }
}
