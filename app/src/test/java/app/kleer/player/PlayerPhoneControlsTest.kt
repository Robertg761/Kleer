package app.kleer.player

import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.media3.ui.PlayerView
import app.kleer.browse.PlayerEpisode
import app.kleer.browse.PlayerSeason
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

/** A series as the player's episode picker is handed it: two seasons and a special, the third episode playing. */
internal fun fixtureSeasons(): List<PlayerSeason> {
    val first = listOf("Pilot", "Camera Shy", "Backseat Driver", "Call Me Red", "Murder Horny", "Cats and Mouse",
        "Course Correction", "The Kill Room", "Touched by an Ángel", "And Justice for All…")
    val second = listOf("A Beautiful Day", "Blood Relations", "The Dark Passenger", "Open Water", "Low Tide", "Night Shift")
    fun episode(id: String, number: Int, title: String, current: Boolean = false, watched: Boolean = false, upcoming: Boolean = false) =
        PlayerEpisode(id, "E$number · $title", current, watched, upcoming, number = number, title = title,
            overview = "Dexter wakes to a city that has moved on without him, and to a past that has not.".takeIf { number % 4 != 0 },
            airDate = if (upcoming) "Premieres Dec ${number + 10}, 2026" else "Jul ${number + 10}, 2025")
    return listOf(
        PlayerSeason(1, "Season 1", first.mapIndexed { index, title -> episode("s1e${index + 1}", index + 1, title, current = index == 2, watched = index < 2) }),
        PlayerSeason(2, "Season 2", second.mapIndexed { index, title -> episode("s2e${index + 1}", index + 1, title, upcoming = index >= 4) }),
        PlayerSeason(0, "Specials", listOf(episode("sp1", 1, "Behind the Scenes"))))
}

/**
 * The touch player: play/pause in the middle of the picture (the button, or a tap on the middle while the controls are
 * hidden) and the episode picker behind its own button. Laid out as a phone held sideways and upright.
 */
abstract class PlayerPhoneControlsBase(private val shots: String) {
    private val settingsLabel = if (shots == "phone-landscape") "More" else "Playback settings"
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun tapCancelWhileWaitingForTheFirstPicture() {
        var left = false
        withPlayer(preparing = true, leave = { left = true }) {
            compose.onNodeWithText("Cancel").assertIsDisplayed().performTouchInput { click() }
            compose.waitForIdle()
            assertTrue(left)
        }
    }

    @Test fun playPauseIsInTheMiddleOfThePictureAndNowhereElse() = withPlayer { _ ->
        val button = compose.onNodeWithText("Pause").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertEquals("Centred across", root.center.x, button.center.x, 2f)
        assertEquals("Centred down", root.center.y, button.center.y, 2f)
        compose.onAllNodesWithText("Pause").assertCountEquals(1)
        // The seek steps sit either side of it, on the same line.
        val back = compose.onNodeWithText("Rewind 10 seconds").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val ahead = compose.onNodeWithText("Forward 10 seconds").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(back.right < button.left && ahead.left > button.right)
        assertEquals(button.center.y, back.center.y, 2f)
        shot("01-controls")
    }

    @Test fun theButtonInTheMiddlePausesAndPlays() = withPlayer { f ->
        compose.onNodeWithText("Pause").performClick()
        assertEquals(1, f.engine.pauses)
        assertFalse(f.controller.state.value.playWhenReady)
        compose.onNodeWithText("Play").assertIsDisplayed()
        shot("02-paused")
        // Paused, nothing leaves by itself.
        compose.mainClock.advanceTimeBy(8_000)
        compose.onNodeWithText("Play").assertIsDisplayed().performClick()
        assertTrue(f.controller.state.value.playWhenReady)
        // Play was the last thing asked for: the controls clear the picture soon after.
        compose.mainClock.advanceTimeBy(1_600)
        compose.onNodeWithText("Pause").assertDoesNotExist()
        compose.onNodeWithContentDescription("Show controls").assertExists()
    }

