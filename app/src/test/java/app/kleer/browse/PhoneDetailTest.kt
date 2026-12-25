package app.kleer.browse

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import app.kleer.core.CoreFacade
import app.kleer.ui.KleerTheme
import app.kleer.ui.PhoneShell
import app.kleer.ui.TvShellDriver
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File

/**
 * A series' page on the narrowest common phone (360 dp across): the Resume label and the episodes hint are read in
 * full, and a tick or untick on one episode can be taken back like one on the whole title.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h740dp-port-xhdpi")
class PhoneDetailTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var core: CoreFacade? = null
    private val dispatched = mutableListOf<String>()

    @After fun close() { core?.close() }

    @Test fun restoredSourcePickerOffersRetryWhenDetailsFail() {
        val standIn = TvShellDriver.standInCore().also { core = it }
        val model = BrowseViewModel(standIn)
        val state = BrowseUiState(metaId = "show", videoId = "show:1:1", detailsLoading = false)
        compose.setContent { KleerTheme(false) { StreamPickerScreen(state, model, {}, {}) } }
        compose.onNodeWithText("Try again").assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithText("Add a source addon").assertDoesNotExist()
    }

    @Test fun theResumeLabelIsNotCutShort() {
        openShow()
        assertNotCutShort(hasText("Resume S1", substring = true))
        shot("resume")
    }

    /** Issue #63: the remote's "hold OK to mark watched" hint is for a TV; a phone's episodes carry their own tick. */
    @Test fun thePhoneShowsNoRemoteHintOverTheEpisodes() {
        openShow()
        scrollTo(hasText("Episodes"))
        compose.onAllNodes(hasText("mark watched", substring = true)).assertCountEquals(0)
        shot("episodes")
    }

    @Test fun filteringWatchedEpisodesKeepsTheHeaderInPlace() {
        val standIn = TvShellDriver.standInCore().also { core = it }
        val show = app.kleer.core.MediaItem("show", "series", "Show", videos = (1..12).map {
            app.kleer.core.VideoInfo("show:1:$it", "Chapter $it", 1, it, null, watched = it == 1)
        }, payload = kotlinx.serialization.json.JsonObject(emptyMap()))
        val model = BrowseViewModel(standIn)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            KleerTheme(false) {
                DetailScreen(BrowseUiState(metaId = show.id, details = show), model, onBack = {}, onStreams = { _, _ -> })
            }
        }
        settle(800)
        compose.onNodeWithText("Hide watched").performScrollTo()
        compose.onRoot().performTouchInput { swipeUp(startY = bottom * .75f, endY = bottom * .6f) }
        settle(800)
        val header = compose.onNodeWithText("Hide watched").assertIsDisplayed()
        val top = header.fetchSemanticsNode().boundsInRoot.top
        header.performSemanticsAction(SemanticsActions.OnClick)
        settle(800)
        assertEquals(top, compose.onNodeWithText("Show all").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 2f)
    }

    @Test fun markingOneEpisodeWatchedCanBeUndone() {
        openShow()
        val tick = hasContentDescription("Mark S1 · E1 · Chapter 1.1 watched")
        scrollTo(tick)
        compose.onNode(tick).performSemanticsAction(SemanticsActions.OnClick)
        settle(800)
        assertEquals(listOf(true), episodeMarks())
        val undo = hasText("Undo") and hasClickAction()
        compose.onAllNodes(undo).assertCountEquals(1)
        shot("episode-undo")
        compose.onNode(undo).performSemanticsAction(SemanticsActions.OnClick)
        settle(800)
        assertEquals("Undo unticks the same episode", listOf(true, false), episodeMarks())
        compose.onAllNodes(undo).assertCountEquals(0)
    }

    /** The watched flags sent for War's first episode, in order. */
    private fun episodeMarks(): List<Boolean> = synchronized(dispatched) { dispatched.toList() }
        .filter { "MarkVideoAsWatched" in it && "w1:1:1" in it }
        .map { Regex("""(true|false)\]""").find(it)!!.groupValues[1].toBoolean() }

    /** Opens War, a series in progress at S1 E4, from Continue Watching. */
    private fun openShow() {
        compose.mainClock.autoAdvance = false
        val core = TvShellDriver.standInCore(withEpisodes = true, dispatched = dispatched).also { core = it }
        compose.setContent { KleerTheme(false) { PhoneShell(core, null, {}) } }
        val poster = hasClickAction() and hasContentDescription("View details for War")
        await { compose.onAllNodes(poster).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(poster).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        await { compose.onAllNodes(hasContentDescription("Chapter 1.1", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        settle(1_000)
    }

    /** Swipes the page up until [matcher] is on screen (performScrollToNode never gives up on a node that is missing). */
    private fun scrollTo(matcher: SemanticsMatcher) {
        repeat(30) {
            if (compose.onAllNodes(matcher).fetchSemanticsNodes().any { node ->
                    node.boundsInRoot.bottom < compose.onRoot().fetchSemanticsNode().boundsInRoot.bottom - 80 }) return settle(800)
            compose.onRoot().performTouchInput { swipeUp(startY = bottom * 0.7f, endY = bottom * 0.45f) }
            settle(600)
        }
        fail("Never scrolled to $matcher")
    }

    /** Every text matching [matcher] is shown whole. */
    private fun assertNotCutShort(matcher: SemanticsMatcher) {
        val nodes = compose.onAllNodes(matcher, useUnmergedTree = true)
        val count = nodes.fetchSemanticsNodes().size
        assertTrue("No text matches", count > 0)
        repeat(count) { index ->
            val node = nodes[index]
            val text = node.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
            assertFalse("\"$text\" at ${node.fetchSemanticsNode().boundsInRoot} is cut short", node.textLayout().cutShort())
        }
    }

    // Only ellipsis counts: Robolectric reports didOverflowWidth on text that fits.
    private fun TextLayoutResult.cutShort() = (0 until lineCount).any { isLineEllipsized(it) }

    private fun SemanticsNodeInteraction.textLayout(): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single()
    }

    private fun await(check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (!check()) {
            if (System.currentTimeMillis() > deadline) {
                shot("timed-out")
                fail("Timed out; on screen: " + compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().joinToString(" ;; ") { node ->
                    (node.config.getOrNull(SemanticsProperties.ContentDescription) ?: node.config.getOrNull(SemanticsProperties.Text)).toString() })
            }
            settle(100)
        }
    }

    private fun settle(ms: Long) {
        var left = ms
        while (left > 0) { compose.mainClock.advanceTimeBy(minOf(50, left)); left -= 50; Thread.sleep(5); ShadowLooper.idleMainLooper() }
    }

    private fun shot(name: String) {
        val dir = System.getProperty("kleer.shots") ?: return
        settle(300)
        val window = compose.activity.window
        val bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
        var result = -1
        compose.runOnUiThread { android.view.PixelCopy.request(window, bitmap, { result = it }, android.os.Handler(android.os.Looper.getMainLooper())) }
        val deadline = System.currentTimeMillis() + 5_000
        while (result == -1 && System.currentTimeMillis() < deadline) settle(50)
        File(dir).mkdirs()
        File(dir, "phone-detail-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
