package app.kleer.player

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import android.graphics.Bitmap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.kleer.core.*
import app.kleer.playback.*
import app.kleer.ui.KleerTheme
import java.util.concurrent.TimeUnit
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
import org.robolectric.shadows.ShadowLooper

class ChapterLabelsTest {
    private val chapters = listOf(Chapter(0, "Opening"), Chapter(600_000, null), Chapter(1_800_000, "Final act"))

    @Test fun namesCurrentChapterAndBubble() {
        assertEquals("Chapter 2", chapterTitle(chapters, 1))
        assertEquals(0, currentChapterIndex(chapters, 0))
        assertEquals(1, currentChapterIndex(chapters, 600_000))
        assertEquals(1, currentChapterIndex(chapters, 1_799_999))
        assertEquals(2, currentChapterIndex(chapters, 9_000_000))
        assertEquals("12:00 · Chapter 2", seekBubbleText(chapters, 720_000))
        assertEquals("without chapters the bubble is the time alone", "12:00", seekBubbleText(emptyList(), 720_000))
    }

    @Test fun marksSkipTheFirstChapterAndNeedADuration() {
        assertArrayEquals(floatArrayOf(.2f, .6f), chapterMarks(chapters, 3_000_000), 1e-6f)
        assertEquals(0, chapterMarks(chapters, null).size)
        assertEquals(0, chapterMarks(emptyList(), 3_000_000).size)
    }
}

/** The engine side of the chapter tests: a film 52 minutes long, at 17 minutes, with or without chapters. */
internal class ChapterEngine(private val chapters: List<Chapter>) : PlaybackEngine {
    var emit: (EngineEvent) -> Unit = {}
    val seeks = mutableListOf<Long>()
    override val durationMs = 52 * 60_000L
    override var positionMs = 17 * 60_000L
    override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
        emit = listener
        listener(EngineEvent.Capabilities(true, Seekability.SEEKABLE))
        listener(EngineEvent.Playing)
        listener(EngineEvent.Tracks(listOf(PlaybackTrack("a1", "English · 5.1", true, "en")), emptyList()))
    }
    override fun play() { emit(EngineEvent.Playing) }
    override fun pause() { emit(EngineEvent.Paused) }
    override fun seekTo(positionMs: Long) { this.positionMs = positionMs; seeks += positionMs }
    override fun selectAudio(trackId: String) {}
    override fun selectSubtitle(trackId: String?) {}
    override suspend fun readChapters(durationMs: Long): List<Chapter> = chapters
    override fun release() {}
}

internal val filmChapters = listOf(Chapter(0, "Opening"), Chapter(10 * 60_000L, "The heist"), Chapter(30 * 60_000L, null),
    Chapter(45 * 60_000L, "Final act"))