    @Test fun tappingTheMiddleOfAClearPicturePausesAtOnceAndTappingAgainPlays() = withPlayer { f ->
        compose.mainClock.advanceTimeBy(6_000) // the controls have left by themselves
        compose.onNodeWithText("Pause").assertDoesNotExist()
        shot("03-clear-picture")
        compose.onRoot().performTouchInput { click(center) }
        // No waiting for a second tap: the pause is there with the tap.
        assertEquals(1, f.engine.pauses)
        assertFalse(f.controller.state.value.playWhenReady)
        compose.mainClock.advanceTimeBy(400)
        compose.onNodeWithText("Play").assertIsDisplayed()
        compose.onNodeWithText("Audio & subtitles").assertIsDisplayed()
        shot("04-paused-by-tap")
        compose.onRoot().performTouchInput { click(center) }
        assertTrue(f.controller.state.value.playWhenReady)
        assertEquals(1, f.engine.pauses)
        compose.mainClock.advanceTimeBy(1_600)
        compose.onNodeWithText("Pause").assertDoesNotExist()
    }

    @Test fun aTapBesideTheButtonsTargetIsStillPlayPause() = withPlayer { f ->
        compose.mainClock.advanceTimeBy(6_000)
        // A thumb aiming for the middle lands near it, not on it.
        compose.onRoot().performTouchInput { click(center + Offset(46.dp.toPx(), -52.dp.toPx())) }
        assertEquals(1, f.engine.pauses)
        compose.mainClock.advanceTimeBy(400)
        compose.onRoot().performTouchInput { click(center + Offset(-46.dp.toPx(), 52.dp.toPx())) }
        assertTrue("The same spot plays again while the controls are showing", f.controller.state.value.playWhenReady)
    }

    @Test fun tapsAwayFromTheMiddleOnlyShowAndHideTheControls() = withPlayer { f ->
        compose.mainClock.advanceTimeBy(6_000)
        val away: TouchInjectionScope.() -> Offset = { Offset(width * .14f, height * .42f) }
        compose.onRoot().performTouchInput { click(away()) }
        compose.mainClock.advanceTimeBy(android.view.ViewConfiguration.getDoubleTapTimeout() + 100L)
        compose.onNodeWithText("Pause").assertIsDisplayed()
        assertEquals(0, f.engine.pauses)
        compose.onRoot().performTouchInput { click(away()) }
        compose.mainClock.advanceTimeBy(android.view.ViewConfiguration.getDoubleTapTimeout() + 400L)
        compose.onNodeWithText("Pause").assertDoesNotExist()
        assertEquals(0, f.engine.pauses)
        assertTrue(f.engine.seeks.isEmpty())
    }

    @Test fun doubleTappingASideStillSeeks() = withPlayer { f ->
        compose.mainClock.advanceTimeBy(6_000)
        compose.onRoot().performTouchInput { doubleClick(Offset(width * .88f, height * .42f)) }
        compose.waitUntil(5_000) { f.engine.seeks.isNotEmpty() }
        assertEquals(START_MS + 10_000L, f.engine.seeks.single())
        assertEquals(0, f.engine.pauses)
    }

    @Test fun theSeekDiscsBesideThePlayButtonStepBackAndAhead() = withPlayer { f ->
        compose.runOnIdle { f.controller.selectSubtitle(null) }
        compose.onNodeWithText("Forward 10 seconds").performClick()
        compose.waitUntil(5_000) { f.engine.seeks.size == 1 }
        compose.onNodeWithText("Rewind 10 seconds").performClick()
        compose.waitUntil(5_000) { f.engine.seeks.size == 2 }
        assertEquals(listOf(START_MS + 10_000L, START_MS), f.engine.seeks)
        assertEquals(0, f.engine.moments)
        assertFalse(f.controller.state.value.preferences.options.subtitlesEnabled)
        assertEquals(0, f.engine.pauses)
    }

