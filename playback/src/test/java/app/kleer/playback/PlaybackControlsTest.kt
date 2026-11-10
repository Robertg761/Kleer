package app.kleer.playback

import app.kleer.core.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Controller contract tests: native history remains media milliseconds and has one seek owner. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PlaybackControlsTest {
    private fun selection(resume: Long = 0, torrent: Boolean = false) = SelectedStream(
        "movie", "fixture", StreamDescriptor("fixture", buildJsonObject {
            if (torrent) put("infoHash", "0123456789012345678901234567890123456789")
            else put("url", "https://media.test/private")
        }), resume)

    private class Engine : PlaybackEngine {
        var listener: (EngineEvent) -> Unit = {}
        lateinit var request: PlaybackRequest
        val options = mutableListOf<PlaybackOptions>()
        val seeks = mutableListOf<Long>()
        var plays = 0
        var pauses = 0
        var releases = 0
        var apply: (() -> Unit)? = null
        var seek: ((Long) -> Unit)? = null
        var sessionSeekTo: ((Long) -> Unit)? = null
        var sessionSeekBy: ((Long) -> Unit)? = null
        val steps = mutableListOf<Long>()
        var controlsBoundBeforePrepare = false
        var stepBeforePrepare: Long? = null
        override var positionMs = 0L
        override var durationMs = 125_000L
        override var bufferedPositionMs = 0L
        override var progressReady = true
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
            controlsBoundBeforePrepare = sessionSeekTo != null && sessionSeekBy != null
            stepBeforePrepare = steps.lastOrNull()
            this.request = request; this.listener = listener; positionMs = request.resumeMs
        }
        override fun bindSessionControls(seekTo: (Long) -> Unit, seekBy: (Long) -> Unit) { sessionSeekTo = seekTo; sessionSeekBy = seekBy }
        override fun updateSeekStep(stepMs: Long) { steps += stepMs }
        override fun applyOptions(options: PlaybackOptions) { this.options += options; apply?.invoke() }
        override fun play() { plays++ }
        override fun pause() { pauses++ }
        override fun seekTo(positionMs: Long) { seeks += positionMs; seek?.invoke(positionMs) ?: run { this.positionMs = positionMs } }
        override fun selectAudio(trackId: String) {}
        override fun selectSubtitle(trackId: String?) {}
        override fun release() { releases++ }
        fun capabilities(seekability: Seekability, speed: Boolean = true) = listener(EngineEvent.Capabilities(speed, seekability))
    }

    @Test fun latestOptionsDuringBothCoreAcknowledgmentsReachFirstPausedRequest() = runTest {
        val start = CompletableDeferred<CoreCommandResult>()
        val parameters = CompletableDeferred<CoreCommandResult>()
        val engines = mutableListOf<Engine>()
        val owner = PlaybackController(backgroundScope, { Engine().also(engines::add) }, {
            when (it) {
                is CoreCommand.StartPlayback -> start.await()
                is CoreCommand.SetVideoParameters -> parameters.await()
                else -> CoreCommandResult.Success
            }
        })
        owner.updatePreferences(PlaybackPreferences(PlaybackOptions(1.1f, VideoFit.CROP)))
        owner.play(selection(90_000)); runCurrent()
        owner.pause()
        owner.updatePreferences(PlaybackPreferences(PlaybackOptions(1.5f, VideoFit.STRETCH), seekStepMs = 20_000))
        assertTrue(engines.isEmpty())
        start.complete(CoreCommandResult.Success); runCurrent()
        owner.updatePreferences(PlaybackPreferences(PlaybackOptions(1.75f, VideoFit.CROP), seekStepMs = 5_000))
        assertTrue(engines.isEmpty())
        parameters.complete(CoreCommandResult.Success); runCurrent()
        val engine = engines.single()
        assertEquals(owner.state.value.preferences.options, engine.request.options)
        assertEquals(1.75f, engine.request.options.speed, 0f)
        assertFalse(engine.request.playWhenReady)
        assertEquals(90_000L, engine.request.resumeMs)
        assertEquals(0, engine.plays)
        owner.stop()
    }

    @Test fun optionChangesDuringUnresolvedTorrentRetainPositionAndPauseWithoutHistory() = runTest {
        val engine = Engine().apply { progressReady = false }
        val commands = mutableListOf<CoreCommand>()
        val owner = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success })
        owner.play(selection(90_000, torrent = true)); runCurrent()
        owner.pause()
        val preferences = PlaybackPreferences(PlaybackOptions(1.1f, VideoFit.CROP), seekStepMs = 30_000)
        owner.updatePreferences(preferences)
        engine.listener(EngineEvent.Buffering)
        advanceTimeBy(5_001); runCurrent()
        assertEquals(listOf(preferences.options), engine.options)
        assertEquals(90_000L, owner.state.value.positionMs)
        assertFalse(owner.state.value.playWhenReady)
        assertEquals(PlaybackPhase.PAUSED, owner.state.value.phase)
        assertEquals(0, engine.plays)
        assertTrue(commands.filterIsInstance<CoreCommand.ReportPlayback>().isEmpty())
        owner.stop()
    }

    @Test fun preferenceEqualityAndNonOptionChangesDoNotReapplyEngineOptions() = runTest {
        val engine = Engine()
        val commands = mutableListOf<CoreCommand>()
        val owner = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success })
        owner.play(selection()); runCurrent()
        val preferences = PlaybackPreferences(PlaybackOptions(1.25f, VideoFit.CROP))
        owner.updatePreferences(preferences)
        owner.updatePreferences(preferences.copy())
        owner.updatePreferences(preferences.copy(seekStepMs = 60_000, progressiveSeeking = false, timeDisplay = TimeDisplay.REMAINING))
        assertEquals(listOf(preferences.options), engine.options)
        assertTrue(commands.filterIsInstance<CoreCommand.ReportPlayback>().isEmpty())
        assertEquals(0, engine.plays)
        owner.stop()
    }

    @Test fun directTorrentAndDirectReplacementRetainPreferencesAndRejectPreviousFeedback() = runTest {
        val engines = mutableListOf<Engine>()
        val owner = PlaybackController(backgroundScope, { Engine().also(engines::add) }, { CoreCommandResult.Success })
        val preferences = PlaybackPreferences(PlaybackOptions(1.1f, VideoFit.STRETCH), seekStepMs = 20_000)
        owner.updatePreferences(preferences)
        for (torrent in listOf(false, true, false)) {
            owner.play(selection(90_000, torrent)); runCurrent()
            assertEquals(preferences, owner.state.value.preferences)
            assertEquals(preferences.options, engines.last().request.options)
            assertEquals(Seekability.UNKNOWN, owner.state.value.seekability)
        }
        val active = engines.last()
        active.listener(EngineEvent.Parameters(1.1f))
        active.capabilities(Seekability.SEEKABLE)
        val before = owner.state.value
        for (old in engines.dropLast(1)) {
            assertEquals(1, old.releases)
            old.listener(EngineEvent.Parameters(2f))
            old.capabilities(Seekability.UNSEEKABLE, speed = false)
            old.positionMs = 12
            old.listener(EngineEvent.PositionDiscontinuity)
        }
        assertEquals(before, owner.state.value)
        owner.stop()
    }

    @Test fun optimisticThenCorrectedAndCustomExternalSpeedUseLatestFeedbackWithoutRecursiveApply() = runTest {
        val engine = Engine()
        val commands = mutableListOf<CoreCommand>()
        val owner = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success })
        owner.play(selection()); runCurrent()
        engine.apply = {
            engine.listener(EngineEvent.Parameters(1.5f))
            engine.listener(EngineEvent.Parameters(1.1f))
        }
        owner.updatePreferences(PlaybackPreferences(PlaybackOptions(1.5f)))
        assertEquals(1, engine.options.size)
        assertEquals(1.1f, owner.state.value.effectiveSpeed, 0f)
        assertEquals(1.1f, owner.state.value.preferences.options.speed, 0f)
        engine.apply = null
        owner.updatePreferences(owner.state.value.preferences.copy(options = owner.state.value.preferences.options.copy(videoFit = VideoFit.CROP)))
        assertEquals(1.1f, engine.options.last().speed, 0f)
        engine.listener(EngineEvent.Parameters(1.1f))
        assertEquals(2, engine.options.size)
        assertTrue(commands.filterIsInstance<CoreCommand.ReportPlayback>().isEmpty())
        owner.stop()
    }

    @Test fun invalidExternalParameterFeedbackCannotCorruptPreferencesOrEffectiveSpeed() = runTest {
        val engine = Engine()
        val owner = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        owner.play(selection()); runCurrent()
        engine.listener(EngineEvent.Parameters(1.1f))
        for (invalid in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            engine.listener(EngineEvent.Parameters(invalid))
            assertEquals(1.1f, owner.state.value.effectiveSpeed, 0f)
            assertEquals(1.1f, owner.state.value.preferences.options.speed, 0f)
        }
        assertTrue(engine.options.isEmpty())
        owner.stop()
    }

    @Test fun optionsAndCapabilityFeedbackPreserveExactPendingHistoryRetry() = runTest {
        val engine = Engine()
        val commands = mutableListOf<CoreCommand>()
        var reports = 0
        val owner = PlaybackController(backgroundScope, { engine }, {
            commands += it
            if (it is CoreCommand.ReportPlayback && reports++ == 0)
                CoreCommandResult.Failure(CoreError(CoreOperation.STORAGE, "command", CoreErrorCategory.STORAGE))
            else CoreCommandResult.Success
        })
        owner.play(selection()); runCurrent()
        owner.seekTo(30_000); runCurrent()
        val failed = commands.filterIsInstance<CoreCommand.ReportPlayback>().single()
        owner.updatePreferences(PlaybackPreferences(PlaybackOptions(1.5f, VideoFit.CROP)))
        engine.listener(EngineEvent.Parameters(1.1f))
        engine.capabilities(Seekability.SEEKABLE)
        engine.bufferedPositionMs = 60_000
        engine.listener(EngineEvent.PositionDiscontinuity)
        assertEquals(CoreErrorCategory.STORAGE, owner.state.value.progressFailure)
        assertTrue(owner.state.value.canRetryProgress)
        assertEquals(1, reports)
        owner.retryProgress(); runCurrent()
        assertEquals(listOf(failed, failed), commands.filterIsInstance<CoreCommand.ReportPlayback>())
        assertEquals(1, commands.filterIsInstance<CoreCommand.StartPlayback>().size)
        assertNull(owner.state.value.progressFailure)
        owner.stop()
    }

    @Test fun reentrantOptionFailureRetainsTerminalProgressWarningAndRejectsLaterFeedback() = runTest {
        val engine = Engine()
        val commands = mutableListOf<CoreCommand>()
        val errors = MutableStateFlow(listOf(CoreError(CoreOperation.STORAGE, "runtime-library", CoreErrorCategory.STORAGE)))
        var stops = 0
        val owner = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success }, onStopped = { stops++ }, runtimeErrors = errors)
        owner.play(selection(90_000)); runCurrent()
        engine.apply = { engine.listener(EngineEvent.Failed(PlaybackFailure.TORRENT_STORAGE)) }
        owner.updatePreferences(PlaybackPreferences(PlaybackOptions(1.5f, VideoFit.CROP)))
        runCurrent()
        assertEquals(PlaybackPhase.FAILED, owner.state.value.phase)
        assertEquals(PlaybackFailure.TORRENT_STORAGE, owner.state.value.failure)
        assertFalse(owner.state.value.playWhenReady)
        assertEquals(90_000L, owner.state.value.positionMs)
        assertEquals(CoreErrorCategory.STORAGE, owner.state.value.progressFailure)
        assertTrue(owner.state.value.canRetryProgress)
        assertEquals(1, engine.releases)
        assertEquals(1, stops)
        assertEquals(90_000L, commands.filterIsInstance<CoreCommand.ReportPlayback>().single().positionMs)
        assertTrue(commands.last() is CoreCommand.StopPlayback)
        val terminal = owner.state.value
        engine.listener(EngineEvent.Parameters(2f)); engine.capabilities(Seekability.SEEKABLE)
        assertEquals(terminal, owner.state.value)
    }

    @Test fun synchronousReplacementDuringOptionCallCannotOverwriteNewGeneration() = runTest {
        val engines = mutableListOf<Engine>()
        val owner = PlaybackController(backgroundScope, { Engine().also(engines::add) }, { CoreCommandResult.Success })
        owner.play(selection()); runCurrent()
        engines.first().apply = { owner.play(selection(90_000, torrent = true)) }
        owner.updatePreferences(PlaybackPreferences(PlaybackOptions(1.25f, VideoFit.CROP)))
        runCurrent()
        assertEquals(2, engines.size)
        assertEquals(90_000L, owner.state.value.positionMs)
        assertEquals(90_000L, engines.last().request.resumeMs)
        assertEquals(owner.state.value.preferences.options, engines.last().request.options)
        assertEquals(1, engines.first().releases)
        owner.stop()
    }

    @Test fun uiSamplesEveryHalfSecondButNativeReportsOnlyEveryFiveSeconds() = runTest {
        val engine = Engine()
        val commands = mutableListOf<CoreCommand>()
        val owner = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success })
        owner.play(selection()); runCurrent(); engine.listener(EngineEvent.Playing)
        engine.positionMs = 7_500; engine.bufferedPositionMs = 20_000
        advanceTimeBy(500); runCurrent()
        assertEquals(7_500L, owner.state.value.positionMs)
        assertEquals(20_000L, owner.state.value.bufferedPositionMs)
        assertTrue(commands.filterIsInstance<CoreCommand.ReportPlayback>().isEmpty())
        advanceTimeBy(4_499); runCurrent()
        assertTrue(commands.filterIsInstance<CoreCommand.ReportPlayback>().isEmpty())
        engine.positionMs = 17_500
        advanceTimeBy(1); runCurrent()
        val report = commands.filterIsInstance<CoreCommand.ReportPlayback>().single()
        assertEquals(17_500L, report.positionMs)
        // The first report of a playback syncs the core's offset exactly (Seek): TimeChanged only moves it forward.
        assertTrue(report.seek); assertFalse(report.ended)
        engine.positionMs = 22_500
        advanceTimeBy(5_000); runCurrent()
        val reports = commands.filterIsInstance<CoreCommand.ReportPlayback>()
        assertEquals(2, reports.size)
        assertFalse(reports.last().seek)
        owner.stop()
    }

    @Test fun immediatePauseSamplesActualMediaTimeAndDoesNotScaleBySpeed() = runTest {
        val engine = Engine()
        val commands = mutableListOf<CoreCommand>()
        val owner = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success })
        owner.play(selection()); runCurrent()
        owner.updatePreferences(PlaybackPreferences(PlaybackOptions(2f)))
        engine.positionMs = 30_123; engine.bufferedPositionMs = 50_000
        owner.pause(); runCurrent()
        assertEquals(30_123L, owner.state.value.positionMs)
        assertEquals(50_000L, owner.state.value.bufferedPositionMs)
        val report = commands.filterIsInstance<CoreCommand.ReportPlayback>().single()
        assertEquals(30_123L, report.positionMs); assertTrue(report.paused)
        assertTrue("first report syncs the core offset", report.seek)
        owner.stop()
    }

    @Test fun relativeSeekUsesActualPositionWithDurationClampAndSaturatedArithmetic() = runTest {
        val engine = Engine()
        val commands = mutableListOf<CoreCommand>()
        val owner = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success })
        owner.play(selection()); runCurrent(); engine.capabilities(Seekability.SEEKABLE)
        engine.positionMs = 120_000
        owner.seekBy(Long.MAX_VALUE); runCurrent()
        // Forward steps stop just short of the end so a step never ends the video (and starts autoplay).
        assertEquals(123_000L, engine.seeks.last())
        assertFalse(commands.filterIsInstance<CoreCommand.ReportPlayback>().last().ended)
        owner.seekBy(Long.MIN_VALUE); runCurrent()
        assertEquals(0L, engine.seeks.last())
        engine.durationMs = 0; engine.positionMs = Long.MAX_VALUE - 1
        owner.seekBy(Long.MAX_VALUE); runCurrent()
        assertEquals(Long.MAX_VALUE, engine.seeks.last())
        assertEquals(3, commands.filterIsInstance<CoreCommand.ReportPlayback>().count { it.seek })
        owner.stop()
    }

    @Test fun absoluteSeekClampsKnownDurationAndRejectsKnownUnseekable() = runTest {
        val engine = Engine()
        val commands = mutableListOf<CoreCommand>()
        val owner = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success })
        owner.play(selection()); runCurrent(); engine.capabilities(Seekability.SEEKABLE)
        owner.seekTo(Long.MAX_VALUE); runCurrent()
        assertEquals(listOf(125_000L), engine.seeks)
        engine.capabilities(Seekability.UNSEEKABLE)
        owner.seekTo(5_000); owner.seekBy(-10_000); runCurrent()
        assertEquals(listOf(125_000L), engine.seeks)
        assertEquals(1, commands.filterIsInstance<CoreCommand.ReportPlayback>().count { it.seek })
        owner.stop()
    }

    @Test fun unresolvedSeekRetainsPendingResumeWithoutWritingPlaceholderHistory() = runTest {
        val engine = Engine().apply { progressReady = false; durationMs = 0 }
        val commands = mutableListOf<CoreCommand>()
        val owner = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success })
        owner.play(selection(90_000, torrent = true)); runCurrent()
        assertEquals(Seekability.UNKNOWN, owner.state.value.seekability)
        owner.seekBy(20_000); runCurrent()
        assertEquals(listOf(110_000L), engine.seeks)
        assertEquals(110_000L, owner.state.value.positionMs)
        assertTrue(commands.filterIsInstance<CoreCommand.ReportPlayback>().isEmpty())
        owner.stop()
    }

    @Test fun synchronousAndDeferredDiscontinuitiesRefreshActualStateWithoutDuplicateSeekReports() = runTest {
        val engine = Engine()
        val commands = mutableListOf<CoreCommand>()
        val owner = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success })
        owner.play(selection()); runCurrent(); engine.capabilities(Seekability.SEEKABLE)
        engine.seek = { target ->
            engine.positionMs = target - 500
            engine.listener(EngineEvent.PositionDiscontinuity)
        }
        owner.seekTo(30_000); runCurrent()
        assertEquals(29_500L, owner.state.value.positionMs)
        val report = commands.filterIsInstance<CoreCommand.ReportPlayback>().single()
        assertTrue(report.seek); assertEquals(29_500L, report.positionMs)
        engine.positionMs = 29_700; engine.bufferedPositionMs = 40_000
        engine.listener(EngineEvent.PositionDiscontinuity); runCurrent()
        assertEquals(29_700L, owner.state.value.positionMs)
        assertEquals(40_000L, owner.state.value.bufferedPositionMs)
        assertEquals(1, commands.filterIsInstance<CoreCommand.ReportPlayback>().size)
        owner.stop()
    }

    @Test fun sessionSeekBindingsShareControllerPolicyAndCannotControlReplacement() = runTest {
        val engines = mutableListOf<Engine>()
        val commands = mutableListOf<CoreCommand>()
        val owner = PlaybackController(backgroundScope, { Engine().also(engines::add) }, { commands += it; CoreCommandResult.Success })
        owner.updatePreferences(PlaybackPreferences(seekStepMs = 20_000))
        owner.play(selection(90_000)); runCurrent()
        val old = engines.single()
        assertTrue(old.controlsBoundBeforePrepare)
        assertEquals(20_000L, old.stepBeforePrepare)
        assertEquals(listOf(20_000L), old.steps)
        old.capabilities(Seekability.SEEKABLE)
        old.sessionSeekBy!!(20_000); runCurrent()
        assertEquals(110_000L, old.seeks.single())
        owner.updatePreferences(owner.state.value.preferences.copy(seekStepMs = 5_000))
        assertEquals(5_000L, old.steps.last())
        owner.play(selection(10_000, torrent = true)); runCurrent()
        val active = engines.last()
        assertEquals(listOf(5_000L), active.steps)
        val reportsBefore = commands.filterIsInstance<CoreCommand.ReportPlayback>().size
        old.sessionSeekBy!!(5_000); old.sessionSeekTo!!(120_000); runCurrent()
        assertTrue(active.seeks.isEmpty())
        assertEquals(10_000L, owner.state.value.positionMs)
        assertEquals(reportsBefore, commands.filterIsInstance<CoreCommand.ReportPlayback>().size)
        active.capabilities(Seekability.UNSEEKABLE)
        active.sessionSeekTo!!(30_000); runCurrent()
        assertTrue(active.seeks.isEmpty())
        owner.stop()
    }

    @Test fun replacingAlreadyResolvingSourceChangesOpaqueGenerationAndRejectsOldRestoration() = runTest {
        val engines = mutableListOf<Engine>()
        val owner = PlaybackController(backgroundScope, { Engine().also(engines::add) }, { CoreCommandResult.Success })
        owner.play(selection()); runCurrent()
        val first = owner.state.value.sourceGeneration
        assertEquals(PlaybackPhase.RESOLVING, owner.state.value.phase)
        owner.play(selection(90_000, torrent = true)); runCurrent()
        val second = owner.state.value.sourceGeneration
        assertTrue(second > first)
        assertEquals(PlaybackPhase.RESOLVING, owner.state.value.phase)
        engines.first().listener(EngineEvent.Parameters(2f))
        engines.first().listener(EngineEvent.PositionDiscontinuity)
        assertEquals(second, owner.state.value.sourceGeneration)
        owner.stop()
        assertTrue(owner.state.value.sourceGeneration > second)
    }
}
