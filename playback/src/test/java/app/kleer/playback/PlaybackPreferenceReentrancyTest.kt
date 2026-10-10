package app.kleer.playback

import app.kleer.core.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

/** A live seek-step listener can synchronously change parameters or preferences on the same engine. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PlaybackPreferenceReentrancyTest {
    private fun selection() = SelectedStream("movie", "reentrant", StreamDescriptor("fixture", buildJsonObject {
        put("url", "https://media.test/private")
    }), 30_000)

    private class Engine : PlaybackEngine {
        var listener: (EngineEvent) -> Unit = {}
        var onStep: (() -> Unit)? = null
        val applied = mutableListOf<PlaybackOptions>()
        var actualOptions = PlaybackOptions()
        val steps = mutableListOf<Long>()
        override val positionMs = 30_000L
        override val durationMs = 125_000L
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
            this.listener = listener
            actualOptions = request.options
        }
        override fun updateSeekStep(stepMs: Long) { steps += stepMs; onStep?.invoke() }
        override fun applyOptions(options: PlaybackOptions) {
            applied += options
            actualOptions = options
            listener(EngineEvent.Parameters(options.speed))
        }
        override fun play() {}
        override fun pause() {}
        override fun seekTo(positionMs: Long) {}
        override fun selectAudio(trackId: String) {}
        override fun selectSubtitle(trackId: String?) {}
        override fun release() {}
    }

    @Test fun synchronousSpeedFeedbackDuringStepChangeRemainsAuthoritativeForCombinedFitUpdate() = runTest {
        val engine = Engine()
        val commands = mutableListOf<CoreCommand>()
        val owner = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success })
        owner.play(selection()); runCurrent()
        engine.onStep = { engine.listener(EngineEvent.Parameters(1.1f)) }
        owner.updatePreferences(PlaybackPreferences(PlaybackOptions(1.5f, VideoFit.CROP), seekStepMs = 20_000))
        assertEquals(listOf(PlaybackOptions(1.1f, VideoFit.CROP)), engine.applied)
        assertEquals(PlaybackPreferences(PlaybackOptions(1.1f, VideoFit.CROP), seekStepMs = 20_000), owner.state.value.preferences)
        assertEquals(1.1f, owner.state.value.effectiveSpeed, 0f)
        assertEquals(listOf(10_000L, 20_000L), engine.steps)
        assertTrue(commands.filterIsInstance<CoreCommand.ReportPlayback>().isEmpty())
        owner.stop()
    }

    @Test fun nestedStepOnlyUpdateStillAppliesPendingOuterOptionsExactlyOnce() = runTest {
        val engine = Engine()
        val commands = mutableListOf<CoreCommand>()
        val owner = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success })
        owner.play(selection()); runCurrent()
        assertEquals(PlaybackOptions(), engine.actualOptions)
        engine.onStep = {
            if (engine.steps.last() == 20_000L) owner.updatePreferences(owner.state.value.preferences.copy(seekStepMs = 30_000))
        }
        owner.updatePreferences(PlaybackPreferences(PlaybackOptions(1.5f, VideoFit.CROP), seekStepMs = 20_000))
        assertEquals(PlaybackOptions(1.5f, VideoFit.CROP), engine.actualOptions)
        assertEquals(listOf(PlaybackOptions(1.5f, VideoFit.CROP)), engine.applied)
        assertEquals(PlaybackPreferences(PlaybackOptions(1.5f, VideoFit.CROP), seekStepMs = 30_000), owner.state.value.preferences)
        assertEquals(1.5f, owner.state.value.effectiveSpeed, 0f)
        assertEquals(listOf(10_000L, 20_000L, 30_000L), engine.steps)
        assertTrue(commands.filterIsInstance<CoreCommand.ReportPlayback>().isEmpty())
        owner.stop()
    }

    @Test fun nestedOptionsAndSpeedFeedbackStillApplyPendingFitExactlyOnce() = runTest {
        val engine = Engine()
        val commands = mutableListOf<CoreCommand>()
        val owner = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success })
        owner.play(selection()); runCurrent()
        assertEquals(PlaybackOptions(), engine.actualOptions)
        engine.onStep = {
            when (engine.steps.last()) {
                20_000L -> owner.updatePreferences(PlaybackPreferences(PlaybackOptions(1.75f, VideoFit.CROP), seekStepMs = 30_000))
                30_000L -> {
                    engine.actualOptions = engine.actualOptions.copy(speed = 1.5f)
                    engine.listener(EngineEvent.Parameters(1.5f))
                }
            }
        }
        owner.updatePreferences(PlaybackPreferences(PlaybackOptions(1.5f, VideoFit.CROP), seekStepMs = 20_000))
        assertEquals(PlaybackOptions(1.5f, VideoFit.CROP), engine.actualOptions)
        assertEquals(listOf(PlaybackOptions(1.5f, VideoFit.CROP)), engine.applied)
        assertEquals(PlaybackPreferences(PlaybackOptions(1.5f, VideoFit.CROP), seekStepMs = 30_000), owner.state.value.preferences)
        assertEquals(1.5f, owner.state.value.effectiveSpeed, 0f)
        assertEquals(listOf(10_000L, 20_000L, 30_000L), engine.steps)
        assertTrue(commands.filterIsInstance<CoreCommand.ReportPlayback>().isEmpty())
        owner.stop()
    }

    @Test fun sameGenerationPreferenceUpdateDuringStepNotificationCannotBeOverwrittenByOuterOptions() = runTest {
        val engine = Engine()
        val commands = mutableListOf<CoreCommand>()
        val owner = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success })
        owner.play(selection()); runCurrent()
        val newer = PlaybackPreferences(PlaybackOptions(1.75f, VideoFit.STRETCH), seekStepMs = 20_000)
        engine.onStep = { owner.updatePreferences(newer) }
        owner.updatePreferences(PlaybackPreferences(PlaybackOptions(1.5f, VideoFit.CROP), seekStepMs = 20_000))
        assertEquals(listOf(newer.options), engine.applied)
        assertEquals(newer, owner.state.value.preferences)
        assertEquals(1.75f, owner.state.value.effectiveSpeed, 0f)
        assertEquals(listOf(10_000L, 20_000L), engine.steps)
        assertTrue(commands.filterIsInstance<CoreCommand.ReportPlayback>().isEmpty())
        owner.stop()
    }
}
