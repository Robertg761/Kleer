package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performSemanticsAction
import app.kleer.features.FeatureRegistry
import app.kleer.features.FeatureStarter
import app.kleer.features.trailers.FakeTrailerEngine
import app.kleer.features.trailers.PlayerEvent
import app.kleer.features.trailers.TrailerEngines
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

/** Feature 10 by touch, with a stand-in for YouTube's player. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneTrailerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var core: app.kleer.core.CoreFacade? = null
    private val engine = FakeTrailerEngine()
    private val button = hasClickAction() and hasContentDescription("Play the trailer of", substring = true)

    @Before fun install() { FeatureRegistry.installForTests(null); FeatureStarter.resetForTests(); TrailerEngines.forTests = engine }
    @After fun tearDown() { core?.close(); TrailerEngines.forTests = null; FeatureStarter.resetForTests(); TvShellDriver.forgetSharedPlayer() }

    private fun settle(ms: Long) {
        var left = ms
        while (left > 0) { compose.mainClock.advanceTimeBy(minOf(50, left)); left -= 50; Thread.sleep(5); ShadowLooper.idleMainLooper() }
    }
    private fun showing(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    private fun tap(matcher: androidx.compose.ui.test.SemanticsMatcher) {
        compose.onAllNodes(matcher).onFirst().performSemanticsAction(SemanticsActions.OnClick); settle(1_500)
    }

    private fun openWar(trailers: List<String>) {
        val standIn = TvShellDriver.standInCore(trailers = trailers).also { core = it }
        compose.mainClock.autoAdvance = false
        compose.setContent { KleerTheme(false) { PhoneShell(standIn, null, {}) } }
        val poster = hasClickAction() and hasContentDescription("Choose an episode of War")
        var waited = 0
        while (compose.onAllNodes(poster).fetchSemanticsNodes().isEmpty() && waited++ < 60) settle(100)
        tap(poster); settle(1_000)
        tap(hasContentDescription("More actions for", substring = true))
    }

    @Test fun noTrailersNoButton() {
        openWar(emptyList())
        assertTrue(showing("The title's page"))
        assertTrue(compose.onAllNodes(button).fetchSemanticsNodes().isEmpty())
    }

    @Test fun aTapPlaysTheTrailerAndCloseReturns() {
        openWar(listOf("U1fu_sA7XhE"))
        assertEquals(1, compose.onAllNodes(button).fetchSemanticsNodes().size)
        tap(button)
        assertEquals(listOf("load U1fu_sA7XhE"), engine.last.calls)
        compose.runOnUiThread { engine.last.events(PlayerEvent.State(1)); engine.last.events(PlayerEvent.Time(5_000, 90_000)) }
        settle(500)
        assertTrue(showing("0:05 / 1:30"))
        tap(hasContentDescription("Pause"))
        assertEquals("pause", engine.last.calls.last())
        RatingsTestSetup.shot(compose, "phone-trailer-page", ::settle)
        tap(hasContentDescription("Close trailer"))
        assertTrue(engine.last.released)
        assertFalse(showing("Stand-in for YouTube's player"))
        assertTrue(showing("The title's page"))
    }
}
