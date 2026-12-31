package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import app.kleer.features.keys.KeyCheck
import app.kleer.features.keys.Service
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
import org.robolectric.shadows.ShadowLooper

/** Feature 9 on a phone: scores on a film's page only with a key, and the Service keys card's paste field. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneRatingsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var core: app.kleer.core.CoreFacade? = null
    private val setup = RatingsTestSetup()

    @Before fun install() = setup.install()
    @After fun tearDown() { core?.close(); setup.tearDown(); TvShellDriver.forgetSharedPlayer() }

    private fun settle(ms: Long) {
        var left = ms
        while (left > 0) { compose.mainClock.advanceTimeBy(minOf(50, left)); left -= 50; Thread.sleep(5); ShadowLooper.idleMainLooper() }
    }
    private fun tap(text: String) {
        compose.onAllNodes(hasText(text) or hasContentDescription(text)).onFirst().performSemanticsAction(SemanticsActions.OnClick); settle(1_500)
    }
    private fun showing(text: String, substring: Boolean = true) =
        compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()

    private fun start() {
        val standIn = TvShellDriver.standInCore().also { core = it }
        compose.mainClock.autoAdvance = false
        compose.setContent { KleerTheme(false) { PhoneShell(standIn, null, {}) } }
        settle(2_000)
    }

    private fun openFilm() {
        start()
        // War, first in Continue watching: the first poster a phone's Home shows (Film 1 sits further down).
        val poster = hasClickAction() and hasContentDescription("Choose an episode of War")
        var waited = 0
        while (compose.onAllNodes(poster).fetchSemanticsNodes().isEmpty() && waited++ < 60) settle(100)
        compose.onAllNodes(poster).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        settle(2_500)
    }

    @Test fun withoutAKeyThereAreNoScores() {
        openFilm()
        assertTrue(showing("The title's page"))
        assertFalse(showing("Rotten Tomatoes"))
        assertTrue(compose.onAllNodes(hasContentDescription("Rotten Tomatoes", substring = true)).fetchSemanticsNodes().isEmpty())
        assertTrue(setup.asked.isEmpty())
    }

    @Test fun withAKeyTheScoresShow() {
        setup.setKey()
        openFilm()
        // The line speaks its scores in words (its semantics are cleared and set), so it is found by what it says.
        assertTrue(compose.onAllNodes(hasContentDescription("Rotten Tomatoes critics 97 percent", substring = true)).fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodes(hasContentDescription("Metacritic 87", substring = true)).fetchSemanticsNodes().isNotEmpty())
        RatingsTestSetup.shot(compose, "phone-title-ratings", ::settle)
    }

    @Test fun aKeyIsPastedSavedAndShownByItsLastFour() {
        start()
        tap("Settings")
        compose.onNode(hasScrollToKeyAction()).performScrollToKey("feature:service-keys")
        settle(500)
        assertTrue(showing("SERVICE KEYS", substring = false))
        tap("MDBList key")
        assertFalse("No phone hand-off on a phone", showing("Send from phone"))
        compose.onAllNodes(androidx.compose.ui.test.hasSetTextAction()).onFirst().performTextInput("pasted-key-9876")
        settle(300)
        tap("Save key")
        settle(1_500)
        assertTrue(showing("Key saved."))
        assertTrue(showing("Set, ends in …9876"))
        assertFalse("Never shown in full", showing("pasted-key-9876"))
        val state = setup.keys.state(Service.MdbList).value!!
        assertEquals(KeyCheck.Accepted, state.check)
        RatingsTestSetup.shot(compose, "phone-service-keys", ::settle)
    }
}
