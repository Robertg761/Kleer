package app.kleer.ui

import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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

/** Feature 10 with a remote, with a stand-in for YouTube's player: the Trailer button, the page's keys, a refused embed, Back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvTrailerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val tv = TvShellDriver(compose)
    private val engine = FakeTrailerEngine()
    private val first = "U1fu_sA7XhE"; private val second = "dQw4w9WgXcQ"

    @Before fun install() {
        FeatureRegistry.installForTests(null); FeatureStarter.resetForTests()
        TrailerEngines.forTests = engine; TrailerEngines.disabledForTests = false
    }
    @After fun tearDown() {
        tv.close(); TrailerEngines.forTests = null; TrailerEngines.disabledForTests = false; FeatureStarter.resetForTests()
    }

    private fun showing(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    private fun send(event: PlayerEvent) { compose.runOnUiThread { engine.last.events(event) }; tv.settle(400) }

    private fun openFilm(trailers: List<String>) {
        tv.start(TvShellDriver.standInCore(trailers = trailers))
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        tv.awaitFocus("Play The title's page")
    }

    /** Every stop of the action row, from Play to the right, until it stops moving. */
    private fun actionRow(): List<String> {
        val stops = mutableListOf(tv.focused())
        repeat(8) { tv.press(KEYCODE_DPAD_RIGHT); if (tv.focused() == stops.last()) return stops; stops += tv.focused() }
        return stops
    }

    @Test fun withoutTrailersTheRowIsAsBefore() {
        openFilm(emptyList())
        val row = actionRow()
        assertFalse(row.toString(), row.any { "trailer" in it.lowercase() })
        assertTrue(engine.players.isEmpty())
    }

    @Test fun withoutAWebViewThereIsNoButton() {
        TrailerEngines.forTests = null; TrailerEngines.disabledForTests = true
        openFilm(listOf(first))
        assertFalse(actionRow().any { "trailer" in it.lowercase() })
    }

    @Test fun theTrailerPlaysPausesSkipsARefusedEmbedAndBackReturnsToTheButton() {
        openFilm(listOf(first, second))
        val row = actionRow()
        // One module button and no resume: Trailer is the row's last stop.
        assertEquals("Play the trailer of The title's page", row.last())
        tv.press(KEYCODE_DPAD_CENTER, 1_500)
        tv.awaitFocusWhere { it.startsWith("Trailer of") }
        assertEquals(listOf("load $first"), engine.last.calls)
        // The first is refused (not embeddable): the next one is tried by itself.
        send(PlayerEvent.Error(150))
        assertEquals(listOf("load $first", "load $second"), engine.last.calls)
        send(PlayerEvent.State(1)); send(PlayerEvent.Time(30_000, 150_000))
        assertTrue(showing("0:30 / 2:30"))
        RatingsTestSetup.shot(compose, "tv-trailer-page", tv::settle)
        tv.press(KEYCODE_DPAD_CENTER)
        tv.press(KEYCODE_DPAD_CENTER)
        tv.press(KEYCODE_DPAD_RIGHT)
        assertEquals(listOf("pause", "play", "seek 40000"), engine.last.calls.drop(2))
        tv.press(KEYCODE_BACK, 1_500)
        tv.awaitFocus("Play the trailer of The title's page", 300)
        assertTrue(engine.last.released)
    }

    @Test fun whenNoTrailerCanPlayThePageClosesWithAMessage() {
        openFilm(listOf(first))
        actionRow()
        tv.press(KEYCODE_DPAD_CENTER, 1_500)
        tv.awaitFocusWhere { it.startsWith("Trailer of") }
        send(PlayerEvent.Error(101))
        tv.settle(1_000)
        assertTrue(showing("This trailer can't be played here"))
        tv.awaitFocus("Play the trailer of The title's page", 300)
        assertTrue(engine.last.released)
    }

    @Test fun theButtonOnTheTitlePage() {
        openFilm(listOf(first))
        actionRow()
        RatingsTestSetup.shot(compose, "tv-title-trailer-button", tv::settle)
        assertEquals("Play the trailer of The title's page", tv.focused())
    }
}