private fun androidx.compose.ui.test.junit4.AndroidComposeTestRule<*, ComponentActivity>.saveShot(name: String) {
    val dir = System.getProperty("kleer.shots") ?: return
    val shot = shotOf(onRoot())
    java.io.File(dir).mkdirs()
    java.io.File(dir, "$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
}

/** The pixels of [node] as drawn in the window (PixelCopy, as the screenshot helper does). */
internal fun androidx.compose.ui.test.junit4.AndroidComposeTestRule<*, ComponentActivity>.shotOf(node: SemanticsNodeInteraction): Bitmap {
    waitForIdle()
    val window = activity.window
    val bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
    var result = -1
    runOnUiThread {
        android.view.PixelCopy.request(window, bitmap, { result = it }, android.os.Handler(android.os.Looper.getMainLooper()))
    }
    waitUntil(5_000) { result != -1 }
    val bounds = node.fetchSemanticsNode().boundsInWindow
    return Bitmap.createBitmap(bitmap, bounds.left.toInt(), bounds.top.toInt(), bounds.width.toInt(), bounds.height.toInt())
}

/** Chapters on a television: marks on the timeline, and a Chapters action that jumps with the remote. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class ChaptersTvTest {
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

    private fun start(engine: ChapterEngine, scope: CoroutineScope): PlaybackController {
        lateinit var controller: PlaybackController
        compose.runOnUiThread {
            controller = PlaybackController(scope, { engine }, { CoreCommandResult.Success })
            controller.play(SelectedStream("movie", "tt-fixture", StreamDescriptor("fixture",
                buildJsonObject { put("url", "https://fixture.invalid/video.mkv") }), 0, "tt-fixture"))
        }
        lateinit var inputMode: InputModeManager
        compose.setContent {
            inputMode = LocalInputModeManager.current
            KleerTheme(true) { PlayerScreen(controller, {}, television = true, stripOnStart = true, title = "A Film", autoLandscape = false) }
        }
        compose.runOnIdle { assertTrue(inputMode.requestInputMode(InputMode.Keyboard)) }
        compose.waitUntil(5_000) { inputMode.inputMode == InputMode.Keyboard }
        compose.waitForIdle()
        return controller
    }

    /** Lets the controller's background read happen (it waits a few seconds after playback started). */
    private fun letChaptersArrive() {
        compose.runOnIdle { ShadowLooper.idleMainLooper(3_200L, TimeUnit.MILLISECONDS) }
        compose.waitForIdle()
    }

    @Test fun marksAppearAndTheChaptersListJumps() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val engine = ChapterEngine(filmChapters)
        val controller = start(engine, scope)
        try {
            val bar = compose.onNodeWithContentDescription("Seek position")
            val before = compose.shotOf(bar)
            compose.onNodeWithContentDescription(CHAPTERS).assertDoesNotExist()
            letChaptersArrive()
            compose.waitUntil(5_000) { controller.state.value.chapters.isNotEmpty() }
            compose.waitForIdle()
            assertFalse("chapter marks are drawn on the timeline", before.sameAs(compose.shotOf(bar)))
            assertEquals("Seek position", focused())
            compose.saveShot("tv-chapter-marks")
            // Up to the actions, then along them to Chapters.
            press(KeyEvent.KEYCODE_DPAD_UP)
            var steps = 0
            while (focused() != CHAPTERS && steps++ < 8) press(KeyEvent.KEYCODE_DPAD_LEFT)
            steps = 0
            while (focused() != CHAPTERS && steps++ < 8) press(KeyEvent.KEYCODE_DPAD_RIGHT)
            assertEquals(CHAPTERS, focused())
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            // The playing chapter is marked and focused first.
            compose.waitUntil(5_000) { focused()?.startsWith("The heist") == true }
            compose.onNodeWithText("Chapter 3").assertIsDisplayed()
            compose.saveShot("tv-chapters-list")
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            assertTrue(focused().orEmpty(), focused()?.startsWith("Chapter 3") == true)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(listOf(30 * 60_000L), engine.seeks)
            compose.waitUntil(5_000) { compose.onAllNodesWithText("Final act").fetchSemanticsNodes().isEmpty() }
        } finally {
            compose.runOnUiThread { controller.stop(); scope.cancel() }
        }
    }

    @Test fun chapterJumpsWaitForASeekableSource() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val engine = ChapterEngine(filmChapters)
        val controller = start(engine, scope)
        try {
            compose.runOnIdle { engine.emit(EngineEvent.Capabilities(true, Seekability.UNSEEKABLE)) }
            letChaptersArrive()
            compose.waitUntil(5_000) { controller.state.value.chapters.isNotEmpty() }
            compose.onNodeWithText(CHAPTERS).assertIsNotEnabled()
            compose.runOnIdle { engine.emit(EngineEvent.Capabilities(true, Seekability.SEEKABLE)) }
            compose.onNodeWithText(CHAPTERS).assertIsEnabled()
            assertTrue(engine.seeks.isEmpty())
        } finally {
            compose.runOnUiThread { controller.stop(); scope.cancel() }
        }
    }

    @Test fun aFileWithoutChaptersLooksExactlyAsBefore() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val engine = ChapterEngine(emptyList())
        val controller = start(engine, scope)
        try {
            val bar = compose.onNodeWithContentDescription("Seek position")
            val before = compose.shotOf(bar)
            letChaptersArrive()
            assertTrue(compose.shotOf(bar).sameAs(before))
            press(KeyEvent.KEYCODE_DPAD_UP)
            repeat(4) { press(KeyEvent.KEYCODE_DPAD_RIGHT); assertNotEquals(CHAPTERS, focused()) }
            compose.onNodeWithContentDescription(CHAPTERS).assertDoesNotExist()
            compose.onNodeWithText(CHAPTERS).assertDoesNotExist()
        } finally {
            compose.runOnUiThread { controller.stop(); scope.cancel() }
        }
    }
}

/** Chapters on a phone held sideways: the same list, by touch. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w852dp-h393dp-land-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChaptersPhoneTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun moreShowsChaptersWhenTheyArriveAndChoosingOneReturnsToPlayback() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val engine = ChapterEngine(filmChapters)
        lateinit var controller: PlaybackController
        compose.runOnUiThread {
            controller = PlaybackController(scope, { engine }, { CoreCommandResult.Success })
            controller.play(SelectedStream("movie", "tt-fixture", StreamDescriptor("fixture",
                buildJsonObject { put("url", "https://fixture.invalid/video.mkv") }), 0, "tt-fixture"))
        }
        try {
            compose.setContent {
                KleerTheme(false) { PlayerScreen(controller, {}, television = false, title = "A Film", autoLandscape = false) }
            }
            compose.waitForIdle()
            compose.onNodeWithText("More").assertIsDisplayed().performClick()
            compose.onNodeWithText(CHAPTERS).assertDoesNotExist()
            compose.runOnIdle { ShadowLooper.idleMainLooper(3_200L, TimeUnit.MILLISECONDS) }
            compose.waitUntil(5_000) { controller.state.value.chapters.isNotEmpty() }
            compose.mainClock.advanceTimeBy(700)
            compose.onNodeWithText(CHAPTERS).assertIsDisplayed().performClick()
            compose.waitForIdle()
            compose.onNodeWithText("The heist").assertIsSelected()
            compose.saveShot("phone-chapters-list")
            compose.runOnIdle { engine.emit(EngineEvent.Capabilities(true, Seekability.UNSEEKABLE)) }
            compose.onNodeWithText("Final act").assertIsNotEnabled()
            compose.runOnIdle { engine.emit(EngineEvent.Capabilities(true, Seekability.SEEKABLE)) }
            compose.onNode(hasText("Final act") and hasClickAction()).performScrollTo().performClick()
            assertEquals(listOf(45 * 60_000L), engine.seeks)
            compose.onNodeWithText("Final act").assertDoesNotExist()
            compose.onNodeWithText("Playback settings").assertDoesNotExist()
            assertTrue(controller.state.value.playWhenReady)
        } finally {
            compose.runOnUiThread { controller.stop(); scope.cancel() }
        }
    }
}