    @Test fun theEpisodesButtonOpensEverySeasonOnTheOnePlaying() = withPlayer { f ->
        compose.onNode(hasText("Episodes") and hasClickAction()).assertIsDisplayed().performClick()
        compose.mainClock.advanceTimeBy(600)
        // The season that is playing, with the playing episode marked and the one before it still in sight.
        compose.onNodeWithText("Season 1").assertIsDisplayed().assertIsSelected()
        compose.onNodeWithText("3. Backseat Driver").assertIsDisplayed()
        compose.onNodeWithText("Now playing").assertIsDisplayed()
        compose.onNodeWithText("2. Camera Shy").assertIsDisplayed()
        compose.onNodeWithText("Dexter: Resurrection  ·  10 episodes").assertIsDisplayed()
        // The video carries on while the list is open.
        assertEquals(0, f.engine.pauses)
        assertEquals(PlaybackPhase.PLAYING, f.controller.state.value.phase)
        shot("05-episodes")
    }

    @Test fun pickingAnEpisodeOfAnotherSeasonStartsItFromThePlayer() {
        val asked = mutableListOf<String>()
        withPlayer(onPlayEpisode = { asked += it }) { _ ->
            compose.onNode(hasText("Episodes") and hasClickAction()).performClick()
            compose.mainClock.advanceTimeBy(600)
            compose.onNodeWithText("Season 2").performClick()
            compose.mainClock.advanceTimeBy(600)
            compose.onNodeWithText("Season 2").assertIsSelected()
            compose.onNodeWithText("3. Backseat Driver").assertDoesNotExist()
            compose.onNodeWithText("1. A Beautiful Day").assertIsDisplayed()
            shot("06-another-season")
            compose.onNodeWithText("2. Blood Relations").performClick()
            assertEquals(listOf("s2e2"), asked)
            compose.mainClock.advanceTimeBy(600)
            compose.onNodeWithText("Season 2").assertDoesNotExist()
        }
    }

    @Test fun thePlayingEpisodeAndTheCloseButtonJustCloseTheList() {
        val asked = mutableListOf<String>()
        withPlayer(onPlayEpisode = { asked += it }) { f ->
            compose.onNode(hasText("Episodes") and hasClickAction()).performClick()
            compose.mainClock.advanceTimeBy(600)
            compose.onNodeWithText("3. Backseat Driver").performClick()
            compose.mainClock.advanceTimeBy(600)
            compose.onNodeWithText("Season 1").assertDoesNotExist()
            compose.onNode(hasText("Episodes") and hasClickAction()).performClick()
            compose.mainClock.advanceTimeBy(600)
            compose.onNodeWithText("Close").performClick()
            compose.mainClock.advanceTimeBy(600)
            compose.onNodeWithText("Season 1").assertDoesNotExist()
            assertTrue(asked.isEmpty())
            assertEquals(PlaybackPhase.PLAYING, f.controller.state.value.phase)
        }
    }

    @Test fun anEpisodeNotYetAiredCannotBeStarted() {
        val asked = mutableListOf<String>()
        withPlayer(onPlayEpisode = { asked += it }) { _ ->
            compose.onNode(hasText("Episodes") and hasClickAction()).performClick()
            compose.mainClock.advanceTimeBy(600)
            compose.onNodeWithText("Season 2").performClick()
            compose.mainClock.advanceTimeBy(600)
            compose.onNodeWithTag("episode-list").performScrollToNode(hasText("5. Low Tide"))
            compose.onNodeWithText("5. Low Tide").assertIsNotEnabled().performClick()
            compose.onNodeWithText("Premieres Dec 15, 2026").assertExists()
            assertTrue(asked.isEmpty())
        }
    }

