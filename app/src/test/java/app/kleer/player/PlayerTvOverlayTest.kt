package app.kleer.player

import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The television overlay, laid out at 960x540 dp and driven with the remote's keys. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class PlayerTvOverlayTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun overlayIsOneShortStripThatOpensOnTheTimeline() = withPlayer { f ->
        seek().assertIsDisplayed().assertIsFocused()
        // No top bar and no transport row on a television: the remote's Back, OK and arrows do those jobs.
        for (label in listOf("Back", "Hide controls", "Pause", "Play", "Rewind 10 seconds", "Forward 10 seconds"))
            compose.onNodeWithText(label).assertDoesNotExist()
        val top = compose.onNodeWithText("Dexter: Resurrection").fetchSemanticsNode().boundsInRoot.top
        assertTrue("The strip's content starts at ${top / DENSITY}dp of 540dp", top >= 540 * .78f * DENSITY)
        compose.waitUntil(5_000) { f.engine.insetPx > 0 }
        assertTrue("Subtitles are lifted ${f.engine.insetPx / DENSITY}dp of 540dp", f.engine.insetPx <= 540 * .25f * DENSITY)
        shot("01-overlay")
    }

    @Test fun everyActionIsOneMoveFromTheTimeline() = withPlayer { f ->
        press(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithText("Audio & subtitles").assertIsFocused()
        shot("02-action-focused")
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithText("Next episode").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithText("Episodes").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT) // nothing further left: focus stays
        compose.onNodeWithText("Episodes").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT); press(KeyEvent.KEYCODE_DPAD_RIGHT); press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Playback settings").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT) // nothing further right: focus stays
        compose.onNodeWithText("Playback settings").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        seek().assertIsFocused()
        assertTrue("Moving between actions never seeks", f.engine.seeks.isEmpty())
    }

    @Test fun okOnTheTimelineIsPlayPause() = withPlayer { f ->
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(1, f.engine.pauses)
        assertFalse(f.controller.state.value.playWhenReady)
        seek().assertIsFocused()
        shot("03-paused")
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue(f.controller.state.value.playWhenReady)
        assertEquals(1, f.engine.pauses)
        // Play was the last thing asked for: the overlay leaves by itself, sooner than after browsing it.
        compose.mainClock.advanceTimeBy(2_500)
        compose.onNodeWithContentDescription("Show controls").assertExists()
        seek().assertDoesNotExist()
    }

    @Test fun okWhileHiddenPausesAndBringsTheOverlayWithTheTimelineFocused() = withPlayer { f ->
        press(KeyEvent.KEYCODE_DPAD_DOWN) // Down on the timeline puts the overlay away.
        compose.onNodeWithContentDescription("Show controls").assertExists()
        seek().assertDoesNotExist()
        assertTrue(f.controller.state.value.playWhenReady)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(1, f.engine.pauses)
        seek().assertIsDisplayed().assertIsFocused()
        compose.onNodeWithText("Audio & subtitles").assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_CENTER) // the same key undoes it
        assertTrue(f.controller.state.value.playWhenReady)
    }

    @Test fun seekingFromAHiddenOverlayShowsTheTimelineAlone() = withPlayer { f ->
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithContentDescription("Show controls").assertExists()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue(f.engine.seeks.isEmpty())
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntil(5_000) { f.engine.seeks.isNotEmpty() }
        assertEquals(START_MS + 10_000L, f.engine.seeks.single())
        seek().assertIsDisplayed().assertIsFocused()
        compose.onNodeWithText("Audio & subtitles").assertDoesNotExist()
        compose.onNodeWithText("Dexter: Resurrection").assertDoesNotExist()
        shot("04-seek-only")
        press(KeyEvent.KEYCODE_DPAD_UP) // Up brings the rest of the overlay; the next Up reaches its actions.
        compose.onNodeWithText("Audio & subtitles").assertIsDisplayed()
        seek().assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithText("Audio & subtitles").assertIsFocused()
    }

    @Test fun subtitlesStayOffThroughRemoteSkipsByDefault() = withPlayer { f ->
        press(KeyEvent.KEYCODE_DPAD_UP)
        press(KeyEvent.KEYCODE_DPAD_CENTER) // Audio & subtitles
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Off").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        seek().assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(START_MS - 10_000L, START_MS), f.engine.seeks)
        assertEquals(0, f.engine.moments)
        assertNull(f.controller.state.value.subtitlesForAMomentUntilMs)
        assertFalse(f.controller.state.value.preferences.options.subtitlesEnabled)
    }

    @Test fun playbackOvertakingAForwardPreviewDoesNotTriggerSkipBackSubtitles() = withPlayer { f ->
        compose.runOnIdle {
            val prefs = f.controller.state.value.preferences
            f.controller.updatePreferences(prefs.copy(options = prefs.options.copy(subtitlesEnabled = false), subtitlesOnSkipBack = true))
        }
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        // Playback continues while the viewer considers the preview. OK still seeks to the previewed frame.
        playOnFor(f, 12_000)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(START_MS + 10_000L), f.engine.seeks)
        // Picking the starting frame again is also not a request to rewind.
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        playOnFor(f, 11_000)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(START_MS + 10_000L, START_MS + 10_000L), f.engine.seeks)
        assertEquals(0, f.engine.moments)
        assertNull(f.controller.state.value.subtitlesForAMomentUntilMs)
    }

    @Test fun leftTwiceAfterOptingInShowsSubtitlesUntilPlaybackCatchesUp() = withPlayer { f ->
        compose.runOnIdle { f.controller.selectSubtitle(null) }
        press(KeyEvent.KEYCODE_MENU)
        compose.onNodeWithText("Skip step · 10 seconds").performClick()
        val setting = compose.onNodeWithText("Subtitles after skipping back")
        setting.performScrollTo().assertIsOff().performClick()
        setting.assertIsOn()
        press(KeyEvent.KEYCODE_BACK)
        press(KeyEvent.KEYCODE_BACK)
        press(KeyEvent.KEYCODE_DPAD_DOWN) // From Playback settings to the timeline.
        press(KeyEvent.KEYCODE_DPAD_DOWN) // Hide the strip.
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntil(5_000) { f.engine.seeks.size >= 1 && f.controller.state.value.subtitlesForAMomentUntilMs != null }
        assertEquals("shown once, kept to where the viewer skipped back from", 1, f.engine.moments)
        assertEquals(START_MS + 2_000L, f.controller.state.value.subtitlesForAMomentUntilMs)
        assertFalse("the saved choice stays Off", f.controller.state.value.preferences.options.subtitlesEnabled)
        compose.runOnIdle { f.engine.emit(EngineEvent.SubtitleStatus(loading = true, delayMs = 0)) }
        press(KeyEvent.KEYCODE_DPAD_UP) // Reveal the full strip, then open Audio & subtitles.
        press(KeyEvent.KEYCODE_DPAD_UP)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("Showing briefly after a rewind").assertDoesNotExist()
        compose.runOnIdle { f.engine.emit(EngineEvent.SubtitleStatus(loading = false, delayMs = 0)) }
        compose.onNodeWithText("Showing briefly after a rewind").assertIsDisplayed()
        compose.onNodeWithText("Subtitles after skipping back").assertIsDisplayed().assertIsOn()
        compose.onNodeWithText("Subtitle timing · In sync").assertIsDisplayed()
        shot("subtitles-after-skipping-back")
        compose.runOnUiThread { f.engine.positionMs = START_MS + 2_000L; f.engine.emit(EngineEvent.Playing) }
        compose.waitUntil(5_000) { f.controller.state.value.subtitlesForAMomentUntilMs == null }
        compose.onNodeWithText("Showing briefly after a rewind").assertDoesNotExist()
        assertEquals(1, f.engine.momentEnds)
        assertFalse(f.controller.state.value.preferences.options.subtitlesEnabled)
    }

    @Test fun theRemoteCanEnableRewindSubtitlesAndAdjustTheirTimingWhileOff() = withPlayer { f ->
        compose.runOnIdle {
            f.controller.selectSubtitle(null)
            f.engine.emit(EngineEvent.Tracks(emptyList(), listOf(PlaybackTrack("s1", "English", language = "en"))))
        }
        press(KeyEvent.KEYCODE_DPAD_UP)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Off").assertIsFocused().assertIsSelected()
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        val setting = compose.onNodeWithText("Subtitles after skipping back")
        setting.assertIsDisplayed().assertIsFocused().assertIsOff()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        setting.assertIsFocused().assertIsOn()
        compose.onNodeWithText("Off").assertIsSelected()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Subtitle timing · In sync").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("−0.25s").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("Subtitle timing · -0.25s earlier").assertIsDisplayed()
        assertEquals(-250L, f.controller.state.value.subtitleDelayMs)
        assertFalse(f.controller.state.value.preferences.options.subtitlesEnabled)
        assertEquals(1, f.engine.requests.size)
    }

    @Test fun previewCancelsWithoutSeekingAndOkCommitsAccumulatedStepsOnce() = withPlayer { f ->
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        press(KeyEvent.KEYCODE_BACK)
        assertTrue(f.engine.seeks.isEmpty())
        seek().assertIsFocused()
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        assertTrue(f.engine.seeks.isEmpty())
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(START_MS + 20_000L), f.engine.seeks)
    }

    @Test fun turningOffPreviewsRestoresImmediateRemoteSteps() = withPlayer { f ->
        compose.runOnIdle {
            f.controller.updatePreferences(f.controller.state.value.preferences.copy(seekPreviews = false))
        }
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntil(5_000) { f.engine.seeks.isNotEmpty() }
        assertEquals(listOf(START_MS + 10_000L), f.engine.seeks)
    }

    @Test fun theTimelineAloneLeavesQuicklyAfterASeek() = withPlayer { f ->
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        seek().assertIsDisplayed()
        compose.mainClock.advanceTimeBy(2_500)
        seek().assertDoesNotExist()
        compose.onNodeWithContentDescription("Show controls").assertExists()
    }

    @Test fun overlayLeavesByItselfWhilePlaying() = withPlayer { _ ->
        compose.mainClock.advanceTimeBy(2_500)
        seek().assertIsDisplayed() // five seconds when it was opened in full
        compose.mainClock.advanceTimeBy(3_000)
        seek().assertDoesNotExist()
    }

    @Test fun backHidesTheOverlayBeforeItLeavesPlayback() {
        var left = 0
        withPlayer(onLeave = { left++ }) { f ->
            press(KeyEvent.KEYCODE_BACK)
            compose.onNodeWithContentDescription("Show controls").assertExists()
            assertEquals(0, left)
            assertEquals(PlaybackPhase.PLAYING, f.controller.state.value.phase)
        }
    }

    @Test fun backWhileTheTimelineAloneIsShowingHidesItAndStaysInThePlayer() = withPlayer { f ->
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue(f.engine.seeks.isEmpty())
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntil(5_000) { f.engine.seeks.isNotEmpty() }
        seek().assertIsDisplayed()
        press(KeyEvent.KEYCODE_BACK)
        assertTrue("Back with a bar on screen takes the bar away; it does not leave", !compose.activity.isFinishing)
        seek().assertDoesNotExist()
        compose.onNodeWithContentDescription("Show controls").assertExists()
        // With nothing showing, Back leaves.
        press(KeyEvent.KEYCODE_BACK)
        assertTrue(compose.activity.isFinishing)
    }

    @Test fun settingsMenuIsANarrowSheetAndBackStepsOutOfIt() = withPlayer { f ->
        press(KeyEvent.KEYCODE_DPAD_UP); press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Playback settings").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("Playback speed · 1×").assertIsDisplayed().assertIsFocused()
        // A television menu has no closing buttons: Back does that.
        compose.onNodeWithText("Close").assertDoesNotExist()
        val row = compose.onNodeWithText("Playback speed · 1×").fetchSemanticsNode().boundsInRoot
        assertTrue("The menu starts at ${row.left / DENSITY}dp of 960dp", row.left >= 960 * .6f * DENSITY)
        // The longest menu a series has fits the screen: nothing is cut off at either end. (Episodes have their own
        // button in the strip, not a row in here.)
        compose.onAllNodesWithText("Episodes").assertCountEquals(1)
        listOf("Previous episode", "Stop playback").forEach { label ->
            val node = compose.onNodeWithText(label).assertIsDisplayed().fetchSemanticsNode()
            assertEquals("$label is fully on screen", node.size.height.toFloat(), node.boundsInRoot.height, .5f)
        }
        shot("05-settings")
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Picture · Fit").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("Fit").assertIsFocused()
        shot("06-settings-page")
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithText("Picture · Fit").assertIsFocused()
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithText("Playback speed · 1×").assertDoesNotExist()
        compose.waitUntil(5_000) { runCatching { compose.onNode(hasText("Playback settings") and hasClickAction()).assertIsFocused() }.isSuccess }
        assertEquals(PlaybackPhase.PLAYING, f.controller.state.value.phase)
    }

    @Test fun audioAndSubtitlesMenu() = withPlayer { f ->
        compose.runOnIdle { f.engine.emit(EngineEvent.Tracks(
            listOf(PlaybackTrack("a1", "English · 5.1", true, "en"), PlaybackTrack("a2", "Spanish · Stereo", false, "es")),
            listOf(PlaybackTrack("s1", "English", true, "en"), PlaybackTrack("s2", "English · SDH", false, "en"),
                PlaybackTrack("s3", "French", false, "fr"), PlaybackTrack("s4", "Spanish", false, "es")))) }
        press(KeyEvent.KEYCODE_DPAD_UP)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("Use system audio language").assertIsDisplayed()
        shot("07-audio-subtitles")
        press(KeyEvent.KEYCODE_BACK)
        compose.waitUntil(5_000) { runCatching { compose.onNode(hasText("Audio & subtitles") and hasClickAction()).assertIsFocused() }.isSuccess }
    }

    @Test fun loudnessEqualizationWorksWithTheRemoteAndExplainsPassthrough() = withPlayer { f ->
        compose.runOnIdle { f.engine.emit(EngineEvent.Tracks(
            listOf(PlaybackTrack("a1", "English · 5.1", true, "en", channels = 6)), emptyList())) }
        press(KeyEvent.KEYCODE_DPAD_UP)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        val row = compose.onNodeWithText("Loudness equalization")
        press(KeyEvent.KEYCODE_DPAD_DOWN) // Sound timing
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        row.assertIsFocused().assertIsDisplayed().assertIsOff()
        // The two-column TV menu must leave enough room to read the stereo trade-off before switching.
        for (text in listOf("Loudness equalization", "Surround plays in stereo.")) {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(text, substring = true, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            assertFalse("Truncated: $text", (0 until layout.lineCount).any { layout.isLineEllipsized(it) })
        }
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        row.assertIsFocused().assertIsOn()
        assertTrue(f.controller.state.value.preferences.options.clearerVoices)
        assertEquals(1, f.engine.requests.size)
        shot("tv-loudness-equalization")

        compose.runOnIdle { f.engine.emit(EngineEvent.Capabilities(false, Seekability.SEEKABLE, bitstreamAudio = true)) }
        row.assertIsNotEnabled()
        compose.onNodeWithText("Unavailable with audio passthrough.").assertIsDisplayed()
        compose.runOnIdle { f.engine.emit(EngineEvent.Capabilities(true, Seekability.SEEKABLE)) }
        row.assertIsEnabled().assertIsOn()
    }

    /**
     * Issue #44: subtitle timing, size and style sit above the subtitle tracks; Down at the end of the audio column
     * stays in it; a chip row is entered on its selected chip.
     */
    @Test fun audioAndSubtitlesKeepsEachColumnAndPutsTheSubtitleLookFirst() = withPlayer { f ->
        compose.runOnIdle { f.engine.emit(EngineEvent.Tracks(
            listOf(PlaybackTrack("a1", "English · 5.1", true, "en"), PlaybackTrack("a2", "Spanish · Stereo", false, "es")),
            (1..16).map { PlaybackTrack("s$it", "Track $it", it == 1, if (it % 2 == 0) "en" else "fr") })) }
        press(KeyEvent.KEYCODE_DPAD_UP)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        fun focused() = compose.onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull()?.let { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
                ?: node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString() }
        val trail = mutableListOf(focused())
        repeat(8) { press(KeyEvent.KEYCODE_DPAD_DOWN); trail += focused() }
        println("audio column trail: $trail")
        // The headings can be below the edge of the scroll viewport.
        val sizeTop = compose.onNodeWithText("Subtitle size").getUnclippedBoundsInRoot().top
        val tracksTop = compose.onNodeWithText("Subtitle tracks").getUnclippedBoundsInRoot().top
        assertTrue("size above the tracks", sizeTop < tracksTop)
        val last = trail.last()
        assertTrue("Down stays in the audio column: $trail", trail.takeLast(3).all { it == last } && last?.contains("Track") != true)
        // Into the subtitles column, then down to the size chips: the selected one (Device default) takes focus.
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        val right = mutableListOf(focused())
        repeat(6) { press(KeyEvent.KEYCODE_DPAD_DOWN); right += focused() }
        println("subtitles column trail: $right")
        assertTrue("entered the size row on its selected chip: $right", "Device default" in right)
    }

    @Test fun openingAndClosingAMenuFromAHiddenOverlayNeverPauses() = withPlayer { f ->
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithContentDescription("Show controls").assertExists()
        press(KeyEvent.KEYCODE_DPAD_UP) // the strip, timeline focused
        seek().assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_UP) // its actions
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("Use system audio language").assertIsDisplayed()
        press(KeyEvent.KEYCODE_BACK)
        compose.waitUntil(5_000) { runCatching { compose.onNode(hasText("Audio & subtitles") and hasClickAction()).assertIsFocused() }.isSuccess }
        assertEquals(0, f.engine.pauses)
        assertTrue(f.controller.state.value.playWhenReady)
        // Back from here hides the strip; it never brings a hidden strip up.
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithContentDescription("Show controls").assertExists()
        seek().assertDoesNotExist()
    }

    @Test fun endedCardTakesFocusAndOffersTheNextEpisode() = withPlayer { f ->
        compose.mainClock.advanceTimeBy(4_000) // the opening title card has long faded out when an episode ends
        compose.runOnIdle { f.engine.emit(EngineEvent.Ended) }
        compose.onNodeWithText("Next episode").assertIsDisplayed()
        seek().assertDoesNotExist()
        shot("08-ended")
    }

    @Test fun leavingTheAppOnTheCountdownCallsItOff() {
        var next = 0
        withPlayer(onNext = { next++ }) { f ->
            compose.mainClock.advanceTimeBy(4_000)
            compose.runOnIdle { f.engine.emit(EngineEvent.Ended) }
            compose.onNodeWithText("Playing in 10s").assertIsDisplayed()
            compose.mainClock.advanceTimeBy(2_000)
            compose.onNodeWithText("Playing in 8s").assertIsDisplayed()
            // The TV's Home button, then Kleer again a while later.
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            compose.mainClock.advanceTimeBy(30_000)
            assertEquals("Nothing is asked for while Kleer is out of sight", 0, next)
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            compose.waitForIdle()
            compose.onNodeWithText("Up next").assertIsDisplayed()
            compose.onNode(hasText("Next episode") and hasClickAction()).assertIsDisplayed().assertIsFocused()
            compose.onNode(hasText("Playing in", substring = true)).assertDoesNotExist()
            compose.mainClock.advanceTimeBy(15_000)
            assertEquals("Nothing starts by itself after coming back", 0, next)
            compose.onNode(hasText("Playing in", substring = true)).assertDoesNotExist()
            // The next episode is one press away.
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(1, next)
        }
    }

    @Test fun theCountdownStartsTheNextEpisodeWhenKleerStaysOnScreen() {
        var next = 0
        withPlayer(onNext = { next++ }) { f ->
            compose.mainClock.advanceTimeBy(4_000)
            compose.runOnIdle { f.engine.emit(EngineEvent.Ended) }
            compose.onNodeWithText("Playing in 10s").assertIsDisplayed()
            compose.mainClock.advanceTimeBy(10_500)
            assertEquals(1, next)
        }
    }

    @Test fun resumedPlaybackOffersStartOverInTheStrip() = withPlayer(resumeMs = START_MS) { f ->
        compose.onNodeWithText("Start over").assertIsDisplayed()
        seek().assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithText("Audio & subtitles").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT); press(KeyEvent.KEYCODE_DPAD_LEFT); press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithText("Start over").assertIsFocused()
        shot("09-start-over")
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(0L), f.engine.seeks)
        compose.onNodeWithText("Start over").assertDoesNotExist()
        seek().assertIsFocused()
    }

    private fun openEpisodes() {
        press(KeyEvent.KEYCODE_DPAD_UP); press(KeyEvent.KEYCODE_DPAD_LEFT); press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithText("Episodes").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntil(5_000) { runCatching { compose.onNodeWithText("3. Backseat Driver").assertIsFocused() }.isSuccess }
    }

    @Test fun theEpisodesButtonOpensEverySeasonWithThePlayingEpisodeFocused() = withPlayer { f ->
        openEpisodes()
        compose.onNodeWithText("Season 1").assertIsDisplayed().assertIsSelected()
        compose.onNodeWithText("Now playing").assertIsDisplayed()
        compose.onNodeWithText("2. Camera Shy").assertIsDisplayed()
        // A sheet on the right; the picture beside it is left as it is and keeps playing.
        val row = compose.onNodeWithText("3. Backseat Driver").fetchSemanticsNode().boundsInRoot
        assertTrue("The list starts at ${row.left / DENSITY}dp of 960dp", row.left >= 960 * .5f * DENSITY)
        assertEquals(0, f.engine.pauses)
        assertEquals(PlaybackPhase.PLAYING, f.controller.state.value.phase)
        shot("10-episodes")
        // Back closes it and focus is on the button that opened it.
        press(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithText("Season 1").assertDoesNotExist()
        compose.waitUntil(5_000) { runCatching { compose.onNode(hasText("Episodes") and hasClickAction()).assertIsFocused() }.isSuccess }
        assertEquals(PlaybackPhase.PLAYING, f.controller.state.value.phase)
    }

    @Test fun theRemoteWalksTheEpisodesAndPicksOneFromAnotherSeason() {
        val asked = mutableListOf<String>()
        withPlayer(onPlayEpisode = { asked += it }) { f ->
            openEpisodes()
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            compose.onNodeWithText("4. Call Me Red").assertIsFocused()
            press(KeyEvent.KEYCODE_DPAD_UP); press(KeyEvent.KEYCODE_DPAD_UP); press(KeyEvent.KEYCODE_DPAD_UP)
            compose.onNodeWithText("1. Pilot").assertIsFocused()
            // Up from a season's first episode is its chip, and the chips run left to right.
            press(KeyEvent.KEYCODE_DPAD_UP)
            compose.onNodeWithText("Season 1").assertIsFocused()
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            compose.onNodeWithText("Season 2").assertIsFocused()
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.mainClock.advanceTimeBy(600)
            compose.onNodeWithText("Season 2").assertIsSelected().assertIsFocused()
            compose.onNodeWithText("1. A Beautiful Day").assertIsDisplayed()
            compose.onNodeWithText("3. Backseat Driver").assertDoesNotExist()
            shot("11-another-season")
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            compose.onNodeWithText("1. A Beautiful Day").assertIsFocused()
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            compose.onNodeWithText("2. Blood Relations").assertIsFocused()
            // Up from the list returns to the season that is showing, not to the nearest chip.
            press(KeyEvent.KEYCODE_DPAD_UP); press(KeyEvent.KEYCODE_DPAD_UP)
            compose.onNodeWithText("Season 2").assertIsFocused()
            press(KeyEvent.KEYCODE_DPAD_DOWN); press(KeyEvent.KEYCODE_DPAD_DOWN)
            compose.onNodeWithText("2. Blood Relations").assertIsFocused()
            assertTrue("Walking the list never seeks or pauses", f.engine.seeks.isEmpty() && f.engine.pauses == 0)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(listOf("s2e2"), asked)
        }
    }

    @Test fun episodesThatHaveNotAiredAreSteppedOver() = withPlayer { _ ->
        openEpisodes()
        press(KeyEvent.KEYCODE_DPAD_UP); press(KeyEvent.KEYCODE_DPAD_UP); press(KeyEvent.KEYCODE_DPAD_UP)
        press(KeyEvent.KEYCODE_DPAD_RIGHT); press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.mainClock.advanceTimeBy(600)
        repeat(6) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        // Season 2's last two episodes are still to come: focus stops on the last one that can be played.
        compose.onNodeWithText("4. Open Water").assertIsFocused()
    }

    @Test fun aFilmHasNoEpisodesButton() = withPlayer(nextEpisodeLabel = null, seasons = emptyList()) { _ ->
        compose.onNodeWithText("Episodes").assertDoesNotExist()
        press(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithText("Audio & subtitles").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_LEFT) // nothing to its left
        compose.onNodeWithText("Audio & subtitles").assertIsFocused()
    }

    private fun seek() = compose.onNodeWithContentDescription("Seek position")
    private var skipLookups = 0

    /** The intro runs from 17:00 to 18:30; playback is at 17:42. */
    private val intro = SkipSegments(listOf(SkipSegment(SkipKind.INTRO, 17 * 60_000L, 18 * 60_000L + 30_000L)))

    @Test fun anUnseekableIntroLeavesOkFreeToPause() = withPlayer(skips = intro) { f ->
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Skip intro").assertIsDisplayed()
        compose.runOnIdle { f.engine.emit(EngineEvent.Capabilities(true, Seekability.UNSEEKABLE)) }
        compose.onNodeWithText("Skip intro").assertDoesNotExist()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(1, f.engine.pauses)
        assertTrue(f.engine.seeks.isEmpty())
        compose.runOnIdle { f.engine.emit(EngineEvent.Capabilities(true, Seekability.SEEKABLE)) }
        compose.onNodeWithText("Skip intro").assertIsDisplayed()
    }

    @Test fun anIntroCanStillBeSkippedAutomaticallyWhenSeekingBecomesAvailable() =
        withPlayer(skips = intro, introSkip = IntroSkipMode.AUTOMATIC, resumeMs = 17 * 60_000L - 500) { f ->
            compose.runOnIdle { f.engine.emit(EngineEvent.Capabilities(true, Seekability.UNSEEKABLE)) }
            // Playback continues for longer than the gap that would normally indicate a manual seek.
            repeat(8) {
                compose.runOnIdle {
                    f.engine.positionMs += 500
                    f.engine.emit(EngineEvent.PositionDiscontinuity)
                }
                compose.mainClock.advanceTimeBy(500)
            }
            assertTrue(f.engine.seeks.isEmpty())
            compose.onNodeWithText("Skip intro").assertDoesNotExist()
            compose.runOnIdle { f.engine.emit(EngineEvent.Capabilities(true, Seekability.SEEKABLE)) }
            compose.mainClock.advanceTimeBy(600)
            assertEquals(listOf(18 * 60_000L + 30_000L), f.engine.seeks)
            compose.onNodeWithText("Skipped intro").assertIsDisplayed()
        }

    @Test fun skipIntroShowsOverThePictureAndOkPressesIt() = withPlayer(skips = intro) { f ->
        press(KeyEvent.KEYCODE_DPAD_DOWN) // put the overlay away
        compose.onNodeWithText("Skip intro").assertIsDisplayed()
        seek().assertDoesNotExist()
        shot("20-skip-intro")
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(18 * 60_000L + 30_000L), f.engine.seeks)
        assertEquals("OK skipped; it did not pause", 0, f.engine.pauses)
        assertTrue(f.controller.state.value.playWhenReady)
        compose.mainClock.advanceTimeBy(1_500)
        compose.onNodeWithText("Skip intro").assertDoesNotExist()
        // Past the intro, OK is play/pause again.
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(1, f.engine.pauses)
    }

    @Test fun withTheControlsUpSkipIntroIsOneUpFromTheTimeline() = withPlayer(skips = intro) { f ->
        seek().assertIsFocused()
        compose.onNodeWithText("Skip intro").assertIsDisplayed()
        shot("21-skip-intro-in-strip")
        press(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithText("Skip intro").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT) // the other actions are still beside it
        compose.onNodeWithText("Next episode").assertExists()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithText("Skip intro").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(18 * 60_000L + 30_000L), f.engine.seeks)
        compose.mainClock.advanceTimeBy(1_500)
        compose.onNodeWithText("Skip intro").assertDoesNotExist()
        seek().assertIsFocused()
    }

    @Test fun focusReturnsToTheTimelineWhenTheIntroEndsUnderIt() = withPlayer(skips = intro) { f ->
        press(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithText("Skip intro").assertIsFocused()
        compose.runOnIdle { f.engine.positionMs = 18 * 60_000L + 29_500L; f.engine.emit(EngineEvent.PositionDiscontinuity) }
        compose.mainClock.advanceTimeBy(1_200)
        compose.onNodeWithText("Skip intro").assertDoesNotExist()
        seek().assertIsFocused()
    }

    @Test fun backPutsSkipIntroAwayAndOkPausesAgain() = withPlayer(skips = intro) { f ->
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Skip intro").assertIsDisplayed()
        press(KeyEvent.KEYCODE_BACK)
        compose.mainClock.advanceTimeBy(600)
        compose.onNodeWithText("Skip intro").assertDoesNotExist()
        assertEquals(PlaybackPhase.PLAYING, f.controller.state.value.phase)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(1, f.engine.pauses)
        assertTrue(f.engine.seeks.isEmpty())
    }

    @Test fun skipIntroTurnedOffLooksNothingUp() = withPlayer(skips = intro) { f ->
        compose.runOnIdle { f.controller.updatePreferences(f.controller.state.value.preferences.copy(skipIntros = IntroSkipMode.OFF)) }
        compose.mainClock.advanceTimeBy(600)
        compose.onNodeWithText("Skip intro").assertDoesNotExist()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Skip intro").assertDoesNotExist()
        // The choice is in Playback settings; a press moves to the next one, which brings the button back.
        press(KeyEvent.KEYCODE_DPAD_UP)
        press(KeyEvent.KEYCODE_DPAD_UP)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Playback settings").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.mainClock.advanceTimeBy(600)
        compose.onNodeWithText("Intros and recaps · Off").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(IntroSkipMode.BUTTON, f.controller.state.value.preferences.skipIntros)
        compose.onNodeWithText("Intros and recaps · Show a Skip button").assertIsDisplayed().performClick()
        assertEquals(IntroSkipMode.AUTOMATIC, f.controller.state.value.preferences.skipIntros)
        compose.onNodeWithText("Intros and recaps · Skip by themselves").assertIsDisplayed()
    }

    /** The settings menu: one switch style for toggles, its own icons, and a sleep timer page that shows its choice. */
    @Test fun sleepTimerPageMarksTheRunningLengthAndOffWhenNoneRuns() = withPlayer(skips = intro) { f ->
        compose.runOnIdle { f.controller.updatePreferences(f.controller.state.value.preferences.copy(skipIntros = IntroSkipMode.OFF)) }
        compose.mainClock.advanceTimeBy(600)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_UP)
        press(KeyEvent.KEYCODE_DPAD_UP)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithText("Playback settings").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.mainClock.advanceTimeBy(600)
        // Playback details is a switch, not "· On/Off" text; Intros and recaps has three choices, so it names its own.
        compose.onNode(hasText("Playback details") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Intros and recaps · Off").assertExists()
        compose.onNode(hasText("Playback details", substring = true) and hasText("·", substring = true)).assertDoesNotExist()
        shot("settings-menu")
        compose.onNodeWithText("Sleep timer · Off").performScrollTo().performClick()
        compose.mainClock.advanceTimeBy(600)
        // No timer: Off is the checked, focused choice; there is no separate "Turn timer off".
        compose.onNodeWithText("Off").assertIsSelected().assertIsFocused()
        compose.onNodeWithText("Turn timer off").assertDoesNotExist()
        compose.onNodeWithText("30 minutes").assertIsNotSelected().performClick()
        compose.mainClock.advanceTimeBy(600)
        assertEquals(30 * 60_000L, f.controller.sleepTimer.chosenMs.value)
        compose.onNodeWithText("Sleep timer · 30m left").performScrollTo().performClick()
        compose.mainClock.advanceTimeBy(600)
        compose.onNodeWithText("30 minutes").assertIsSelected().assertIsFocused()
        compose.onNodeWithText("30m left").assertIsDisplayed()
        compose.onNodeWithText("Off").assertIsNotSelected()
        shot("sleep-timer-running")
        compose.onNodeWithText("Off").performClick()
        assertNull(f.controller.sleepTimer.remainingMs.value)
    }

    /** Skip by themselves: playback that is in the intro jumps past it, with a quiet note in the button's place. */
    @Test fun introsSkippedByThemselvesJumpOnceWithAQuietNote() = withPlayer(skips = intro, introSkip = IntroSkipMode.AUTOMATIC) { f ->
        compose.mainClock.advanceTimeBy(600)
        assertEquals("The same jump as the button", listOf(18 * 60_000L + 30_000L), f.engine.seeks)
        compose.onNodeWithText("Skipped intro").assertIsDisplayed()
        compose.onNodeWithText("Skip intro").assertDoesNotExist()
        // Words only: the timeline keeps focus and OK keeps its job.
        seek().assertIsFocused()
        compose.onAllNodes(isFocused() and hasText("Skipped intro")).assertCountEquals(0)
        press(KeyEvent.KEYCODE_DPAD_DOWN) // put the overlay away; the note stays where the button would be
        compose.onNodeWithText("Skipped intro").assertIsDisplayed()
        shot("22-skipped-intro")
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals("OK pauses, as with nothing over the picture", 1, f.engine.pauses)
        compose.mainClock.advanceTimeBy(AutoSkipper.NOTE_MS + 500)
        compose.onNodeWithText("Skipped intro").assertDoesNotExist()
        assertEquals(1, f.engine.seeks.size)
    }

    @Test fun goingBackIntoAnIntroSkippedByItselfOffersTheButton() = withPlayer(skips = intro, introSkip = IntroSkipMode.AUTOMATIC) { f ->
        compose.mainClock.advanceTimeBy(600)
        assertEquals(listOf(18 * 60_000L + 30_000L), f.engine.seeks)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.runOnIdle { f.controller.seekTo(17 * 60_000L + 10_000L) } // the viewer goes back to watch it
        compose.mainClock.advanceTimeBy(1_500)
        assertEquals("No second jump", listOf(18 * 60_000L + 30_000L, 17 * 60_000L + 10_000L), f.engine.seeks)
        compose.onNodeWithText("Skip intro").assertIsDisplayed()
        // The note would sit in the button's place: it gives way while the button is up.
        compose.onNodeWithText("Skipped intro").assertDoesNotExist()
    }

    /** A recap straight into the intro: both are skipped, one after the other, and the note names the last. */
    @Test fun aRecapStraightIntoTheIntroAreBothSkippedByThemselves() = withPlayer(introSkip = IntroSkipMode.AUTOMATIC,
        resumeMs = 17 * 60_000L + 5_000L, skips = SkipSegments(listOf(SkipSegment(SkipKind.RECAP, 17 * 60_000L, 17 * 60_000L + 50_000L),
            SkipSegment(SkipKind.INTRO, 17 * 60_000L + 50_000L, 19 * 60_000L)))) { f ->
        compose.mainClock.advanceTimeBy(1_200)
        assertEquals(listOf(17 * 60_000L + 50_000L, 19 * 60_000L), f.engine.seeks)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Skipped intro").assertIsDisplayed()
        compose.onNodeWithText("Skip intro").assertDoesNotExist()
        compose.onNodeWithText("Skip recap").assertDoesNotExist()
    }

    /** Picking "Skip by themselves" while the intro plays does not jump: the viewer is watching it; the button stays. */
    @Test fun switchingToSkipByThemselvesDuringTheIntroDoesNotJump() = withPlayer(skips = intro) { f ->
        compose.mainClock.advanceTimeBy(600)
        compose.runOnIdle { f.controller.updatePreferences(f.controller.state.value.preferences.copy(skipIntros = IntroSkipMode.AUTOMATIC)) }
        compose.mainClock.advanceTimeBy(1_200)
        assertTrue("No jump under the menu", f.engine.seeks.isEmpty())
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Skip intro").assertIsDisplayed()
        compose.onNodeWithText("Skipped intro").assertDoesNotExist()
        // Round through Off and back, as the row does: still the viewer's intro.
        compose.runOnIdle { f.controller.updatePreferences(f.controller.state.value.preferences.copy(skipIntros = IntroSkipMode.OFF)) }
        compose.mainClock.advanceTimeBy(600)
        compose.runOnIdle { f.controller.updatePreferences(f.controller.state.value.preferences.copy(skipIntros = IntroSkipMode.AUTOMATIC)) }
        compose.mainClock.advanceTimeBy(1_200)
        assertTrue(f.engine.seeks.isEmpty())
    }

    /** Nothing jumps while paused or buffering; playing on inside the part is a resume there, which skips it. */
    @Test fun noJumpWhilePausedOrBufferingOnlyOncePlaying() = withPlayer(skips = intro, introSkip = IntroSkipMode.AUTOMATIC,
        resumeMs = 16 * 60_000L + 59_000L) { f ->
        compose.mainClock.advanceTimeBy(600)
        assertTrue(f.engine.seeks.isEmpty())
        compose.runOnIdle { f.engine.emit(EngineEvent.Paused) }
        compose.runOnIdle { f.engine.positionMs = 17 * 60_000L + 500L; f.engine.emit(EngineEvent.PositionDiscontinuity) }
        compose.mainClock.advanceTimeBy(1_200)
        assertTrue("Paused: no jump", f.engine.seeks.isEmpty())
        compose.runOnIdle { f.engine.emit(EngineEvent.Buffering) }
        compose.mainClock.advanceTimeBy(1_200)
        assertTrue("Buffering: no jump", f.engine.seeks.isEmpty())
        compose.runOnIdle { f.engine.emit(EngineEvent.Playing) }
        compose.mainClock.advanceTimeBy(1_200)
        assertEquals(listOf(18 * 60_000L + 30_000L), f.engine.seeks)
    }

    @Test fun theCreditsAreNotSkippedByThemselves() = withPlayer(introSkip = IntroSkipMode.AUTOMATIC,
        skips = SkipSegments(emptyList(), creditsStartMs = 17 * 60_000L)) { f ->
        compose.mainClock.advanceTimeBy(1_500)
        assertTrue(f.engine.seeks.isEmpty())
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Next episode").assertIsDisplayed()
        compose.onNodeWithText("Skipped intro").assertDoesNotExist()
    }

    @Test fun creditsTimingFromTheDatabasesOffersTheNextEpisodeEarly() = withPlayer(
        skips = SkipSegments(emptyList(), creditsStartMs = 17 * 60_000L)) { _ ->
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Next episode").assertIsDisplayed()
    }

    /** Issue #46 (Robert's choice): during the credits OK presses Next episode, like Skip intro; it does not pause. */
    @Test fun okDuringTheCreditsPlaysTheNextEpisode() {
        var next = 0
        withPlayer(onNext = { next++ }, skips = SkipSegments(emptyList(), creditsStartMs = 17 * 60_000L)) { f ->
            press(KeyEvent.KEYCODE_DPAD_DOWN) // Down on the timeline puts the overlay away; the chip stays over the picture.
            compose.onNodeWithContentDescription("Show controls").assertExists()
            compose.onNodeWithText("Next episode").assertIsDisplayed()
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(1, next)
            assertEquals(0, f.engine.pauses)
        }
    }

    /**
     * Left paused long enough, the TV lets the player go (parked: artwork behind the paused controls). OK then plays:
     * the same source starts again at the same place behind the loading screen. The key comes up a moment after it went
     * down, by when focus has moved to the loading screen's Cancel; that release is the end of the Play press and must
     * not also press Cancel, which leaves for the source list (Robert's report of 2026-12-06).
     */
    @Test fun playOnAParkedPlayerStartsTheSameSourceAndStaysInThePlayer() {
        var left = 0
        withPlayer(resumeMs = START_MS, onLeave = { left++ }) { f ->
            press(KeyEvent.KEYCODE_DPAD_CENTER) // pause
            assertFalse(f.controller.state.value.playWhenReady)
            compose.runOnIdle { f.engine.startPlaying = false; f.controller.park() }
            compose.waitForIdle()
            assertTrue(f.controller.state.value.parked)
            seek().assertIsFocused()
            shot("10-parked")
            val before = f.engine.requests.size
            pressAndRelease(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.onNodeWithText("Loading…").assertIsDisplayed()
            compose.onNodeWithText("Cancel").assertIsFocused()
            shot("11-parked-resuming")
            assertEquals("Play on a parked player never leaves for the source list", 0, left)
            assertEquals(before + 1, f.engine.requests.size)
            val restart = f.engine.requests.last()
            assertEquals("https://fixture.invalid/video", restart.selection.stream.payload["url"]?.toString()?.trim('"'))
            assertTrue("Starts where it was paused", restart.resumeMs >= START_MS)
            // The picture arrives: playing again, still in the player.
            compose.runOnIdle { f.engine.emit(EngineEvent.Playing) }
            compose.mainClock.advanceTimeBy(2_000)
            assertEquals(PlaybackPhase.PLAYING, f.controller.state.value.phase)
            assertEquals(0, left)
        }
    }

    /** The controller's clock, moved by hand: how long a pause lasted. */
    private var now = 1_000_000L

    /** Rewind when resuming: Play after a minute or more of pause steps back a few seconds first, once. */
    /**
     * The player is still there after a long pause: Play carries on where it is, from what is buffered. A step back
     * would throw the buffer away (no back buffer) and make the viewer wait; the rewind is only for starts.
     */
    @Test fun playAfterALongPauseWithThePlayerStillThereDoesNotStepBack() = withPlayer(resumeMs = START_MS) { f ->
        playOnFor(f, 60_000)
        press(KeyEvent.KEYCODE_DPAD_CENTER) // pause
        assertFalse(f.controller.state.value.playWhenReady)
        now += 61_000
        press(KeyEvent.KEYCODE_DPAD_CENTER) // play
        assertTrue(f.engine.seeks.isEmpty())
        assertEquals(PlaybackPhase.PLAYING, f.controller.state.value.phase)
        assertNull(f.controller.state.value.rewoundFromMs)
    }

    /** Pressing play just after the start (here, the resumed place): nothing to catch up on yet. */
    @Test fun playAfterALongPauseRightAfterTheStartDoesNotStepBack() = withPlayer(resumeMs = START_MS) { f ->
        press(KeyEvent.KEYCODE_DPAD_CENTER) // pause
        now += 61_000
        press(KeyEvent.KEYCODE_DPAD_CENTER) // play
        assertTrue(f.engine.seeks.isEmpty())
    }

    /** Playback moves on by [ms] from the resumed place, as if watched. */
    private fun playOnFor(f: Fixture, ms: Long) {
        compose.runOnIdle { f.engine.positionMs = START_MS + ms; f.engine.emit(EngineEvent.PositionDiscontinuity) }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
    }

    /**
     * Paused long enough that the TV let the player go: Play starts the same source again, already a few seconds back
     * (one start, no second seek), still in the player and not the source list (Robert's report of 2026-12-06).
     */
    @Test fun playOnAPlayerParkedAfterALongPauseStartsAFewSecondsBack() {
        var left = 0
        withPlayer(resumeMs = START_MS, onLeave = { left++ }) { f ->
            playOnFor(f, 60_000)
            press(KeyEvent.KEYCODE_DPAD_CENTER) // pause
            compose.runOnIdle { f.engine.startPlaying = false; f.controller.park() }
            compose.waitForIdle()
            now += 10 * 60_000L
            val before = f.engine.requests.size
            pressAndRelease(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.onNodeWithText("Cancel").assertIsFocused()
            assertEquals(0, left)
            assertEquals(before + 1, f.engine.requests.size)
            assertEquals(PLAYED_MS - 5_000L, f.engine.requests.last().resumeMs)
            assertTrue("No second seek", f.engine.seeks.isEmpty())
            compose.runOnIdle { f.engine.emit(EngineEvent.Playing) }
            compose.mainClock.advanceTimeBy(2_000)
            assertEquals(PlaybackPhase.PLAYING, f.controller.state.value.phase)
            assertEquals("Resumed from tells the real start", PLAYED_MS - 5_000L, f.controller.state.value.startedFromMs)
            // The strip offers "Start over"; its focus hint, "Resumed from …", is read from startedFromMs (checked above).
            compose.onNodeWithText("Start over").assertExists()
            assertEquals(0, left)
        }
    }

    @Test fun cancelOnTheLoadingScreenStillLeavesWhenPressedThere() {
        var left = 0
        withPlayer(resumeMs = START_MS, onLeave = { left++ }) { f ->
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.runOnIdle { f.engine.startPlaying = false; f.controller.park() }
            compose.waitForIdle()
            pressAndRelease(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.onNodeWithText("Cancel").assertIsFocused()
            assertEquals(0, left)
            // A second OK right behind the first (a double press on Play) is not a decision to cancel either.
            pressAndRelease(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(0, left)
            compose.mainClock.advanceTimeBy(CancelGuardMs + 100)
            pressAndRelease(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(1, left)
        }
    }

    /** A real remote: the key comes up a frame or more after it went down, after focus may have moved. */
    private fun pressAndRelease(key: Int) {
        val at = android.os.SystemClock.uptimeMillis()
        compose.runOnIdle { compose.activity.dispatchKeyEvent(KeyEvent(at, at, KeyEvent.ACTION_DOWN, key, 0)) }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(120)
        compose.runOnIdle {
            val up = android.os.SystemClock.uptimeMillis()
            compose.activity.dispatchKeyEvent(KeyEvent(at, up, KeyEvent.ACTION_UP, key, 0))
        }
        compose.waitForIdle()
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
        File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun press(key: Int) {
        val at = android.os.SystemClock.uptimeMillis()
        compose.runOnIdle {
            compose.activity.dispatchKeyEvent(KeyEvent(at, at, KeyEvent.ACTION_DOWN, key, 0))
            // Released at once, like a quick tap: before the frame in which focus could move.
            compose.activity.dispatchKeyEvent(KeyEvent(at, at, KeyEvent.ACTION_UP, key, 0))
        }
        compose.waitForIdle()
    }

    private class Fixture(val controller: PlaybackController, val engine: Engine)

    private fun withPlayer(nextEpisodeLabel: String? = "S1 · E4 · Call Me Red", resumeMs: Long = 0, onLeave: () -> Unit = {},
        onNext: () -> Unit = {}, seasons: List<app.kleer.browse.PlayerSeason> = fixtureSeasons(),
        onPlayEpisode: (String) -> Unit = {}, skips: SkipSegments? = null, introSkip: IntroSkipMode = IntroSkipMode.BUTTON,
        test: (Fixture) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val engine = Engine()
        lateinit var controller: PlaybackController
        compose.runOnUiThread {
            controller = PlaybackController(scope, { engine }, { CoreCommandResult.Success }, clock = { now })
            controller.updatePreferences(controller.state.value.preferences.copy(skipIntros = introSkip))
            controller.play(SelectedStream("series", "tv-fixture", StreamDescriptor("fixture",
                buildJsonObject { put("url", "https://fixture.invalid/video") }), resumeMs, "tv-fixture-show"))
        }
        try {
            lateinit var inputMode: InputModeManager
            compose.setContent {
                inputMode = LocalInputModeManager.current
                KleerTheme(true) {
                    PlayerScreen(controller, onLeave, television = true, stripOnStart = true, title = "Dexter: Resurrection",
                        episodeLabel = "S1 · E3 · Backseat Driver", nextEpisodeLabel = nextEpisodeLabel, onNextEpisode = onNext,
                        autoLandscape = false,
                        seasons = seasons, previousEpisodeLabel = "S1 · E2 · Camera Shy", onPlayEpisode = onPlayEpisode,
                        skipLookup = skips?.let { SkipLookup("tt1234567", 1, 3) }, findSkips = { _, _ -> skipLookups++; skips!! })
                }
            }
            // A television is never in touch mode. Robolectric's window starts in it, and there a control that loses
            // focus takes the whole view's focus with it, which no remote-driven screen ever sees.
            compose.runOnIdle { assertTrue(inputMode.requestInputMode(InputMode.Keyboard)) }
            compose.waitUntil(5_000) { inputMode.inputMode == InputMode.Keyboard }
            compose.waitForIdle()
            // A bright stand-in for the picture, so the screenshots show the overlay over something.
            compose.runOnIdle {
                fun find(view: View): PlayerView? = when (view) {
                    is PlayerView -> view
                    is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { find(view.getChildAt(it)) }
                    else -> null
                }
                find(compose.activity.window.decorView)?.foreground = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    intArrayOf(0xFF2F6FB5.toInt(), 0xFFE9D8A6.toInt(), 0xFFB5532F.toInt()))
            }
            test(Fixture(controller, engine))
        } finally {
            compose.runOnUiThread { controller.stop(); scope.cancel() }
        }
    }

    /**
     * A TV changing display mode for the video holds its start: the first frame is on screen, paused, and the engine
     * reports buffering until the mode has settled. The loading screen covers all of it, so the viewer sees one screen
     * from Play to moving picture: no frozen frame under a "Buffering…" chip, no controls, no second spinner.
     */
    @Test fun aHeldStartKeepsTheLoadingScreenUntilThePictureMoves() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val engine = Engine(startPlaying = false)
        lateinit var controller: PlaybackController
        compose.runOnUiThread {
            controller = PlaybackController(scope, { engine }, { CoreCommandResult.Success })
            controller.play(SelectedStream("series", "tv-fixture", StreamDescriptor("fixture",
                buildJsonObject { put("url", "https://fixture.invalid/video") }), 0, "tv-fixture-show"))
        }
        try {
            compose.mainClock.autoAdvance = false
            compose.setContent {
                KleerTheme(true) {
                    PlayerScreen(controller, {}, television = true, title = "Dexter: Resurrection",
                        episodeLabel = "S1 · E3 · Backseat Driver", autoLandscape = false)
                }
            }
            compose.waitForIdle()
            compose.onNodeWithText("Loading…").assertIsDisplayed()
            // The first frame arrives while the start is held.
            val picture = FirstFramePlayer()
            compose.runOnIdle { playerView()!!.player = picture }
            compose.mainClock.advanceTimeBy(300)
            compose.runOnIdle { picture.renderFirstFrame() }
            compose.mainClock.advanceTimeBy(2_000)
            assertEquals(PlaybackPhase.BUFFERING, controller.state.value.phase)
            compose.onNodeWithText("Loading…").assertIsDisplayed()
            compose.onNodeWithText("Dexter: Resurrection").assertIsDisplayed()
            compose.onNodeWithText("Cancel").assertIsDisplayed()
            compose.onNodeWithText("Buffering…").assertDoesNotExist()
            seek().assertDoesNotExist()
            shot("09-held-start")
            // The mode has settled and the video plays: the loading screen fades into the picture.
            compose.runOnIdle { engine.emit(EngineEvent.Playing) }
            compose.mainClock.advanceTimeBy(1_500)
            compose.onNodeWithText("Loading…").assertDoesNotExist()
            compose.onNodeWithText("Cancel").assertDoesNotExist()
            // A fresh start: the picture comes in clear, without the strip over it (issue #72); any key brings it.
            seek().assertDoesNotExist()
            compose.onNodeWithContentDescription("Show controls").assertExists()
        } finally {
            compose.runOnUiThread { controller.stop(); scope.cancel() }
        }
    }

    private fun playerView(): PlayerView? {
        fun find(view: View): PlayerView? = when (view) {
            is PlayerView -> view
            is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { find(view.getChildAt(it)) }
            else -> null
        }
        return find(compose.activity.window.decorView)
    }

    /** Stands in for Media3's player on the view, only to say that the first frame has been drawn. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private class FirstFramePlayer : androidx.media3.common.SimpleBasePlayer(android.os.Looper.getMainLooper()) {
        private var firstFrame = false
        override fun getState(): State = State.Builder()
            .setAvailableCommands(androidx.media3.common.Player.Commands.Builder().addAllCommands().build())
            .setNewlyRenderedFirstFrame(firstFrame).build()
        fun renderFirstFrame() { firstFrame = true; invalidateState(); firstFrame = false }
        override fun handleSetVideoOutput(videoOutput: Any) = com.google.common.util.concurrent.Futures.immediateVoidFuture()
        override fun handleClearVideoOutput(videoOutput: Any?) = com.google.common.util.concurrent.Futures.immediateVoidFuture()
    }

    private class Engine(var startPlaying: Boolean = true) : PlaybackEngine {
        val requests = mutableListOf<PlaybackRequest>()
        var emit: (EngineEvent) -> Unit = {}
        val seeks = mutableListOf<Long>()
        var pauses = 0
        @Volatile var insetPx = -1
        override fun setSubtitleInset(px: Int) { insetPx = px }
        override val durationMs = 52 * 60_000L
        override var positionMs = START_MS
        override val bufferedPositionMs get() = positionMs + 90_000L
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
            emit = listener
            requests += request
            if (request.resumeMs > 0) positionMs = request.resumeMs
            listener(EngineEvent.Capabilities(true, Seekability.SEEKABLE))
            listener(if (startPlaying) EngineEvent.Playing else EngineEvent.Buffering)
        }
        override fun play() { emit(EngineEvent.Playing) }
        override fun pause() { pauses++; emit(EngineEvent.Paused) }
        override fun seekTo(positionMs: Long) { seeks += positionMs; this.positionMs = positionMs }
        override fun selectAudio(trackId: String) {}
        override fun selectSubtitle(trackId: String?) {}
        override fun setSubtitleDelay(delayMs: Long) { emit(EngineEvent.SubtitleStatus(loading = false, delayMs = delayMs)) }
        @Volatile var moments = 0
        @Volatile var momentEnds = 0
        override fun showSubtitlesForAMoment(ended: () -> Unit): Boolean { moments++; return true }
        override fun endSubtitlesForAMoment() { momentEnds++ }
        override fun release() {}
    }

    private companion object {
        const val DENSITY = 2f // xhdpi
        const val START_MS = 17 * 60_000L + 42_000L
        /** A minute watched after [START_MS]. */
        const val PLAYED_MS = START_MS + 60_000L
    }
}
