package app.kleer.ui

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.kleer.core.CoreFacade
import app.kleer.core.SafeDiagnostics
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.lang.reflect.Proxy

/**
 * The television shell with a stand-in core, driven with the remote's keys: where focus is when Home comes back
 * from a title's page.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class TvHomeFocusTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun homeOpensOnTheBillboard() = withShell {
        assertEquals("More info about Film 1", focused())
    }

    @Test fun aShelfCardFarDownTheListTakesFocusBack() = withShell {
        repeat(4) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        repeat(3) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        assertEquals("Premiere 4", focused())
        press(KeyEvent.KEYCODE_DPAD_CENTER); awaitFocus("Play The title's page")
        press(KeyEvent.KEYCODE_BACK)
        assertEquals("Premiere 4", focused())
        settle(2_500)
        assertEquals("Premiere 4", focused())
        // And from there the remote moves it as usual.
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("Premiere 5", focused())
        settle(2_500)
        assertEquals("Premiere 5", focused())
    }

    @Test fun aContinueWatchingCardOpenedWithMenuTakesFocusBack() = withShell {
        press(KeyEvent.KEYCODE_DPAD_DOWN); press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("Resume Dexter", focused())
        // Menu opens the card's actions (issue #73); their Details row opens the title page.
        press(KeyEvent.KEYCODE_MENU)
        compose.onNode(hasContentDescription("View details for Dexter") and hasClickAction()).performClick()
        awaitFocus("Resume The title's page")
        press(KeyEvent.KEYCODE_BACK)
        assertEquals("Resume Dexter", focused())
        settle(2_500)
        assertEquals("Resume Dexter", focused())
    }

    @Test fun infoAndHeldOkReachEpisodesWithoutChangingCardTraversalOrResuming() {
        val core = TvShellDriver.standInCore(withEpisodes = true, noSources = true)
        withShell(core) {
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            assertEquals("Resume Dexter", focused())
            compose.onNodeWithContentDescription("Choose an episode of Dexter").assertIsDisplayed().assertHasClickAction().assertIsNotFocused()
            compose.onNodeWithContentDescription("Choose an episode of Interstellar").assertDoesNotExist()
            RatingsTestSetup.shot(compose, "home-continue-tv", ::settle)
            press(KeyEvent.KEYCODE_INFO)
            awaitFocus("Play The title's page, S1 · E1 · Chapter 1.1")
            RatingsTestSetup.shot(compose, "choose-episode-tv", ::settle)
            assertEquals("w2", core.state.value.selectedMetaId)
            assertNull(core.state.value.selectedVideoId)
            press(KeyEvent.KEYCODE_BACK)
            awaitFocus("Resume Dexter")
            press(KeyEvent.KEYCODE_DPAD_LEFT)
            assertEquals("Resume War", focused())
            tv.hold(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.onNodeWithContentDescription("View details for War").assertHasClickAction()
            compose.onNodeWithText("Choose an episode").performClick()
            awaitFocus("Play The title's page, S1 · E1 · Chapter 1.1")
            assertEquals("w1", core.state.value.selectedMetaId)
            assertNull(core.state.value.selectedVideoId)
            press(KeyEvent.KEYCODE_BACK)
            awaitFocus("Resume War")
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            settle(1_000)
            assertEquals("w1:1:4", core.state.value.selectedVideoId)
        }
    }

    @Test fun theBillboardComesBackOnTheSameTitleAndButton() = withShell {
        // A focused card puts its title on the billboard; Up reaches that title's actions.
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals("Resume War", focused())
        settle(600)
        press(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNode(hasText("Resume") and hasClickAction()).assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("Details", focused())
        press(KeyEvent.KEYCODE_DPAD_CENTER); awaitFocus("Resume The title's page")
        press(KeyEvent.KEYCODE_BACK)
        // Not the "Details" of whichever title the billboard's rotation is on.
        assertEquals("Details", focused())
        compose.onNode(hasText("Resume") and hasClickAction()).assertIsDisplayed()
        compose.onNodeWithContentDescription("More info about Film 1").assertDoesNotExist()
        settle(2_500)
        assertEquals("Details", focused())
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals("Resume War", focused())
        compose.onNode(hasText("Resume") and hasClickAction()).assertIsFocused()
    }

    @Test fun downFromTheBillboardGoesToTheCardWhoseTitleItShows() = withShell {
        // On its own rotation the billboard belongs to no card: Down goes to the row below as it always did.
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals("Resume War", focused())
        for ((steps, card) in listOf(1 to "Resume Dexter", 2 to "Resume Dune")) {
            repeat(steps) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
            assertEquals(card, focused())
            settle(600)
            press(KeyEvent.KEYCODE_DPAD_UP)
            assertTrue(focused(), focused() == "Details" || focused().startsWith("Save ") || focused().startsWith("Remove ") || focused().startsWith("Resume ") && focused() != card)
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            assertEquals(card, focused())
            // From either of the billboard's buttons.
            press(KeyEvent.KEYCODE_DPAD_UP)
            val first = focused()
            press(if (first.startsWith("Resume ")) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT)
            assertNotEquals(first, focused())
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            assertEquals(card, focused())
        }
    }

    @Test fun rightFromTheRailGoesBackToTheCardThatWasLeft() = withShell {
        repeat(3) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        assertEquals("Show 1", focused())
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals("Home", focused())
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("Show 1", focused())
        // Back on Home opens the rail, and from there the way back is the same.
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("Show 2", focused())
        press(KeyEvent.KEYCODE_BACK)
        assertEquals("Home", focused())
        settle(2_500)
        assertEquals("Home", focused())
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("Show 2", focused())
    }

    private val tv = TvShellDriver(compose)
    private fun focused() = tv.focused()
    private fun awaitFocus(expected: String) = tv.awaitFocus(expected)
    private fun settle(ms: Long) = tv.settle(ms)
    private fun press(key: Int) = tv.press(key)
    private fun withShell(core: CoreFacade = TvShellDriver.standInCore(), test: () -> Unit) {
        try { tv.start(core); test() } finally { tv.close() }
    }
}
