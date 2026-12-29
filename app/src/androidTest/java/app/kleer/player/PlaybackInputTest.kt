package app.kleer.player

import android.app.Dialog
import android.os.SystemClock
import android.widget.TextView
import android.text.format.DateFormat
import android.view.InputDevice
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import app.kleer.browse.PlayerEpisode
import app.kleer.browse.PlayerSeason
import app.kleer.core.*
import app.kleer.playback.*
import app.kleer.ui.KleerTheme
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Actual Compose/Android input, real controller, fake media boundary; no decoder or JNI needed. */
@OptIn(ExperimentalComposeUiApi::class)
class PlaybackInputTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var inputModeManager: InputModeManager

    @Test fun nativeRepeatsPreviewAndMatchingUpSeeksAndReportsExactlyOnce() = withPlayer(keyboard = true) { f ->
        seek().performScrollTo().assertIsDisplayed().performSemanticsAction(SemanticsActions.RequestFocus)
        val at = SystemClock.uptimeMillis() - 4_000
        compose.runOnIdle {
            native(at, at, KeyEvent.ACTION_DOWN)
            native(at, at, KeyEvent.ACTION_DOWN) // duplicate initial DOWN must not add a step
            native(at, at + 249, KeyEvent.ACTION_DOWN, repeat = 1)
            native(at, at + 250, KeyEvent.ACTION_DOWN, repeat = 2)
            for ((index, offset) in listOf(1_000L, 1_700L, 2_400L, 3_000L).withIndex()) {
                native(at, at + offset, KeyEvent.ACTION_DOWN, repeat = index + 3)
            }
        }
        assertProgress(220_000, f.engine.durationMs)
        assertTrue(f.engine.seeks.isEmpty())
        assertTrue(f.seekReports().isEmpty())
        // Neither a different device nor a stale physical press owns this preview.
        compose.runOnIdle {
            native(at, at + 3_010, KeyEvent.ACTION_UP, device = 8)
            // Compose 1.7.6 tracks pressed keyCode only, before target preview callbacks.
            // Re-arm that tracker with a duplicate original DOWN, which the adapter must ignore.
            native(at, at + 3_011, KeyEvent.ACTION_DOWN)
        }
        assertProgress(220_000, f.engine.durationMs)
        assertTrue(f.engine.seeks.isEmpty())
        assertTrue(f.seekReports().isEmpty())
        compose.runOnIdle {
            native(at - 1, at + 3_020, KeyEvent.ACTION_UP)
            native(at, at + 3_021, KeyEvent.ACTION_DOWN)
        }
        assertProgress(220_000, f.engine.durationMs)
        assertTrue(f.engine.seeks.isEmpty())
        assertTrue(f.seekReports().isEmpty())
        compose.runOnIdle {
            native(at, at + 3_030, KeyEvent.ACTION_UP)
            native(at, at + 3_031, KeyEvent.ACTION_UP)
        }
        compose.waitUntil(5_000) { f.seekReports().size == 1 }
        assertEquals(listOf(220_000L), f.engine.seeks.toList())
        assertEquals(220_000L, f.seekReports().single().positionMs)
        assertEquals(0, f.engine.pauses)
    }

    @Test fun focusWindowAndLifecycleLossCancelTheOwnedPress() = withPlayer(keyboard = true) { f ->
        var press = beginPress()
        // The centre transport is hidden during a preview. Move focus to another visible control.
        compose.onNodeWithText("Audio & subtitles").assertIsDisplayed().performSemanticsAction(SemanticsActions.RequestFocus)
        endPress(press)
        assertNoSeek(f)

        press = beginPress()
        lateinit var focusDialog: Dialog
        compose.runOnIdle {
            focusDialog = Dialog(compose.activity).apply {
                setContentView(TextView(compose.activity).apply { text = "Window focus probe" })
                show()
            }
        }
        try {
            // Real WindowManager focus changes update AttachInfo and notify ViewTreeObserver.
            compose.waitUntil(5_000) { !compose.activity.window.decorView.hasWindowFocus() }
            assertProgress(50_000, f.engine.durationMs)
        } finally {
            compose.runOnIdle { focusDialog.dismiss() }
        }
        compose.waitUntil(5_000) { compose.activity.window.decorView.hasWindowFocus() }
        endPress(press)
        assertNoSeek(f)

        press = beginPress()
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        endPress(press)
        assertNoSeek(f)
        // A fresh input after cancellation still works.
        press = beginPress()
        endPress(press)
        compose.waitUntil(5_000) { f.engine.seeks.size == 1 }
        assertEquals(listOf(60_000L), f.engine.seeks.toList())
    }

    @Test fun sourceSettingsCapabilityTerminalAndDisposalChangesDiscardPreview() = withPlayer(keyboard = true) { f ->
        fun assertPreviewDiscarded() {
            compose.waitForIdle()
            assertTrue(f.engines.all { it.seeks.isEmpty() })
            // A source's first progress report uses Seek even if it is just the final flush on replacement.
            // Neither that flush nor a periodic report may use the preview position.
            val reports = f.commands.filterIsInstance<CoreCommand.ReportPlayback>()
            assertTrue(reports.all { it.positionMs == f.engine.request.resumeMs })
        }
        // Both generations reach the same phase. No seek bar is available while resolving.
        var press = beginPress()
        val old = f.engine
        val generation = f.controller.state.value.sourceGeneration
        compose.runOnIdle { f.controller.play(selection("replacement")) }
        compose.waitUntil(5_000) { f.engines.size == 2 }
        compose.runOnIdle {
            assertEquals(PlaybackPhase.PLAYING, f.controller.state.value.phase)
            assertTrue(f.controller.state.value.sourceGeneration > generation)
        }
        endPress(press)
        assertTrue(old.seeks.isEmpty())
        assertEquals(old.request.resumeMs, f.seekReports().first().positionMs)
        assertPreviewDiscarded()

        press = beginPress()
        compose.runOnIdle { f.controller.updatePreferences(f.controller.state.value.preferences.copy(seekStepMs = 20_000)) }
        endPress(press)
        assertPreviewDiscarded()

        press = beginPress()
        settings().performScrollTo().performClick()
        compose.onNodeWithText("Picture · Fit").performScrollTo().assertIsDisplayed().performClick()
        reveal(compose.onNodeWithText("Crop")).performClick()
        reveal(compose.onNodeWithText("Close")).performClick()
        endPress(press)
        assertPreviewDiscarded()

        press = beginPress()
        compose.runOnIdle { f.engine.listener(EngineEvent.Capabilities(true, Seekability.UNSEEKABLE)) }
        endPress(press)
        assertPreviewDiscarded()
        compose.runOnIdle { f.engine.listener(EngineEvent.Capabilities(true, Seekability.SEEKABLE)) }

        press = beginPress()
        compose.runOnIdle { f.visible = false }
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("Seek position").fetchSemanticsNodes().isEmpty() }
        compose.runOnIdle { f.visible = true }
        seek().assertExists()
        endPress(press)
        assertPreviewDiscarded()

        press = beginPress()
        val ended = f.engine
        compose.runOnIdle { ended.listener(EngineEvent.Ended) }
        endPress(press)
        assertPreviewDiscarded()
        assertEquals(2, f.seekReports().size)
    }

    @Test fun touchCancelDiscardsPreviewAndSuccessfulDragCommitsOnce() = withPlayer { f ->
        seek().performScrollTo().assertIsDisplayed().performTouchInput {
            down(Offset(width * .2f, centerY))
            moveTo(Offset(width * .8f, centerY), delayMillis = 100)
        }
        assertTrue(f.engine.seeks.isEmpty())
        assertTrue(f.seekReports().isEmpty())
        seek().performTouchInput { cancel() }
        assertNoSeek(f)
        assertProgress(50_000, f.engine.durationMs)

        seek().assertIsDisplayed().performTouchInput {
            down(Offset(width * .2f, centerY))
            moveTo(Offset(width * .8f, centerY), delayMillis = 100)
        }
        assertTrue(f.engine.seeks.isEmpty())
        seek().performTouchInput { up() }
        compose.waitUntil(5_000) { f.seekReports().size == 1 }
        assertEquals(1, f.engine.seeks.size)
        assertTrue("drag ends near 80%, got ${f.engine.seeks.single()}", f.engine.seeks.single() in 450_000L..510_000L)
        assertEquals(f.engine.seeks.single(), f.seekReports().single().positionMs)
    }

    @Test fun liftingTheFingerAboveTheTrackSlowsTheRemainingDrag() = withPlayer { f ->
        val lift = 64 * compose.activity.resources.displayMetrics.density
        seek().performScrollTo().assertIsDisplayed().performTouchInput {
            down(Offset(width * .1f, centerY))
            moveTo(Offset(width * .4f, centerY), delayMillis = 100)
            moveTo(Offset(width * .4f, centerY - lift), delayMillis = 100)
            moveTo(Offset(width * .9f, centerY - lift), delayMillis = 100)
            up()
        }
        compose.waitUntil(5_000) { f.seekReports().size == 1 }
        // 40% at full speed plus 50% at 0.18 speed reaches about 49% of this ten-minute video.
        assertTrue("fine scrub ended at ${f.engine.seeks}", f.engine.seeks.single() in 280_000L..310_000L)
        assertEquals(f.engine.seeks.single(), f.seekReports().single().positionMs)
    }

    @Test fun switchingFingersDuringADragDoesNotJumpToTheSecondFinger() = withPlayer { f ->
        seek().performScrollTo().assertIsDisplayed().performTouchInput {
            down(0, Offset(width * .2f, centerY))
            moveTo(0, Offset(width * .4f, centerY), delayMillis = 100)
            down(1, Offset(width * .8f, centerY))
            up(0)
            moveTo(1, Offset(width * .9f, centerY), delayMillis = 100)
            up(1)
        }
        compose.waitUntil(5_000) { f.seekReports().size == 1 }
        // The second finger moved another tenth of the track, taking the preview from 40% to 50%.
        assertTrue("drag ended at ${f.engine.seeks}", f.engine.seeks.single() in 290_000L..310_000L)
        assertEquals(f.engine.seeks.single(), f.seekReports().single().positionMs)
    }

    @Test fun accessibilityProgressCommitsWithoutAKeyOrPointerTerminal() = withPlayer { f ->
        var accepted = false
        seek().performScrollTo().assertIsDisplayed().performSemanticsAction(SemanticsActions.SetProgress) { accepted = it(.5f) }
        assertTrue(accepted)
        compose.waitUntil(5_000) { f.seekReports().size == 1 }
        assertEquals(listOf(300_000L), f.engine.seeks.toList())
        assertProgress(300_000, 600_000)
    }

    @Test fun touchingTheVisibleSeekTrackEndpointsReachesStartAndEnd() = withPlayer { f ->
        val inset = (12f * compose.activity.resources.displayMetrics.density).roundToInt().toFloat()
        seek().performScrollTo().assertIsDisplayed().performTouchInput {
            down(center)
            moveTo(Offset(inset, centerY), delayMillis = 100)
            up()
        }
        compose.waitUntil(5_000) { f.engine.seeks.size == 1 }
        assertEquals("The painted track start represents the beginning", 0L, f.engine.seeks.single())
        seek().performTouchInput {
            down(center)
            moveTo(Offset(width - inset, centerY), delayMillis = 100)
            up()
        }
        compose.waitUntil(5_000) { f.engine.seeks.size == 2 }
        assertEquals("The painted track end represents the duration", 600_000L, f.engine.seeks.last())
    }

    @Test fun draggingIntoTheSeekTrackPaddingClampsToStartAndEnd() = withPlayer { f ->
        seek().performScrollTo().assertIsDisplayed().performTouchInput {
            down(center)
            moveTo(Offset(0f, centerY), delayMillis = 100)
            up()
        }
        compose.waitUntil(5_000) { f.engine.seeks.size == 1 }
        assertEquals(0L, f.engine.seeks.single())
        seek().performTouchInput {
            down(center)
            moveTo(Offset(width - 1f, centerY), delayMillis = 100)
            up()
        }
        compose.waitUntil(5_000) { f.engine.seeks.size == 2 }
        assertEquals(600_000L, f.engine.seeks.last())
    }

    @Test fun ordinaryTvDpadNavigationAndButtonActivationDoNotSeek() = withPlayer(television = true, keyboard = true) { f ->
        // Left/Right between the overlay's actions is navigation, never a seek.
        val tracks = compose.onNodeWithText("Audio & subtitles")
        tracks.assertIsDisplayed().performSemanticsAction(SemanticsActions.RequestFocus)
        val at = SystemClock.uptimeMillis() - 100
        compose.runOnIdle {
            native(at, at, KeyEvent.ACTION_DOWN)
            native(at, at + 1, KeyEvent.ACTION_UP)
        }
        tracks.assertIsNotFocused()
        compose.onNodeWithText("Playback settings").assertIsFocused()
        assertNoSeek(f)
        // Down returns to the timeline, where OK is play/pause.
        compose.runOnIdle {
            native(at + 2, at + 2, KeyEvent.ACTION_DOWN, key = KeyEvent.KEYCODE_DPAD_DOWN)
            native(at + 2, at + 3, KeyEvent.ACTION_UP, key = KeyEvent.KEYCODE_DPAD_DOWN)
        }
        seek().assertIsFocused()
        compose.runOnIdle {
            native(at + 4, at + 4, KeyEvent.ACTION_DOWN, key = KeyEvent.KEYCODE_DPAD_CENTER)
            native(at + 4, at + 5, KeyEvent.ACTION_UP, key = KeyEvent.KEYCODE_DPAD_CENTER)
        }
        compose.waitUntil(5_000) { !f.controller.state.value.playWhenReady && f.seekReports().isNotEmpty() }
        assertEquals(1, f.engine.pauses)
        assertTrue(f.engine.seeks.isEmpty())
        // Pausing sends the first progress report as a Seek at the unchanged resume position.
        assertEquals(listOf(f.engine.request.resumeMs to true), f.seekReports().map { it.positionMs to it.paused })
    }

    @Test fun tvOverlayOpensOnTheTimelineAndUpReachesItsActions() = withPlayer(television = true, keyboard = true) { f ->
        compose.waitUntil(5_000) { runCatching { seek().assertIsFocused() }.isSuccess }
        // No top bar and no transport buttons on a television: the remote has Back, OK and the arrows.
        for (label in listOf("Back", "Hide controls", "Pause", "Rewind 10 seconds", "Forward 10 seconds"))
            compose.onNodeWithText(label).assertDoesNotExist()
        val at = SystemClock.uptimeMillis() - 100
        compose.runOnIdle {
            native(at, at, KeyEvent.ACTION_DOWN, key = KeyEvent.KEYCODE_DPAD_UP)
            native(at, at + 1, KeyEvent.ACTION_UP, key = KeyEvent.KEYCODE_DPAD_UP)
        }
        compose.onNodeWithText("Audio & subtitles").assertIsFocused()
        assertNoSeek(f)
    }

    @Test fun tvSeekFromAHiddenOverlayShowsTheTimelineAlone() = withPlayer(television = true, keyboard = true) { f ->
        fun press(key: Int) {
            val at = SystemClock.uptimeMillis()
            compose.runOnIdle { native(at, at, KeyEvent.ACTION_DOWN, key = key); native(at, at + 1, KeyEvent.ACTION_UP, key = key) }
            compose.waitForIdle()
        }
        compose.waitUntil(5_000) { runCatching { seek().assertIsFocused() }.isSuccess }
        press(KeyEvent.KEYCODE_DPAD_DOWN) // Down on the timeline puts the overlay away.
        compose.onNodeWithContentDescription("Show controls").assertExists()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        seek().assertIsDisplayed()
        compose.onNodeWithText("Audio & subtitles").assertDoesNotExist()
        assertTrue(f.engine.seeks.isEmpty())
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntil(5_000) { f.engine.seeks.isNotEmpty() }
        press(KeyEvent.KEYCODE_DPAD_UP) // Up brings the rest of the overlay.
        compose.onNodeWithText("Audio & subtitles").assertIsDisplayed()
    }

    @Test fun selectorsExposeChoicesRetainCustomSpeedAndRestoreLaunchingFocus() = withPlayer(keyboard = true) { f ->
        choose("Playback speed · 1×", "1.5×", "Playback speed · 1.5×") {
            for (label in listOf("0.5×", "0.75×", "1×", "1.25×", "1.5×", "1.75×", "2×")) {
                compose.onNodeWithText(label).assertExists()
            }
        }
        choose("Picture · Fit", "Crop", "Picture · Crop") {
            for (label in listOf("Fit", "Crop", "Stretch")) compose.onNodeWithText(label).assertExists()
        }
        choose("Skip step · 10 seconds", "30 seconds", "Skip step · 30 seconds") {
            for (label in listOf("5 seconds", "10 seconds", "20 seconds", "30 seconds", "1 minute")) compose.onNodeWithText(label).assertExists()
            reveal(compose.onNodeWithText("Progressive seeking")).performClick()
            compose.runOnIdle { assertFalse(f.controller.state.value.preferences.progressiveSeeking) }
        }
        choose("Time display · Elapsed and total", "Time remaining", "Time display · Time remaining") {
            for (label in listOf("Elapsed and total", "Time remaining", "Finish time")) compose.onNodeWithText(label).assertExists()
        }
        compose.runOnIdle { f.engine.listener(EngineEvent.Parameters(1.1f)) }
        choose("Playback speed · 1.1×", "1.1× (current)", "Playback speed · 1.1×")
        compose.runOnIdle {
            val p = f.controller.state.value.preferences
            assertEquals(1.1f, p.options.speed, 0f)
            assertEquals(VideoFit.CROP, p.options.videoFit)
            assertEquals(30_000L, p.seekStepMs)
            assertEquals(TimeDisplay.REMAINING, p.timeDisplay)
        }
        assertNoSeek(f)
    }

    @Test fun currentPlaybackOptionsAreSelectedAndReceiveInitialRemoteFocus() = withPlayer(television = true, keyboard = true) { f ->
        fun current(launcher: String, choice: String) {
            activateRemote(settings())
            activateRemote(reveal(compose.onNodeWithText(launcher)))
            reveal(compose.onNodeWithText(choice))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
                .assertIsFocused()
            // A television menu has no closing buttons: Back steps out of the page, then out of the menu.
            repeat(2) { InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK); compose.waitForIdle() }
            compose.onNodeWithText(launcher).assertDoesNotExist()
        }
        current("Playback speed · 1×", "1×")
        current("Picture · Fit", "Fit")
        current("Skip step · 10 seconds", "10 seconds")
        current("Time display · Elapsed and total", "Elapsed and total")
    }

    @Test fun audioSubtitleChoicesExposeSelectionAndPlaybackFailureIsAnnounced() = withPlayer(keyboard = true) { f ->
        compose.runOnIdle {
            f.engine.listener(EngineEvent.Tracks(
                listOf(PlaybackTrack("audio-en", "English", selected = true)),
                listOf(PlaybackTrack("subtitle-fr", "French", selected = true))))
        }
        reveal(compose.onNodeWithText("Audio & subtitles")).performClick()
        reveal(compose.onNodeWithText("English"))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
        reveal(compose.onNodeWithText("French"))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
        reveal(compose.onNodeWithText("Close")).performClick()
        compose.runOnIdle { f.engine.listener(EngineEvent.Failed(PlaybackFailure.EXPIRED)) }
        reveal(compose.onNodeWithText(PlaybackFailure.EXPIRED.message))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    }

    @Test fun manyAddonSubtitlesAreGroupedByLanguageAndRestoreFocus() = withPlayer(keyboard = true) { f ->
        fun emit(selected: Int?) = compose.runOnIdle {
            f.engine.listener(EngineEvent.Tracks(listOf(PlaybackTrack("audio-en", "English", selected = true, language = "eng")),
                listOf(PlaybackTrack("2:0", "English · Forced", language = "eng")) +
                    (1..10).map { PlaybackTrack("external:addon:k:en$it", "English · Addon ($it)", it == selected, "eng") } +
                    PlaybackTrack("external:addon:k:el", "Greek · Addon", language = "ell")))
        }
        fun launcher() = compose.onNode(hasText("Audio & subtitles") and hasClickAction())
        emit(null)
        reveal(launcher()).performClick()
        // Embedded tracks and one-file languages stay direct choices; a long language list is one row.
        reveal(compose.onNodeWithText("English · Forced"))
        reveal(compose.onNodeWithText("Greek · Addon"))
        compose.onNodeWithText("English · Addon (3)").assertDoesNotExist()
        reveal(compose.onNodeWithText("English · 10 subtitles"))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
            .performClick()
        compose.onNodeWithText("Subtitles · English").assertExists()
        reveal(compose.onNodeWithText("English · Addon (1)")).assertIsFocused()
        compose.onNodeWithText("Greek · Addon").assertDoesNotExist()
        // Back returns to the language's row, not to the top of Audio & subtitles.
        reveal(compose.onNodeWithText("Back to Audio & subtitles")).performClick()
        reveal(compose.onNodeWithText("English · 10 subtitles")).assertIsFocused().performClick()
        reveal(compose.onNodeWithText("English · Addon (3)")).performClick()
        compose.runOnIdle { assertEquals("eng", f.controller.state.value.preferences.options.preferredSubtitleLanguage) }
        compose.onNodeWithText("Subtitles · English").assertDoesNotExist()
        launcher().assertIsFocused()
        // The current choice is named outside its language list.
        emit(3)
        reveal(launcher()).performClick()
        reveal(compose.onNodeWithText("Current · English · Addon (3)"))
        reveal(compose.onNodeWithText("English · 10 subtitles"))
            .assert(hasText("Includes the current subtitles"))
        reveal(compose.onNodeWithText("Close")).performClick()
        launcher().assertIsFocused()
    }

    @Test fun arrivingSubtitlesThatRegroupTheFocusedRowHandFocusToItsLanguage() = withPlayer(keyboard = true) { f ->
        fun emit(english: Int, greek: Int) = compose.runOnIdle {
            f.engine.listener(EngineEvent.Tracks(listOf(PlaybackTrack("audio-en", "English", selected = true, language = "eng")),
                (1..english).map { PlaybackTrack("external:addon:k:en$it", "English · Addon ($it)", language = "eng") } +
                    (1..greek).map { PlaybackTrack("external:addon:k:el$it", "Greek · Addon ($it)", language = "ell") }))
        }
        emit(english = 7, greek = 1)
        reveal(compose.onNode(hasText("Audio & subtitles") and hasClickAction())).performClick()
        reveal(compose.onNodeWithText("English · Addon (7)")).performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithText("English · Addon (7)").assertIsFocused()
        // The ninth file groups the list: the focused file is absorbed into its language, which takes the focus
        // (not the row Compose picks near the top of the dialog when the focused one leaves).
        emit(english = 8, greek = 1)
        compose.onNodeWithText("English · Addon (7)").assertDoesNotExist()
        reveal(compose.onNodeWithText("English · 8 subtitles")).assertIsFocused()
        // Already grouped: a one-file language row becomes a group when its second file arrives.
        reveal(compose.onNodeWithText("Greek · Addon (1)")).performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithText("Greek · Addon (1)").assertIsFocused()
        emit(english = 8, greek = 2)
        reveal(compose.onNodeWithText("Greek · 2 subtitles")).assertIsFocused()
        // Results that only reorder rows leave focus where it is.
        emit(english = 9, greek = 2)
        compose.onNodeWithText("Greek · 2 subtitles").assertIsFocused()
    }

    @Test fun aTapInTheMiddlePausesAndResumesEvenWhenTheStripWasHidden() = withPlayer { f ->
        compose.onNodeWithText("Hide controls").performTouchInput { click() }
        compose.onNodeWithContentDescription("Show controls").performTouchInput { click(center) }
        compose.onNodeWithText("Play").assertIsDisplayed()
        assertEquals(PlaybackPhase.PAUSED, f.controller.state.value.phase)
        // Pausing saves the current position immediately using the same progress flag as seeking.
        compose.waitUntil(5_000) { f.seekReports().isNotEmpty() }
        assertEquals(listOf(f.engine.request.resumeMs to true), f.seekReports().map { it.positionMs to it.paused })
        compose.onNodeWithText("Play").performTouchInput { click() }
        compose.waitUntil(5_000) { f.controller.state.value.phase == PlaybackPhase.PLAYING }
        assertEquals(1, f.engine.pauses)
        assertTrue(f.engine.seeks.isEmpty())
    }

    @Test fun tappingAnEpisodeInAnotherSeasonSelectsItOnce() = withPlayer(seasons = twoSeasons) { f ->
        compose.onNodeWithText("Episodes").performTouchInput { click() }
        compose.onNodeWithText("1. Pilot").assertIsDisplayed()
        compose.onNodeWithText("Season 2").performTouchInput { click() }
        compose.onNodeWithText("1. Return").assertIsDisplayed().performTouchInput { click() }
        assertNoSeek(f)
        assertEquals(0, f.engine.pauses)
        assertEquals(listOf("second"), f.selectedEpisodes)
    }

    @Test fun theRemoteCanPickAnEpisodeInAnotherSeasonWithoutInterruptingPlayback() =
        withPlayer(television = true, keyboard = true, seasons = twoSeasons) { f ->
            activateRemote(compose.onNodeWithText("Episodes"))
            compose.waitUntil(5_000) { runCatching { compose.onNodeWithText("1. Pilot").assertIsFocused() }.isSuccess }
            remote(KeyEvent.KEYCODE_DPAD_UP)
            compose.onNodeWithText("Season 1").assertIsFocused()
            remote(KeyEvent.KEYCODE_DPAD_RIGHT)
            compose.onNodeWithText("Season 2").assertIsFocused()
            remote(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.onNodeWithText("Season 2").assertIsSelected()
            remote(KeyEvent.KEYCODE_DPAD_DOWN)
            compose.onNodeWithText("1. Return").assertIsFocused()
            remote(KeyEvent.KEYCODE_DPAD_CENTER)
            assertNoSeek(f)
            assertEquals(0, f.engine.pauses)
            assertEquals(listOf("second"), f.selectedEpisodes)
        }

    @Test fun okSkipsTheIntroOnceAndReturnsToPlayPause() = withPlayer(television = true, keyboard = true,
        skip = SkipSegment(SkipKind.INTRO, 30_000, 80_000)) { f ->
        seek().assertIsFocused()
        remote(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Skip intro").assertIsDisplayed()
        remote(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntil(5_000) { f.seekReports().size == 1 }
        assertEquals(listOf(80_000L), f.engine.seeks)
        assertEquals(0, f.engine.pauses)
        compose.onNodeWithText("Skip intro").assertDoesNotExist()
        remote(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(1, f.engine.pauses)
    }

    private fun remote(key: Int) {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(key)
        compose.waitForIdle()
    }

    @Test fun firstTvBackHidesVisibleControlsWithoutLeavingPlayback() = withPlayer(television = true, keyboard = true) { f ->
        compose.onNodeWithText("Audio & subtitles").assertIsDisplayed()
        val at = SystemClock.uptimeMillis()
        compose.runOnIdle {
            native(at, at, KeyEvent.ACTION_DOWN, key = KeyEvent.KEYCODE_BACK)
            native(at, at + 1, KeyEvent.ACTION_UP, key = KeyEvent.KEYCODE_BACK)
        }
        compose.onNodeWithContentDescription("Show controls").assertExists()
        assertEquals(PlaybackPhase.PLAYING, f.controller.state.value.phase)
        compose.onNodeWithContentDescription("Show controls").performClick()
        compose.onNodeWithText("Audio & subtitles").assertIsDisplayed()
    }

    @Test fun tvBackClosesNestedMenuBeforeHidingOverlay() = withPlayer(television = true, keyboard = true) { f ->
        activateRemote(settings())
        activateRemote(reveal(compose.onNodeWithText("Picture · Fit")))
        compose.onNodeWithText("Crop").assertExists()
        fun back() {
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            compose.waitForIdle()
        }
        back()
        compose.onNodeWithText("Crop").assertDoesNotExist()
        reveal(compose.onNodeWithText("Picture · Fit")).assertExists()
        back()
        compose.onNodeWithText("Picture · Fit").assertDoesNotExist()
        compose.onNodeWithText("Audio & subtitles").assertIsDisplayed()
        assertEquals(PlaybackPhase.PLAYING, f.controller.state.value.phase)
        back()
        compose.onNodeWithContentDescription("Show controls").assertExists()
        assertEquals(PlaybackPhase.PLAYING, f.controller.state.value.phase)
    }

    @Test fun endedPlayerOffersReplayThatStartsAtTheBeginning() = withPlayer(television = true, keyboard = true) { f ->
        compose.runOnIdle { f.engine.positionMs = f.engine.durationMs; f.engine.listener(EngineEvent.Ended) }
        activateRemote(reveal(compose.onNodeWithText("Replay from beginning")))
        compose.waitUntil(5_000) { f.engines.size == 2 }
        assertEquals(0L, f.engine.request.resumeMs)
        assertEquals(PlaybackPhase.PLAYING, f.controller.state.value.phase)
    }

    @Test fun tvControlsHideAfterInactivityAndCanBeRevealed() = withPlayer(television = true, keyboard = true) { _ ->
        compose.onNodeWithText("Audio & subtitles").assertIsDisplayed()
        compose.waitUntil(8_000) {
            compose.onAllNodesWithContentDescription("Show controls").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Show controls").performClick()
        compose.onNodeWithText("Audio & subtitles").assertIsDisplayed()
    }

    @Test fun pendingSpeedAppliesOnCreationAndUnavailableCapabilitiesAreDisabled() = withPlayer(gated = true, keyboard = true) { f ->
        assertEquals(PlaybackPhase.RESOLVING, f.controller.state.value.phase)
        assertTrue(f.engines.isEmpty())
        settings().assertDoesNotExist()
        compose.runOnIdle {
            val preferences = f.controller.state.value.preferences
            f.controller.updatePreferences(preferences.copy(options = preferences.options.copy(speed = 1.75f)))
            f.start.complete(CoreCommandResult.Success)
        }
        compose.waitUntil(5_000) { f.engines.size == 1 }
        assertEquals(1.75f, f.engine.request.options.speed, 0f)
        compose.runOnIdle {
            f.engine.listener(EngineEvent.Capabilities(false, Seekability.UNKNOWN))
            assertEquals(PlaybackPhase.PLAYING, f.controller.state.value.phase)
        }
        settings().performScrollTo().performClick()
        compose.onNodeWithText("Playback speed · 1.75×").assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Unavailable for this source"))
        reveal(compose.onNodeWithText("Close")).performClick()
        // Unknown seekability permits remote relative seeking, independent of speed refusal.
        seek().assertIsEnabled()
        compose.runOnIdle { f.engine.listener(EngineEvent.Capabilities(false, Seekability.UNSEEKABLE)) }
        seek().assertIsNotEnabled()
        var accepted = true
        val seekConfig = seek().fetchSemanticsNode().config
        if (seekConfig.contains(SemanticsActions.SetProgress)) {
            seek().performSemanticsAction(SemanticsActions.SetProgress) { accepted = it(.5f) }
            assertFalse(accepted)
        }
        assertNoSeek(f)
    }

    @Test fun clockLabelsUseActualSpeedAndRefreshWithoutSeeking() = withPlayer(keyboard = true) { f ->
        // Elapsed sits left of the seek bar and the total right of it, so they are separate labels.
        compose.onNode(hasText("0:50")).assertExists()
        compose.onNode(hasText("10:00")).assertExists()
        choose("Time display · Elapsed and total", "Time remaining", "Time display · Time remaining")
        compose.onNode(hasText("9:10", substring = true)).assertExists()
        compose.runOnIdle { f.engine.listener(EngineEvent.Parameters(2f)) }
        choose("Time display · Time remaining", "Finish time", "Time display · Finish time")
        fun finishLabel() = DateFormat.getTimeFormat(compose.activity).format(Date(f.now + 275_000))
        compose.onNode(hasText(finishLabel(), substring = true)).assertExists()
        compose.runOnIdle { f.now += 120_000 }
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText(finishLabel(), substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.runOnIdle { f.controller.pause() }
        compose.onNode(hasText("--:--", substring = true)).assertExists()
        compose.runOnIdle {
            f.engine.durationMs = 0
            f.engine.listener(EngineEvent.PositionDiscontinuity)
            f.engine.listener(EngineEvent.Playing)
        }
        compose.onNode(hasText("--:--", substring = true)).assertExists()
        assertTrue(f.engine.seeks.isEmpty())
        // Pausing flushes the unchanged initial position as the first Seek to the core.
        assertEquals(listOf(f.engine.request.resumeMs), f.seekReports().map { it.positionMs })
    }

    @Test fun duplicateInitialDownAfterPreferenceChangeBeforeEffectsCannotRestartThePress() = withPlayer(keyboard = true) { f ->
        val press = beginPress()
        compose.runOnIdle {
            // These inputs share one main callback: cancellation must not depend on a Compose effect.
            f.controller.updatePreferences(f.controller.state.value.preferences.copy(seekStepMs = 20_000))
            native(press, SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN)
            native(press, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP)
        }
        assertNoSeek(f)
        assertProgress(50_000, f.engine.durationMs)

        val fresh = beginPress()
        endPress(fresh)
        compose.waitUntil(5_000) { f.seekReports().size == 1 }
        assertEquals(listOf(70_000L), f.engine.seeks.toList())
        assertEquals(70_000L, f.seekReports().single().positionMs)
    }

    @Test fun duplicateInitialDownAfterWatchdogExpiryCannotRestartThePress() = withPlayer(keyboard = true) { f ->
        val press = beginPress()
        // Observe actual product expiry; the test neither calls a reducer nor changes product state.
        compose.waitUntil(5_000) {
            val progress = seek().fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
            kotlin.math.abs(progress.current - (50_000.0 / f.engine.durationMs).toFloat()) < .0001f
        }
        assertProgress(50_000, f.engine.durationMs)
        compose.runOnIdle {
            native(press, SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN)
            native(press, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP)
        }
        assertNoSeek(f)
        assertProgress(50_000, f.engine.durationMs)

        val fresh = beginPress()
        endPress(fresh)
        compose.waitUntil(5_000) { f.seekReports().size == 1 }
        assertEquals(listOf(60_000L), f.engine.seeks.toList())
        assertEquals(60_000L, f.seekReports().single().positionMs)
    }

    private fun choose(before: String, choice: String, after: String, inspect: () -> Unit = {}) {
        keyboardMode()
        settings().performScrollTo().performClick()
        compose.onNodeWithText(before).performScrollTo().assertIsDisplayed().performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithText(before).performClick()
        inspect()
        reveal(compose.onNodeWithText(choice)).performClick()
        compose.onNodeWithText(after).assertIsFocused()
        reveal(compose.onNodeWithText("Close")).performClick()
        settings().assertIsFocused()
    }

    private fun settings() = compose.onNode(hasText("Playback settings") and hasClickAction())

    @Test fun settingsAndTrackMenusKeepCloseVisibleWithoutScrolling() = withPlayer {
        settings().performScrollTo().performClick()
        compose.onNodeWithText("Close").assertIsDisplayed().performClick()
        compose.onNodeWithText("Audio & subtitles").performScrollTo().performClick()
        compose.onNodeWithText("Close").assertIsDisplayed().performClick()
    }

    @Test fun timerAndTouchLockKeepSecondaryControlsOutOfTheVideo() = withPlayer { f ->
        compose.onNodeWithText("Playback speed · 1×").assertDoesNotExist()
        settings().performScrollTo().performClick()
        reveal(compose.onNodeWithText("Sleep timer · Off")).performClick()
        reveal(compose.onNodeWithText("30 minutes")).performClick()
        compose.runOnIdle { assertTrue(f.controller.sleepTimer.remainingMs.value!! > 29 * 60_000) }
        reveal(compose.onNodeWithText("Lock controls")).performClick()
        compose.onNodeWithText("Pause").assertDoesNotExist()
        compose.onNodeWithText("Unlock controls").assertIsDisplayed().performClick()
        compose.onNodeWithText("Pause").assertIsDisplayed()
        compose.runOnIdle { f.controller.stop(); assertNull(f.controller.sleepTimer.remainingMs.value) }
    }

    /** Dialog choices may have their own scroller; a short dialog needs none. */
    private fun reveal(node: SemanticsNodeInteraction): SemanticsNodeInteraction {
        val ancestors = generateSequence(node.fetchSemanticsNode().parent) { it.parent }
        // Only scroll when needed: a semantics scroll on an already visible row inside a panel whose scroller cannot
        // move never settles in Compose 1.7 tests.
        val visible = runCatching { node.assertIsDisplayed() }.isSuccess
        if (!visible && ancestors.any { it.config.contains(SemanticsActions.ScrollBy) }) node.performScrollTo()
        return node.assertIsDisplayed()
    }

    @OptIn(ExperimentalTestApi::class)
    private fun activateRemote(node: SemanticsNodeInteraction) {
        node.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        node.performKeyInput { pressKey(Key.DirectionCenter) }
    }

    /** Match BrowseJourney's TV fixture: Activity key dispatch alone may retain touch mode. */
    private fun keyboardMode() {
        compose.runOnIdle {
            assertTrue("fixture must enter keyboard input mode", inputModeManager.requestInputMode(InputMode.Keyboard))
        }
        compose.waitUntil(5_000) { inputModeManager.inputMode == InputMode.Keyboard }
    }

    private fun seek() = compose.onNodeWithContentDescription("Seek position")

    private fun assertProgress(position: Long, duration: Long) {
        val progress = seek().fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        assertEquals(0f, progress.range.start, 0f)
        assertEquals(1f, progress.range.endInclusive, 0f)
        assertEquals((position.toDouble() / duration).toFloat(), progress.current, .0001f)
    }

    private fun beginPress(): Long {
        keyboardMode()
        seek().performScrollTo().assertIsDisplayed().performSemanticsAction(SemanticsActions.RequestFocus)
        seek().assertIsFocused()
        compose.waitUntil(5_000) { compose.activity.window.decorView.hasWindowFocus() }
        val before = seek().fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        val at = SystemClock.uptimeMillis()
        compose.runOnIdle { native(at, at, KeyEvent.ACTION_DOWN) }
        val preview = seek().fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        assertTrue("A real DOWN must start a forward preview: before=$before, after=$preview, elapsed=${SystemClock.uptimeMillis() - at}ms, windowFocused=${compose.activity.window.decorView.hasWindowFocus()}", preview > before)
        return at
    }

    private fun endPress(at: Long) {
        compose.runOnIdle { native(at, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP) }
    }

    /** Called on main; bypasses neither Android dispatch nor Compose key routing. */
    private fun native(down: Long, time: Long, action: Int, repeat: Int = 0,
        key: Int = KeyEvent.KEYCODE_DPAD_RIGHT, device: Int = 7) {
        compose.activity.dispatchKeyEvent(KeyEvent(down, time, action, key, repeat, 0,
            device, 0, 0, InputDevice.SOURCE_DPAD))
    }

    private fun assertNoSeek(f: Fixture) {
        compose.waitForIdle()
        assertTrue(f.engines.all { it.seeks.isEmpty() })
        assertTrue(f.seekReports().isEmpty())
    }

    private fun withPlayer(television: Boolean = false, playing: Boolean = true,
        gated: Boolean = false, keyboard: Boolean = false, seasons: List<PlayerSeason> = emptyList(),
        skip: SkipSegment? = null, test: (Fixture) -> Unit) {
        val f = Fixture(playing, gated)
        compose.runOnUiThread { f.open() }
        try {
            compose.setContent {
                val mode = LocalInputModeManager.current
                SideEffect { inputModeManager = mode }
                KleerTheme(television) {
                    if (f.visible) PlayerScreen(f.controller, {}, television = television, wallClockMs = { f.now },
                        autoLandscape = false, seasons = seasons, onPlayEpisode = { f.selectedEpisodes += it },
                        skipLookup = skip?.let { SkipLookup("tt1234567", 1, 1) },
                        findSkips = { _, _ -> SkipSegments(listOfNotNull(skip)) })
                }
            }
            if (keyboard) keyboardMode()
            if (!gated) compose.waitUntil(5_000) { f.engines.isNotEmpty() }
            test(f)
        } finally {
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.runOnUiThread { f.controller.stop(); f.scope.cancel() }
        }
    }

    private class Fixture(private val playing: Boolean, private val gated: Boolean) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val engines = CopyOnWriteArrayList<Engine>()
        val commands = CopyOnWriteArrayList<CoreCommand>()
        val selectedEpisodes = CopyOnWriteArrayList<String>()
        val start = CompletableDeferred<CoreCommandResult>()
        lateinit var controller: PlaybackController
        var visible by mutableStateOf(true)
        // Plain variable: the product's clock refresh, rather than test-state recomposition, must update it.
        @Volatile var now = 1_800_000_000_000L
        val engine get() = engines.last()
        fun open() {
            controller = PlaybackController(scope, { Engine(playing).also(engines::add) }, {
                commands += it
                if (gated && it is CoreCommand.StartPlayback) start.await() else CoreCommandResult.Success
            })
            controller.play(selection("fixture"))
        }
        fun seekReports() = commands.filterIsInstance<CoreCommand.ReportPlayback>().filter { it.seek }
    }

    private class Engine(private val playing: Boolean) : PlaybackEngine {
        lateinit var request: PlaybackRequest
        var listener: (EngineEvent) -> Unit = {}
        val seeks = CopyOnWriteArrayList<Long>()
        var pauses = 0
        override var positionMs = 50_000L
        override var durationMs = 600_000L
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
            this.request = request
            this.listener = listener
            positionMs = request.resumeMs
            listener(EngineEvent.Capabilities(true, Seekability.SEEKABLE))
            if (playing) listener(EngineEvent.Playing)
        }
        override fun applyOptions(options: PlaybackOptions) { listener(EngineEvent.Parameters(options.speed)) }
        override fun play() { listener(EngineEvent.Playing) }
        override fun pause() { pauses++; listener(EngineEvent.Paused) }
        override fun seekTo(positionMs: Long) { seeks += positionMs; this.positionMs = positionMs }
        override fun selectAudio(trackId: String) {}
        override fun selectSubtitle(trackId: String?) {}
        override fun release() {}
    }

    companion object {
        private val twoSeasons = listOf(
            PlayerSeason(1, "Season 1", listOf(PlayerEpisode("first", "E1 · Pilot", current = true,
                watched = false, upcoming = false, number = 1, title = "Pilot"))),
            PlayerSeason(2, "Season 2", listOf(PlayerEpisode("second", "E1 · Return", current = false,
                watched = false, upcoming = false, number = 1, title = "Return"))),
        )

        private fun selection(id: String) = SelectedStream("movie", id,
            StreamDescriptor("fixture", buildJsonObject { put("url", "https://fixture.invalid/video") }), 50_000)
    }
}