    @Test fun aFilmHasNoEpisodesButton() = withPlayer(seasons = emptyList(), nextEpisodeLabel = null) { _ ->
        compose.onNodeWithText("Episodes").assertDoesNotExist()
        compose.onNodeWithText("Next episode").assertDoesNotExist()
        compose.onNodeWithText("Pause").assertIsDisplayed()
        compose.onNodeWithText(settingsLabel).assertIsDisplayed()
        shot("07-film")
    }

    @Test fun theEndOfAnEpisodeOffersThePickerAndCallsTheCountdownOff() {
        var next = 0
        withPlayer(onNext = { next++ }) { f ->
            compose.mainClock.advanceTimeBy(4_000)
            compose.runOnIdle { f.engine.emit(EngineEvent.Ended) }
            compose.onNodeWithText("Playing in 10s").assertIsDisplayed()
            compose.onNodeWithText("Pause").assertDoesNotExist()
            compose.onNodeWithText("Play").assertDoesNotExist()
            compose.onNode(hasText("Episodes") and hasClickAction()).performScrollTo().performClick()
            compose.mainClock.advanceTimeBy(600)
            compose.onNodeWithText("Season 1").assertIsDisplayed()
            compose.mainClock.advanceTimeBy(15_000)
            assertEquals("Nothing starts by itself while an episode is being chosen", 0, next)
        }
    }

    @Test fun skipIntroIsATapAboveTheControlsOrOverThePicture() = withPlayer(skips = SkipSegments(listOf(
        SkipSegment(SkipKind.INTRO, START_MS - 30_000L, START_MS + 60_000L)))) { f ->
        // With the controls up it sits above them, clear of the timeline and the pills.
        val button = compose.onNodeWithText("Skip intro").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val settings = compose.onNodeWithText(settingsLabel).fetchSemanticsNode().boundsInRoot
        assertTrue("Skip intro (${button.bottom}) is above the bottom controls (${settings.top})", button.bottom <= settings.top)
        shot("20-skip-intro")
        compose.mainClock.advanceTimeBy(6_000) // the controls leave by themselves; the button stays
        compose.onNodeWithText(settingsLabel).assertDoesNotExist()
        compose.onNodeWithText("Skip intro").assertIsDisplayed()
        shot("21-skip-intro-hidden-controls")
        compose.onNodeWithText("Skip intro").performClick()
        assertEquals(listOf(START_MS + 60_000L), f.engine.seeks)
        assertEquals(0, f.engine.pauses)
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText("Skip intro").assertDoesNotExist()
    }

    @Test fun anIntroSkippedByItselfLeavesANoteAboveTheControls() = withPlayer(introSkip = IntroSkipMode.AUTOMATIC,
        skips = SkipSegments(listOf(SkipSegment(SkipKind.INTRO, START_MS - 30_000L, START_MS + 60_000L)))) { f ->
        assertEquals(listOf(START_MS + 60_000L), f.engine.seeks)
        val note = compose.onNodeWithText("Skipped intro").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText("Skip intro").assertDoesNotExist()
        val settings = compose.onNodeWithText(settingsLabel).fetchSemanticsNode().boundsInRoot
        assertTrue("The note (${note.bottom}) sits above the bottom controls (${settings.top})", note.bottom <= settings.top)
        compose.onNode(hasText("Skipped intro") and hasClickAction()).assertDoesNotExist()
        shot("22-skipped-intro")
        compose.mainClock.advanceTimeBy(AutoSkipper.NOTE_MS + 500)
        compose.onNodeWithText("Skipped intro").assertDoesNotExist()
        assertEquals(0, f.engine.pauses)
    }

