package app.kleer.player

import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.media3.ui.PlayerView
import app.kleer.core.*
import app.kleer.playback.*
import app.kleer.ui.KleerTheme
import kotlinx.coroutines.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Protect the actual video viewport, rather than just testing that controls exist. */
class PlayerLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun landscapeControlsDoNotConsumeVideoViewport() = withPlayer { view ->
        val density = compose.activity.resources.displayMetrics.density
        assertTrue("Video should retain the full 288dp available height", view.height >= 280 * density)
    }

    @Test fun visibleActiveVideoKeepsScreenAwake() = withPlayer { view ->
        assertTrue("Watching without touching the screen must not trigger idle sleep", view.keepScreenOn)
    }

    @Test fun failureRevealsHiddenControls() = withPlayer(interact = { _, engine ->
        compose.onNodeWithText("Hide controls").performClick()
        compose.onNodeWithContentDescription("Show controls").assertExists()
        compose.runOnIdle { engine.emit(EngineEvent.Failed(PlaybackFailure.SOURCE)) }
        compose.onNodeWithText("Hide controls").assertIsDisplayed()
        compose.onNodeWithContentDescription("Show controls").assertDoesNotExist()
    }) { view -> assertFalse(view.keepScreenOn) }

    @Test fun systemStopRevealsRecoveryAndReleasesScreenAwake() = withPlayer(interact = { controller, _ ->
        compose.onNodeWithText("Hide controls").performClick()
        compose.runOnIdle { controller.stop() }
        compose.onNodeWithText("Hide controls").assertIsDisplayed()
        compose.onNodeWithText("Playback stopped").assertIsDisplayed()
    }) { view -> assertFalse(view.keepScreenOn) }

    @Test fun endedCardReplacesScrubberAndBottomRowSoNothingOverlaps() = withPlayer(interact = { _, engine ->
        compose.runOnIdle { engine.emit(EngineEvent.Ended) }
        compose.waitForIdle()
        compose.onNodeWithText("Playback ended").assertIsDisplayed()
        compose.onNodeWithText("Replay from beginning").assertIsDisplayed()
        compose.onNodeWithContentDescription("Seek position").assertDoesNotExist()
        compose.onNodeWithText("Playback settings").assertDoesNotExist()
    }) { }

    @Test fun pausingFromOutsideThePlayerRevealsControls() = withPlayer(interact = { controller, engine ->
        compose.onNodeWithText("Hide controls").performClick()
        compose.runOnIdle { controller.pause(); engine.emit(EngineEvent.Paused) }
        compose.onNodeWithText("Hide controls").assertIsDisplayed()
        compose.onNodeWithText("Play").performScrollTo().assertIsDisplayed()
    }) { view -> assertFalse(view.keepScreenOn) }

    @Test fun expiredSleepTimerReleasesScreenAwakeOwnership() = withPlayer(interact = { controller, _ ->
        compose.runOnIdle { controller.sleepTimer.schedule(1) }
        compose.waitUntil(5_000) { controller.state.value.phase == PlaybackPhase.PAUSED }
    }) { view -> assertFalse(view.keepScreenOn) }

    @Test fun hiddenControlsCanBeRevealed() = withPlayer(interact = { _, _ ->
        compose.onNodeWithText("Hide controls").performClick()
        compose.onNodeWithContentDescription("Show controls").performClick()
        compose.onNodeWithText("Hide controls").assertIsDisplayed()
    }) { view -> assertTrue(view.keepScreenOn) }

    @Test fun pictureInPictureHasAnUnobstructedFullVideoViewport() = withPlayer(pictureInPicture = true, interact = { _, _ ->
        compose.onNodeWithText("Hide controls").assertDoesNotExist()
        compose.onNodeWithText("Pause").assertDoesNotExist()
        compose.onNodeWithText("Playback settings").assertDoesNotExist()
    }) { view ->
        assertTrue(view.keepScreenOn)
        assertTrue(view.height >= 280 * compose.activity.resources.displayMetrics.density)
    }

    private fun withPlayer(pictureInPicture: Boolean = false, interact: (PlaybackController, LayoutEngine) -> Unit = { _, _ -> }, check: (PlayerView) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var controller: PlaybackController
        val engine = LayoutEngine()
        compose.runOnUiThread {
            controller = PlaybackController(scope, { engine }, { CoreCommandResult.Success })
            controller.play(SelectedStream("movie", "layout-fixture", StreamDescriptor("fixture",
                buildJsonObject { put("url", "https://fixture.invalid/video") }), 0))
        }
        try {
            compose.setContent {
                KleerTheme(false) {
                    // Keep a short landscape viewport within the device's usable width.
                    Box(Modifier.fillMaxWidth().height(288.dp)) { PlayerScreen(controller, {}, pictureInPicture = pictureInPicture, autoLandscape = false) }
                }
            }
            compose.waitForIdle()
            interact(controller, engine)
            compose.runOnIdle {
                fun find(view: View): PlayerView? = when (view) {
                    is PlayerView -> view
                    is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { find(view.getChildAt(it)) }
                    else -> null
                }
                check(requireNotNull(find(compose.activity.window.decorView)))
            }
        } finally {
            compose.runOnUiThread { controller.stop(); scope.cancel() }
        }
    }

    private class LayoutEngine : PlaybackEngine {
        var emit: (EngineEvent) -> Unit = {}
        override val positionMs = 10_000L
        override val durationMs = 120_000L
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
            emit = listener
            listener(EngineEvent.Capabilities(true, Seekability.SEEKABLE))
            listener(EngineEvent.Playing)
        }
        override fun play() {}
        override fun pause() {}
        override fun seekTo(positionMs: Long) {}
        override fun selectAudio(trackId: String) {}
        override fun selectSubtitle(trackId: String?) {}
        override fun release() {}
    }
}
