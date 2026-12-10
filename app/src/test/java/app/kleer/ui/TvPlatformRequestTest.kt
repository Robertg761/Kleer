package app.kleer.ui

import android.view.KeyEvent.KEYCODE_BACK
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import app.kleer.platform.PlatformInbox
import app.kleer.platform.PlatformRequest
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

/** The TV's own search and the remote's microphone reaching Kleer: a chosen title, "search for X", "play X". */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvPlatformRequestTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val tv = TvShellDriver(compose)
    private val dispatched = mutableListOf<String>()
    @Before fun clearInbox() { PlatformInbox.pending.value?.let(PlatformInbox::consume) }
    @After fun closeCore() { tv.close(); closeLater?.close(); TvShellDriver.forgetSharedPlayer(); clearInbox() }

    private fun core() = TvShellDriver.standInCore(dispatched = dispatched)

    /** Whether the stand-in core was asked for [id]'s page. */
    private fun opened(id: String) = synchronized(dispatched) { dispatched.any { it.startsWith("MetaDetails") && "\"Load\"" in it && "\"$id\"" in it } }

    private fun awaitOpened(id: String) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!opened(id) && System.currentTimeMillis() < deadline) tv.settle(100)
        assertTrue("$id was never opened", opened(id))
    }

    private fun fieldText() = compose.onNodeWithTag("search-field").fetchSemanticsNode().config
        .getOrNull(SemanticsProperties.EditableText)?.text

    /** A title page has just opened, with the remote on its Play button, as after OK on one of Home's cards. */
    private fun awaitTitlePage() = tv.awaitFocus("Play The title's page")

    /**
     * Kleer just started for [request]: the shell's first frame is out and Home is still placing its first focus.
     * A TV is never in touch mode, so the window leaves it before the request is read (Robolectric's starts in it).
     */
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun coldStart(request: PlatformRequest) {
        val core = core()
        compose.mainClock.autoAdvance = false
        lateinit var inputMode: androidx.compose.ui.input.InputModeManager
        compose.setContent {
            inputMode = androidx.compose.ui.platform.LocalInputModeManager.current
            KleerTheme(true) { TvShell(core, null, {}) }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnUiThread { assertTrue(inputMode.requestInputMode(androidx.compose.ui.input.InputMode.Keyboard)) }
        PlatformInbox.post(request)
        closeLater = core
    }
    private var closeLater: app.kleer.core.CoreFacade? = null

    @Test fun aResultChosenInTheTvsSearchOpensItsPageFromAColdStart() {
        coldStart(PlatformRequest.OpenTitle("movie", "top-movie-2"))
        awaitOpened("top-movie-2")
        awaitTitlePage()
        assertEquals(null, PlatformInbox.pending.value)
        // Back as from the Continue watching row: Home, and the app stays open.
        tv.press(KEYCODE_BACK, 2_500)
        tv.awaitFocusWhere { !it.startsWith("Play") && it != "Back" && it != "(nothing)" }
        assertFalse(compose.activity.isFinishing)
    }

    @Test fun aResultChosenWhileKleerIsRunningOpensItsPage() {
        tv.start(core())
        PlatformInbox.post(PlatformRequest.OpenTitle("movie", "top-movie-0"))
        awaitOpened("top-movie-0")
        awaitTitlePage()
        tv.press(KEYCODE_BACK, 2_500)
        tv.awaitFocusWhere { !it.startsWith("Play") && it != "Back" && it != "(nothing)" }
        assertFalse(compose.activity.isFinishing)
    }

    @Test fun searchForXLandsOnSearchWithTheResultsAndFocusOnTheFirst() {
        tv.start(core())
        PlatformInbox.post(PlatformRequest.Search("Dune"))
        tv.awaitFocus("Dune 1")
        assertEquals("Dune", fieldText())
        // Back from the results goes to Search on the rail, as from any search.
        tv.press(KEYCODE_BACK, 1_000)
        assertEquals("Search", tv.focused())
    }

    @Test fun searchForXFromAColdStart() {
        coldStart(PlatformRequest.Search("Dune"))
        tv.awaitFocus("Dune 1")
        assertEquals("Dune", fieldText())
    }

    @Test fun playXOpensTheTitleXNamesAndBackShowsTheOtherResults() {
        tv.start(core())
        PlatformInbox.post(PlatformRequest.PlayBest(TvShellDriver.EXACT))
        // The exact title, second in the answer, not the first result.
        awaitOpened("found-movie-1")
        assertFalse(opened("found-movie-0"))
        awaitTitlePage()
        // Nothing started playing by itself: a moment later the page is still there with its Play button.
        tv.settle(2_000)
        assertTrue(compose.onAllNodes(androidx.compose.ui.test.hasContentDescription("Play The title's page")).fetchSemanticsNodes().isNotEmpty())
        tv.press(KEYCODE_BACK, 2_500)
        tv.awaitFocusWhere { it.contains(TvShellDriver.EXACT) }
        assertEquals(TvShellDriver.EXACT, fieldText())
    }

    @Test fun playXFromAColdStartOpensTheTitleOnPlay() {
        coldStart(PlatformRequest.PlayBest(TvShellDriver.EXACT))
        awaitOpened("found-movie-1")
        awaitTitlePage()
    }

    @Test fun aChosenTitleInProgressOpensOnResume() {
        tv.start(core())
        // Interstellar, twenty minutes in.
        PlatformInbox.post(PlatformRequest.OpenTitle("movie", "w3"))
        awaitOpened("w3")
        tv.awaitFocus("Resume The title's page")
    }

    @Test fun playXWithNoTitleOfThatNameStaysOnTheResults() {
        tv.start(core())
        PlatformInbox.post(PlatformRequest.PlayBest("Dune"))
        tv.awaitFocus("Dune 1", settleAfter = 2_000)
        assertFalse(synchronized(dispatched) { dispatched.any { it.startsWith("MetaDetails") && "\"Load\"" in it } })
        assertEquals("Dune", fieldText())
    }
}
