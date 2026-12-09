package app.kleer.ui

import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** GitHub issues #34-#80 (filed from the app-wide review), driven on the television shell with the remote. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvIssueFixesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val tv = TvShellDriver(compose)
    @After fun closeCore() = tv.close()

    private val trail = mutableListOf<String>()
    private fun step(key: Int, wait: Long = 800): String { tv.press(key, wait); return tv.focused().also { trail += "${keyName(key)} -> $it" } }
    private fun keyName(key: Int) = when (key) { KEYCODE_DPAD_UP -> "Up"; KEYCODE_DPAD_DOWN -> "Down"; KEYCODE_DPAD_LEFT -> "Left"
        KEYCODE_DPAD_RIGHT -> "Right"; KEYCODE_DPAD_CENTER -> "OK"; KEYCODE_BACK -> "Back"; else -> "$key" }
    private fun expect(expected: String, actual: String) = assertEquals("trail: ${trail.joinToString(" ; ")}", expected, actual)

    /** #36: Back from the catalog a Home "See all" card opened lands on that card, not the first card on Home. */
    @Test fun backFromSeeAllReturnsToTheSeeAllCard() {
        tv.start()
        step(KEYCODE_DPAD_DOWN); expect("Film 1", step(KEYCODE_DPAD_DOWN))
        repeat(20) { tv.press(KEYCODE_DPAD_RIGHT, 120) }
        tv.settle(600)
        val card = tv.focused()
        assertTrue("on $card", card.startsWith("Explore "))
        step(KEYCODE_DPAD_CENTER, 3_000)
        step(KEYCODE_BACK, 3_000)
        expect(card, tv.focused())
    }

    /** #39: Home's "Manage addons" (no catalogs installed), then Back: focus returns to that button. */
    @Test fun backFromAddonsReturnsToHomesManageAddons() {
        tv.start(TvShellDriver.standInCore(noCatalogs = true), initialFocus = null)
        var tries = 0
        while (tv.focused() != "Manage addons" && tries++ < 6) step(KEYCODE_DPAD_DOWN, 500)
        expect("Manage addons", tv.focused())
        step(KEYCODE_DPAD_CENTER, 2_500)
        step(KEYCODE_BACK, 2_500)
        expect("Manage addons", tv.focused())
    }

    /** #39 and #62: an empty source list offers Try again and Add a source addon, and Back from Addons returns there. */
    @Test fun emptySourcesOfferTheWayOnAndBackFromAddonsReturnsToIt() {
        tv.start(TvShellDriver.standInCore(noSources = true))
        step(KEYCODE_DPAD_DOWN); expect("Film 1", step(KEYCODE_DPAD_DOWN))
        step(KEYCODE_DPAD_CENTER, 2_500)
        step(KEYCODE_DPAD_CENTER, 4_000)
        expect("Try finding sources for The title's page again", tv.awaitFocusWhere { it.startsWith("Try finding") })
        expect("Add a source addon", step(KEYCODE_DPAD_RIGHT))
        step(KEYCODE_DPAD_CENTER, 2_500)
        step(KEYCODE_BACK, 4_000)
        expect("Add a source addon", tv.focused())
    }

    /** #42: Up from the first Continue watching card in Library goes to the selected chip. */
    @Test fun upIntoLibraryChipsLandsOnTheSelectedOne() {
        tv.start()
        step(KEYCODE_DPAD_LEFT)
        repeat(2) { step(KEYCODE_DPAD_DOWN, 500) }
        expect("All", step(KEYCODE_DPAD_CENTER, 2_000))
        step(KEYCODE_DPAD_RIGHT); val chip = step(KEYCODE_DPAD_RIGHT)
        step(KEYCODE_DPAD_CENTER, 1_200)
        val card = step(KEYCODE_DPAD_DOWN)
        assertTrue("trail: $trail", card != chip)
        expect(chip, step(KEYCODE_DPAD_UP))
    }

    /** #42: Up from a first-row search result goes to the selected chip, not "All". */
    @Test fun upFromASearchResultLandsOnTheSelectedChip() {
        tv.start()
        step(KEYCODE_DPAD_LEFT)
        expect("Search", step(KEYCODE_DPAD_DOWN, 500))
        expect("Search movies and series", step(KEYCODE_DPAD_CENTER, 2_000))
        step(KEYCODE_DPAD_CENTER, 500)
        compose.onNode(androidx.compose.ui.test.hasTestTag("search-field")).performTextInputSafe("star")
        tv.settle(2_500)
        trail += "searched -> ${tv.focused()}"
        expect("All", step(KEYCODE_DPAD_UP))
        val chip = step(KEYCODE_DPAD_RIGHT, 500)
        step(KEYCODE_DPAD_CENTER, 1_200)
        val result = step(KEYCODE_DPAD_DOWN, 600)
        assertTrue("trail: $trail", result != chip && result != "All")
        step(KEYCODE_DPAD_RIGHT, 500)
        expect(chip, step(KEYCODE_DPAD_UP, 600))
    }

    /** #73: OK held on a Home Continue watching card opens its actions, as in Library, not the title page. */
    @Test fun heldOkOnAContinueWatchingCardOpensItsActions() {
        tv.start()
        val card = step(KEYCODE_DPAD_DOWN)
        assertTrue("trail: $trail", card.startsWith("Resume "))
        tv.hold(KEYCODE_DPAD_CENTER)
        compose.onNode(androidx.compose.ui.test.hasText("Remove from Continue Watching")).assertExists()
        compose.onNode(androidx.compose.ui.test.hasText("Mark watched")).assertExists()
        compose.onNode(androidx.compose.ui.test.hasText("The title's page")).assertDoesNotExist()
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteraction.performTextInputSafe(text: String) {
        performTextInput(text)
        performImeAction()
    }
}
