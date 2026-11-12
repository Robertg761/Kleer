package app.kleer.player

import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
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
        // A single tap reveals the controls once the double-tap (seek) window has passed.
        compose.mainClock.advanceTimeBy(android.view.ViewConfiguration.getDoubleTapTimeout() + 50L)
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

    @Test fun compactLandscapeKeepsEssentialsOnScreenAndMostOfThePictureClear() = withPlayer(interact = { _, engine ->
        // 640x288 is a phone in landscape: everything essential is visible without scrolling the panel.
        for (label in listOf("Pause", "−10s", "+10s", "Audio & subtitles", "Playback settings", "Hide controls")) {
            compose.onNodeWithText(label).assertIsDisplayed()
        }
        compose.onNodeWithContentDescription("Seek position").assertIsDisplayed()
        compose.onNode(hasText(" / ", substring = true)).assertIsDisplayed() // elapsed / total, beside the seek bar
        compose.onNodeWithText("Now playing").assertDoesNotExist()
        compose.waitUntil(5_000) { engine.insetPx > 0 }
        val density = compose.activity.resources.displayMetrics.density
        assertTrue("Controls cover ${engine.insetPx / density}dp of 288dp", engine.insetPx <= 288 * .45f * density)
    }) { view -> assertTrue(view.keepScreenOn) }

    @Test fun compactLandscapeShowsTheTitleWhilePaused() = withPlayer(interact = { controller, engine ->
        compose.onNodeWithText("Now playing").assertDoesNotExist()
        compose.runOnIdle { controller.pause(); engine.emit(EngineEvent.Paused) }
        compose.onNodeWithText("Now playing").assertIsDisplayed()
        compose.onNodeWithText("Hide controls").assertIsDisplayed()
    }) { view -> assertFalse(view.keepScreenOn) }

    @Test fun compactLandscapeMovesSecondaryItemsIntoPlaybackSettings() {
        var next = 0
        withPlayer(nextEpisodeLabel = "S1:E2", onNextEpisode = { next++ }, interact = { controller, _ ->
            compose.runOnIdle { controller.sleepTimer.schedule(30 * 60_000L) }
            // The fixture's 2-minute video never reaches the credits, so mid-episode Next lives in settings.
            compose.onNodeWithText("Next episode").assertDoesNotExist()
            compose.onNodeWithText("min remaining", substring = true).assertDoesNotExist()
            compose.onNode(hasText("Playback settings") and hasClickAction()).performClick()
            compose.onNodeWithText("Sleep timer · 30 min").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Next episode · S1:E2").performScrollTo().performClick()
            compose.runOnIdle { assertEquals(1, next) }
        }) { }
    }

    @Test fun compactSeekBarStaysUsableAtLargeFontScales() = withPlayer(fontScale = 2f, interact = { _, _ ->
        // '0:10 / 2:00' at twice the font size still leaves the bar 160dp beside it: one line.
        val row = compactSeekRow()
        assertTrue("Seek bar is ${row.bar.width / row.density}dp wide", row.bar.width >= 160 * row.density)
        assertOnTheBarsLine(row, row.time)
        assertTrue("The time leads the row", row.time.right <= row.minus.left)
        assertLeftToRight(row)
    }) { }

    @Test fun compactSeekRowMovesTheTimeToItsOwnLineBeforeTheBarGetsTooNarrow() = withPlayer(width = 560.dp, fontScale = 2f,
        durationMs = 2 * 3_600_000L, interact = { _, _ ->
        // '0:10 / 2:00:00' at twice the font size: beside the bar it would leave it under 160dp.
        val row = compactSeekRow()
        assertTrue("This fixture must need the fallback: inline the bar would be ${(row.bar.width - row.time.width) / row.density - 8}dp",
            row.bar.width - row.time.width - 8 * row.density < 160 * row.density)
        assertTrue("The time ${row.time} sits above the bar ${row.bar}", row.time.bottom <= row.bar.top)
        assertTrue("Seek bar is ${row.bar.width / row.density}dp wide", row.bar.width >= 160 * row.density)
        assertLeftToRight(row)
    }) { }

    @Test fun compactSeekRowKeepsTheTimelineLeftToRightInRightToLeftLayouts() = withPlayer(layoutDirection = LayoutDirection.Rtl,
        interact = { _, _ ->
        // −10s stays beside the bar's start (its left edge, where the fill begins); the time moves to the leading side.
        val row = compactSeekRow()
        assertLeftToRight(row)
        assertOnTheBarsLine(row, row.time)
        assertTrue("The time ${row.time} leads (right side) after +10s ${row.plus}", row.time.left >= row.plus.right)
    }) { }

    @Test fun tallWindowsKeepTheRegularLayout() = withPlayer(height = 600.dp, nextEpisodeLabel = "S1:E2", interact = { _, _ ->
        compose.onNodeWithText("Now playing").assertIsDisplayed()
        compose.onNodeWithText("Next episode").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("−10s").performScrollTo().assertIsDisplayed()
    }) { view -> assertTrue(view.keepScreenOn) }

    @Test fun televisionOverlayIsOneShortStripAtTheBottom() = withPlayer(television = true, width = 960.dp, height = 540.dp,
        interact = { _, engine ->
        // Asserted before the TV overlay's inactivity hide (about 5 s).
        compose.onNodeWithContentDescription("Seek position").assertIsDisplayed()
        compose.onNodeWithText("Audio & subtitles").assertIsDisplayed()
        compose.onNodeWithText("Playback settings").assertIsDisplayed()
        // No top bar and no transport row: the remote's Back, OK and arrows do those jobs.
        for (label in listOf("Back", "Hide controls", "Pause")) compose.onNodeWithText(label).assertDoesNotExist()
        compose.waitUntil(5_000) { engine.insetPx > 0 }
        val density = compose.activity.resources.displayMetrics.density
        assertTrue("Controls cover ${engine.insetPx / density}dp of 540dp", engine.insetPx <= 540 * .25f * density)
        val top = compose.onNodeWithText("Audio & subtitles").fetchSemanticsNode().boundsInRoot.top
        assertTrue("The strip starts at ${top / density}dp of 540dp", top >= 540 * .72f * density)
    }) { view -> assertTrue(view.keepScreenOn) }

    private class CompactSeekRowBounds(val density: Float, val time: Rect, val minus: Rect, val bar: Rect, val plus: Rect)

    private fun compactSeekRow() = CompactSeekRowBounds(compose.activity.resources.displayMetrics.density,
        compose.onNode(hasText(" / ", substring = true)).fetchSemanticsNode().boundsInRoot,
        compose.onNodeWithText("−10s").fetchSemanticsNode().boundsInRoot,
        compose.onNodeWithContentDescription("Seek position").fetchSemanticsNode().boundsInRoot,
        compose.onNodeWithText("+10s").fetchSemanticsNode().boundsInRoot)

    /** [part] shares the bar's line: its vertical centre is within the bar's height. */
    private fun assertOnTheBarsLine(row: CompactSeekRowBounds, part: Rect) =
        assertTrue("$part is not on the bar's line ${row.bar}", part.center.y in row.bar.top..row.bar.bottom)

    /** −10s, the bar and +10s read left to right on one line, like the seek bar's own fill and drag mapping. */
    private fun assertLeftToRight(row: CompactSeekRowBounds) {
        assertTrue("−10s ${row.minus} is left of the bar ${row.bar}", row.minus.right <= row.bar.left)
        assertTrue("+10s ${row.plus} is right of the bar ${row.bar}", row.plus.left >= row.bar.right)
        assertOnTheBarsLine(row, row.minus)
        assertOnTheBarsLine(row, row.plus)
    }

    private fun withPlayer(pictureInPicture: Boolean = false, television: Boolean = false, height: Dp = 288.dp,
        width: Dp = 640.dp, fontScale: Float = 1f, layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        durationMs: Long = 120_000L, nextEpisodeLabel: String? = null, onNextEpisode: () -> Unit = {},
        interact: (PlaybackController, LayoutEngine) -> Unit = { _, _ -> }, check: (PlayerView) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var controller: PlaybackController
        val engine = LayoutEngine(durationMs)
        compose.runOnUiThread {
            controller = PlaybackController(scope, { engine }, { CoreCommandResult.Success })
            controller.play(SelectedStream("movie", "layout-fixture", StreamDescriptor("fixture",
                buildJsonObject { put("url", "https://fixture.invalid/video") }), 0))
        }
        try {
            compose.setContent {
                KleerTheme(television) {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale),
                        LocalLayoutDirection provides layoutDirection) {
                        Box(Modifier.requiredSize(width, height)) {
                            PlayerScreen(controller, {}, television = television, pictureInPicture = pictureInPicture,
                                nextEpisodeLabel = nextEpisodeLabel, onNextEpisode = onNextEpisode, autoLandscape = false)
                        }
                    }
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

    private class LayoutEngine(override val durationMs: Long) : PlaybackEngine {
        var emit: (EngineEvent) -> Unit = {}
        /** The overlay height the player reserves above subtitles: how much of the picture the controls cover. */
        @Volatile var insetPx = -1
        override fun setSubtitleInset(px: Int) { insetPx = px }
        override val positionMs = 10_000L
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