    private fun shot(name: String) {
        val dir = System.getProperty("kleer.shots") ?: return
        compose.waitForIdle()
        val window = compose.activity.window
        val bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
        var result = -1
        compose.runOnUiThread {
            android.view.PixelCopy.request(window, bitmap, { result = it }, android.os.Handler(android.os.Looper.getMainLooper()))
        }
        compose.waitUntil(5_000) { result != -1 }
        assertEquals(android.view.PixelCopy.SUCCESS, result)
        File(dir, shots).mkdirs()
        File(File(dir, shots), "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    internal class Fixture(val controller: PlaybackController, val engine: Engine)

    private fun withPlayer(seasons: List<PlayerSeason> = fixtureSeasons(), nextEpisodeLabel: String? = "S1 · E4 · Call Me Red",
        onNext: () -> Unit = {}, onPlayEpisode: (String) -> Unit = {}, skips: SkipSegments? = null,
        introSkip: IntroSkipMode = IntroSkipMode.BUTTON, preparing: Boolean = false, leave: () -> Unit = {}, test: (Fixture) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val engine = Engine(preparing)
        lateinit var controller: PlaybackController
        compose.runOnUiThread {
            controller = PlaybackController(scope, { engine }, { CoreCommandResult.Success })
            controller.updatePreferences(controller.state.value.preferences.copy(skipIntros = introSkip))
            controller.play(SelectedStream("series", "phone-fixture", StreamDescriptor("fixture",
                buildJsonObject { put("url", "https://fixture.invalid/video") }), 0, "phone-fixture-show"))
        }
        try {
            compose.setContent {
                KleerTheme(false) {
                    PlayerScreen(controller, leave, television = false, title = "Dexter: Resurrection",
                        episodeLabel = "S1 · E3 · Backseat Driver", nextEpisodeLabel = nextEpisodeLabel, onNextEpisode = onNext,
                        autoLandscape = false, onPictureInPicture = {}, seasons = seasons,
                        previousEpisodeLabel = "S1 · E2 · Camera Shy", onPlayEpisode = onPlayEpisode,
                        skipLookup = skips?.let { SkipLookup("tt1234567", 1, 3) }, findSkips = { _, _ -> skips!! })
                }
            }
            compose.waitForIdle()
            // A bright stand-in for the picture, so the screenshots show the controls over something.
            compose.runOnIdle {
                fun find(view: View): PlayerView? = when (view) {
                    is PlayerView -> view
                    is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { find(view.getChildAt(it)) }
                    else -> null
                }
                find(compose.activity.window.decorView)?.foreground = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    intArrayOf(0xFF2F6FB5.toInt(), 0xFFE9D8A6.toInt(), 0xFFB5532F.toInt()))
            }
            // The opening title card has faded and the controls are up.
            compose.mainClock.advanceTimeBy(700)
            test(Fixture(controller, engine))
        } finally {
            compose.runOnUiThread { controller.stop(); scope.cancel() }
        }
    }

    internal class Engine(private val preparing: Boolean = false) : PlaybackEngine {
        var emit: (EngineEvent) -> Unit = {}
        val seeks = mutableListOf<Long>()
        var pauses = 0
        override fun setSubtitleInset(px: Int) {}
        override val durationMs = 52 * 60_000L
        override var positionMs = START_MS
        override val bufferedPositionMs get() = positionMs + 90_000L
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
            emit = listener
            listener(EngineEvent.Capabilities(true, Seekability.SEEKABLE))
            if (!preparing) listener(EngineEvent.Playing)
        }
        override fun play() { emit(EngineEvent.Playing) }
        override fun pause() { pauses++; emit(EngineEvent.Paused) }
        override fun seekTo(positionMs: Long) { seeks += positionMs; this.positionMs = positionMs }
        override fun selectAudio(trackId: String) {}
        override fun selectSubtitle(trackId: String?) {}
        var moments = 0
        override fun showSubtitlesForAMoment(ended: () -> Unit): Boolean { moments++; return true }
        override fun release() {}
    }

    internal companion object { const val START_MS = 17 * 60_000L + 42_000L }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w852dp-h393dp-land-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlayerPhoneLandscapeTest : PlayerPhoneControlsBase("phone-landscape")

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlayerPhonePortraitTest : PlayerPhoneControlsBase("phone-portrait")
