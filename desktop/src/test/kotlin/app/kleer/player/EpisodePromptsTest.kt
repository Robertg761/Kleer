package app.kleer.player

import androidx.compose.runtime.*
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import app.kleer.core.CoreCommandResult
import app.kleer.core.SelectedStream
import app.kleer.core.StreamDescriptor
import app.kleer.playback.*
import app.kleer.ui.KleerTheme
import app.kleer.ui.SettingsScreen
import kotlinx.coroutines.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.*

/** Exercise the desktop player effect with local timestamps, a controllable playhead and no Swing surface. */
@OptIn(ExperimentalTestApi::class)
class EpisodePromptsTest {
    private val episode = SkipLookup("tt1234567", 1, 2)
    private val intro = SkipSegment(SkipKind.INTRO, 30_000, 90_000)
    private val skips = SkipSegments(listOf(SkipSegment(SkipKind.RECAP, 0, 30_000), intro), creditsStartMs = 1_080_000)

    @Test fun desktopSettingsCanChangeHowIntrosAreSkipped() {
        val f = Fixture()
        try {
            runDesktopComposeUiTest(width = 1280, height = 720) {
                setContent { KleerTheme(television = true) { SettingsScreen({}, {}, playback = f.controller) } }
                onNodeWithText("Audio & subtitles").performClick()
                onNodeWithText("Subtitles after skipping back").assertDoesNotExist()
                onNodeWithText("Skipping & resume").performClick()
                onNodeWithText("Subtitles after skipping back").assertDoesNotExist()
                onNodeWithText("Intros and recaps").performClick()
                onNodeWithText("Skip by themselves").performClick()
                runOnIdle { assertEquals(IntroSkipMode.AUTOMATIC, f.controller.state.value.preferences.skipIntros) }
            }
        } finally { f.scope.cancel() }
    }

    @Test fun nextRequiresAnAvailableEpisodeAndARealTimeline() {
        val skipper = AutoSkipper()
        val playing = PlaybackState(PlaybackPhase.PLAYING, 1_080_000, 1_200_000)
        fun PlaybackState.prompt() = episodePrompt(skips, skipper, hasNext = true)
        assertNull(playing.episodePrompt(skips, skipper, hasNext = false))
        assertNull(playing.copy(positionMs = 1_079_999).prompt())
        assertEquals(EpisodePrompt.Next, playing.prompt())
        assertEquals(EpisodePrompt.Next, playing.copy(phase = PlaybackPhase.PAUSED).prompt())
        assertNull(playing.copy(live = true).prompt())
        assertNull(playing.copy(warnings = listOf(PlaybackWarning(PlaybackWarningKind.SHORT_SOURCE))).prompt())
        assertNull(playing.copy(durationMs = 0).prompt())
        assertNull(playing.copy(durationMs = 300_000, positionMs = 299_999).prompt())
        for (phase in listOf(PlaybackPhase.ENDED, PlaybackPhase.FAILED, PlaybackPhase.IDLE, PlaybackPhase.RESOLVING)) {
            assertNull(playing.copy(phase = phase).prompt())
        }
        // Without timestamps the window is 30 seconds, or 2.5% for a longer episode.
        fun fallback(at: Long, length: Long) = playing.copy(positionMs = at, durationMs = length)
            .episodePrompt(SkipSegments.NONE, skipper, hasNext = true)
        assertNull(fallback(569_999, 600_000))
        assertEquals(EpisodePrompt.Next, fallback(570_000, 600_000))
        assertNull(fallback(2_339_999, 2_400_000))
        assertEquals(EpisodePrompt.Next, fallback(2_340_000, 2_400_000))
        assertNull(fallback(30_000, 2_400_000))
    }

    @Test fun onlyChangesReachMpvAndClicksRecheckThePlayhead() = withPlayer { f ->
        assertEquals("Skip recap", f.label)
        runOnIdle { f.click!!(0) }
        runOnIdle { assertEquals("Skip intro", f.label) }
        for (tick in 1..6) runOnIdle { f.at(30_000L + tick * 500) }
        runOnIdle {
            assertEquals(listOf("Skip recap", "Skip intro"), f.shown)
            assertEquals(listOf(1_200_000L), f.requests)
            f.click!!(88_500) // The native timeline has just moved past the button's cutoff.
            assertEquals(listOf(30_000L), f.seeks)
            f.click!!(33_000)
        }
        runOnIdle {
            assertEquals(listOf(30_000L, 90_000L), f.seeks)
            assertNull(f.label)
            f.at(1_080_000)
        }
        runOnIdle {
            assertEquals("Next episode", f.label)
            f.click!!(1_080_000)
            assertEquals(1, f.next)
            f.emit(EngineEvent.Ended)
        }
        runOnIdle { assertNull(f.label) }
    }

