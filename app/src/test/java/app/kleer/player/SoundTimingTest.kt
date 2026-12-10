package app.kleer.player

import android.graphics.Bitmap
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.kleer.core.*
import app.kleer.playback.*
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
import java.io.File

class SoundDelayLabelTest {
    @Test fun labelsReadLikeTheSubtitleTiming() {
        assertEquals("In sync", soundDelayLabel(0))
        assertEquals("0.05s later", soundDelayLabel(50))
        assertEquals("0.25s earlier", soundDelayLabel(-250))
        assertEquals("2.00s later", soundDelayLabel(MAX_SOUND_DELAY_MS))
    }
}

/** The engine side of the sound timing control in the rendered player tests. */
internal class SoundTimingEngine(private val passthrough: Boolean = false) : PlaybackEngine {
    var emit: (EngineEvent) -> Unit = {}
    val sound = mutableListOf<Long>()
    override val durationMs = 52 * 60_000L
    override var positionMs = 17 * 60_000L
    override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
        emit = listener
        listener(EngineEvent.Capabilities(!passthrough, Seekability.SEEKABLE, bitstreamAudio = passthrough))
        listener(EngineEvent.Playing)
        listener(EngineEvent.Tracks(listOf(PlaybackTrack("a1", "English · 5.1", true, "en")), emptyList()))
    }
    override fun play() { emit(EngineEvent.Playing) }
    override fun pause() { emit(EngineEvent.Paused) }
    override fun seekTo(positionMs: Long) { this.positionMs = positionMs }
    override fun selectAudio(trackId: String) {}
    override fun selectSubtitle(trackId: String?) {}
    override fun setSoundDelay(delayMs: Long) { sound += delayMs }
    override fun release() {}
}

private fun saveShot(compose: androidx.compose.ui.test.junit4.AndroidComposeTestRule<*, ComponentActivity>, name: String) {
    val dir = System.getProperty("kleer.shots") ?: return
    compose.waitForIdle()
    val window = compose.activity.window
    val bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
    var result = -1
    compose.runOnUiThread {
        android.view.PixelCopy.request(window, bitmap, { result = it }, android.os.Handler(android.os.Looper.getMainLooper()))
    }
    compose.waitUntil(5_000) { result != -1 }
    File(dir).mkdirs()
    File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
}

