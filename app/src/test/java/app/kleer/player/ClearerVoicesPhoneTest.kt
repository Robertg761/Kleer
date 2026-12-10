package app.kleer.player

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.kleer.core.*
import app.kleer.playback.*
import app.kleer.ui.CLEARER_VOICES
import app.kleer.ui.CLEARER_VOICES_ON
import app.kleer.ui.CLEARER_VOICES_STEREO
import app.kleer.ui.ClearerVoicesSettingRow
import app.kleer.ui.KleerTheme
import kotlinx.coroutines.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Records the options the controller hands the engine, and how often the video was started. */
private class VoicesEngine(private val inner: SoundTimingEngine = SoundTimingEngine()) : PlaybackEngine by inner {
    var prepares = 0
    val applied = mutableListOf<PlaybackOptions>()
    override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
        prepares++
        applied += request.options
        inner.prepare(request, listener)
    }
    override fun applyOptions(options: PlaybackOptions) { applied += options }
}

/** Clearer voices in the player's Audio & subtitles panel and in Settings > Playback, worked by touch on a phone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w852dp-h393dp-land-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ClearerVoicesPhoneTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun thePlayerSwitchesItDuringPlaybackWithoutStartingTheVideoAgain() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val engine = VoicesEngine()
        lateinit var controller: PlaybackController
        compose.runOnUiThread {
            controller = PlaybackController(scope, { engine }, { CoreCommandResult.Success })
            controller.play(SelectedStream("movie", "tt-fixture", StreamDescriptor("fixture",
                buildJsonObject { put("url", "https://fixture.invalid/video") }), 0, "tt-fixture"))
        }
        try {
            compose.setContent {
                KleerTheme(false) { PlayerScreen(controller, {}, television = false, title = "A Film", autoLandscape = false) }
            }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(700)
            assertFalse(controller.state.value.preferences.options.clearerVoices)
            compose.onNodeWithText("Audio & subtitles").performClick()
            compose.onNode(hasText(CLEARER_VOICES) and hasClickAction()).performScrollTo().performClick()
            compose.waitForIdle()
            assertTrue(controller.state.value.preferences.options.clearerVoices)
            assertTrue(engine.applied.last().clearerVoices)
            compose.onNodeWithText("$CLEARER_VOICES_ON. $CLEARER_VOICES_STEREO").assertExists()
            compose.onNode(hasText(CLEARER_VOICES) and hasClickAction()).performScrollTo().performClick()
            compose.waitForIdle()
            assertFalse(controller.state.value.preferences.options.clearerVoices)
            assertFalse(engine.applied.last().clearerVoices)
            assertEquals("switching never starts the video again", 1, engine.prepares)
        } finally {
            compose.runOnUiThread { controller.stop(); scope.cancel() }
        }
    }

    @Test fun theSettingsRowIsOffByDefaultAndSwitches() {
        var on by mutableStateOf(false)
        compose.setContent { KleerTheme(false) { ClearerVoicesSettingRow(on) { on = !on } } }
        compose.onNodeWithText(CLEARER_VOICES).assertIsDisplayed()
        compose.onNodeWithText("Off · $CLEARER_VOICES_STEREO").assertIsDisplayed()
        compose.onNode(hasText(CLEARER_VOICES) and hasClickAction()).performClick()
        compose.waitForIdle()
        assertTrue(on)
        compose.onNodeWithText("$CLEARER_VOICES_ON. $CLEARER_VOICES_STEREO").assertIsDisplayed()
    }
}