    @Test fun aReplacementSourceWaitsForItsOwnAnswerAndIgnoresOldClicks() = withPlayer { f ->
        val answer = CompletableDeferred<SkipSegments>()
        val old = checkNotNull(f.click)
        runOnIdle {
            f.find = { answer.await() }
            f.durationMs = 1_300_000
            f.start()
            old(0)
        }
        runOnIdle {
            assertEquals(listOf(1_200_000L, 1_300_000L), f.requests)
            assertNull(f.label)
            assertTrue(f.seeks.isEmpty())
            f.at(1_080_000)
        }
        runOnIdle {
            assertNull(f.label)
            f.find = { SkipSegments.NONE }
            f.start()
        }
        runOnIdle {
            answer.complete(skips)
            f.at(30_000)
        }
        runOnIdle { assertNull(f.label) }
    }

    @Test fun offDoesNoLookupAndStillOffersTheNextEpisodeAtTheEnd() = withPlayer(IntroSkipMode.OFF) { f ->
        assertTrue(f.requests.isEmpty())
        assertNull(f.label)
        runOnIdle { f.at(1_080_000) }
        runOnIdle { assertNull(f.label); f.at(1_170_000) }
        runOnIdle { assertEquals("Next episode", f.label); f.visible = false }
        runOnIdle { assertNull(f.label); assertTrue(f.requests.isEmpty()) }
    }

    @Test fun changingThePreferenceDuringAnIntroDoesNotJumpOrLeaveAStaleButton() = withPlayer { f ->
        runOnIdle { f.at(40_000) }
        runOnIdle {
            assertEquals("Skip intro", f.label)
            f.controller.updatePreferences(PlaybackPreferences(skipIntros = IntroSkipMode.AUTOMATIC))
        }
        runOnIdle {
            assertEquals("Skip intro", f.label)
            assertEquals(1, f.requests.size)
            f.controller.updatePreferences(PlaybackPreferences(skipIntros = IntroSkipMode.OFF))
            f.click!!(40_000)
        }
        runOnIdle { assertNull(f.label); assertTrue(f.seeks.isEmpty()) }
    }

    @Test fun automaticJumpsOncePerPartAndOffersAButtonOnRewind() = withPlayer(IntroSkipMode.AUTOMATIC) { f ->
        runOnIdle {
            assertEquals(listOf(30_000L, 90_000L), f.seeks)
            assertTrue(f.shown.isEmpty())
            f.at(45_000)
        }
        runOnIdle {
            assertEquals("Skip intro", f.label)
            f.emit(EngineEvent.Capabilities(true, Seekability.UNSEEKABLE))
        }
        runOnIdle { assertNull(f.label); f.at(1_080_000) }
        runOnIdle {
            assertEquals("Next episode", f.label)
            assertEquals(0, f.next)
            assertEquals(listOf(30_000L, 90_000L), f.seeks)
        }
    }

    private fun withPlayer(mode: IntroSkipMode = IntroSkipMode.BUTTON, test: ComposeUiTest.(Fixture) -> Unit) {
        val f = Fixture()
        try {
            runDesktopComposeUiTest {
                runOnUiThread { f.controller.updatePreferences(PlaybackPreferences(skipIntros = mode)); f.start() }
                setContent {
                    EpisodePrompts(f.controller, f.controller.state.collectAsState(), f.visible, episode, { key, duration ->
                        assertEquals(episode, key)
                        f.requests += requireNotNull(duration)
                        f.find()
                    }, { f.next++ }, f::show)
                }
                waitForIdle()
                test(f)
                runOnUiThread { f.controller.stop() }
            }
        } finally { f.scope.cancel() }
    }

    private inner class Fixture : PlaybackEngine {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val controller = PlaybackController(scope, { this }, { CoreCommandResult.Success })
        var visible by mutableStateOf(true)
        var find: suspend () -> SkipSegments = { skips }
        val requests = mutableListOf<Long>()
        val seeks = mutableListOf<Long>()
        val shown = mutableListOf<String>()
        var next = 0
        var label: String? = null
        var click: ((Long) -> Unit)? = null
        fun show(text: String, action: (Long) -> Unit): () -> Unit {
            shown += text
            label = text
            click = action
            return { label = null; click = null }
        }
        fun start() = controller.play(SelectedStream("series", "episode", StreamDescriptor("fixture",
            buildJsonObject { put("url", "https://fixture.invalid/video") }), 0, episode.imdbId))
        lateinit var emit: (EngineEvent) -> Unit
        override var durationMs = 1_200_000L
        override var positionMs = 0L
        fun at(ms: Long) { positionMs = ms; emit(EngineEvent.PositionDiscontinuity) }
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
            emit = listener
            positionMs = request.resumeMs
            listener(EngineEvent.Capabilities(true, Seekability.SEEKABLE))
            listener(EngineEvent.Playing)
        }
        override fun seekTo(positionMs: Long) { seeks += positionMs; this.positionMs = positionMs }
        override fun play() = emit(EngineEvent.Playing)
        override fun pause() = emit(EngineEvent.Paused)
        override fun selectAudio(trackId: String) {}
        override fun selectSubtitle(trackId: String?) {}
        override fun release() {}
    }
}