/** Sound timing on a television: reached from Audio & subtitles and worked with the remote's keys. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class SoundTimingTvTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun press(key: Int) {
        val at = android.os.SystemClock.uptimeMillis()
        compose.runOnIdle {
            compose.activity.dispatchKeyEvent(KeyEvent(at, at, KeyEvent.ACTION_DOWN, key, 0))
            compose.activity.dispatchKeyEvent(KeyEvent(at, at, KeyEvent.ACTION_UP, key, 0))
        }
        compose.waitForIdle()
    }

    private fun focused() = compose.onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull()?.let { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
            ?: node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()
    }

    @Test fun theRemoteMovesTheSoundAndResetsIt() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val engine = SoundTimingEngine()
        lateinit var controller: PlaybackController
        compose.runOnUiThread {
            controller = PlaybackController(scope, { engine }, { CoreCommandResult.Success })
            controller.play(SelectedStream("movie", "tt-fixture", StreamDescriptor("fixture",
                buildJsonObject { put("url", "https://fixture.invalid/video") }), 0, "tt-fixture"))
        }
        try {
            lateinit var inputMode: InputModeManager
            compose.setContent {
                inputMode = LocalInputModeManager.current
                KleerTheme(true) {
                    PlayerScreen(controller, {}, television = true, stripOnStart = true, title = "A Film", autoLandscape = false)
                }
            }
            compose.runOnIdle { assertTrue(inputMode.requestInputMode(InputMode.Keyboard)) }
            compose.waitUntil(5_000) { inputMode.inputMode == InputMode.Keyboard }
            compose.waitForIdle()
            // Up from the timeline to Audio & subtitles, and open it.
            press(KeyEvent.KEYCODE_DPAD_UP)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.onNodeWithText("Use system audio language").assertIsDisplayed()
            var steps = 0
            while (focused()?.startsWith(SOUND_TIMING) != true && steps++ < 12) press(KeyEvent.KEYCODE_DPAD_DOWN)
            assertEquals("$SOUND_TIMING · In sync", focused())
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            // The strip over the picture, with Sound earlier ready.
            compose.waitUntil(5_000) { focused() == "Sound earlier" }
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.onNodeWithText("$SOUND_TIMING · 0.05s earlier").assertIsDisplayed()
            assertEquals(-50L, engine.sound.last())
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            assertEquals("Sound later", focused())
            repeat(3) { press(KeyEvent.KEYCODE_DPAD_CENTER) }
            compose.onNodeWithText("$SOUND_TIMING · 0.10s later").assertIsDisplayed()
            assertEquals(100L, controller.state.value.soundDelayMs)
            saveShot(compose, "tv-sound-timing")
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            assertEquals("Reset timing", focused())
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.onNodeWithText("$SOUND_TIMING · In sync").assertIsDisplayed()
            assertEquals(0L, engine.sound.last())
            // Back leaves the strip for the controls (the same way out as the subtitle timing strip).
            press(KeyEvent.KEYCODE_BACK)
            compose.waitUntil(5_000) { focused() == "Seek position" }
            compose.onNodeWithText("Sound earlier").assertDoesNotExist()
        } finally {
            compose.runOnUiThread { controller.stop(); scope.cancel() }
        }
    }
}

/** With the sound passed through undecoded the strip explains why, and only Done can be pressed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class SoundTimingPassthroughTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun theButtonsAreOffAndDoneHasTheFocus() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val engine = SoundTimingEngine(passthrough = true)
        lateinit var controller: PlaybackController
        compose.runOnUiThread {
            controller = PlaybackController(scope, { engine }, { CoreCommandResult.Success })
            controller.play(SelectedStream("movie", "tt-fixture", StreamDescriptor("fixture",
                buildJsonObject { put("url", "https://fixture.invalid/video") }), 0, "tt-fixture"))
        }
        try {
            lateinit var inputMode: InputModeManager
            compose.setContent {
                inputMode = LocalInputModeManager.current
                KleerTheme(true) { SoundTimingStrip(controller, controller.state.collectAsState().value, 24.dp, {}) }
            }
            compose.runOnIdle { assertTrue(inputMode.requestInputMode(InputMode.Keyboard)) }
            compose.waitUntil(5_000) { inputMode.inputMode == InputMode.Keyboard }
            compose.waitForIdle()
            assertTrue(controller.state.value.soundPassthrough)
            compose.onNodeWithText("Sound earlier").assertIsNotEnabled()
            compose.onNodeWithText("Sound later").assertIsNotEnabled()
            compose.onNodeWithText("Reset timing").assertIsNotEnabled()
            compose.onNodeWithText("Done").assertIsFocused()
            compose.onNodeWithText("This sound goes to the TV or receiver undecoded, so its timing can't be moved here.")
                .assertIsDisplayed()
            assertTrue("nothing reached the engine but the start value", engine.sound.all { it == 0L })
        } finally {
            compose.runOnUiThread { controller.stop(); scope.cancel() }
        }
    }
}

/** Sound timing on a phone held sideways: the same strip, worked by touch. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w852dp-h393dp-land-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SoundTimingPhoneTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun tapsMoveTheSoundAndResetIt() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val engine = SoundTimingEngine()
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
            compose.onNodeWithText("Audio & subtitles").performClick()
            compose.onNode(hasText("$SOUND_TIMING · In sync") and hasClickAction()).performScrollTo().performClick()
            compose.onNodeWithText("Sound later").assertIsDisplayed().performClick()
            compose.onNodeWithText("Sound later").performClick()
            compose.onNodeWithText("$SOUND_TIMING · 0.10s later").assertIsDisplayed()
            assertEquals(100L, engine.sound.last())
            compose.onNodeWithText("Sound earlier").performClick()
            compose.onNodeWithText("$SOUND_TIMING · 0.05s later").assertIsDisplayed()
            saveShot(compose, "phone-sound-timing")
            compose.onNodeWithText("Reset timing").performClick()
            compose.onNodeWithText("$SOUND_TIMING · In sync").assertIsDisplayed()
            compose.onNodeWithText("Reset timing").assertIsNotEnabled()
            compose.onNodeWithText("Done").performClick()
            compose.onNodeWithText("Sound later").assertDoesNotExist()
            assertEquals(0L, controller.state.value.soundDelayMs)
        } finally {
            compose.runOnUiThread { controller.stop(); scope.cancel() }
        }
    }
}
