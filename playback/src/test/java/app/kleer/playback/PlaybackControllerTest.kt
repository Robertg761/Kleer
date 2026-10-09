package app.kleer.playback

import app.kleer.core.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PlaybackControllerTest {
    private fun selection(resume: Long = 0, payload: String = """{"url":"https://media.test/opaque?secret=private","behaviorHints":{"videoHash":"hash","videoSize":123,"filename":"movie.mkv"}}""") =
        SelectedStream("series", "kitsu:123:7", StreamDescriptor("addon", Json.parseToJsonElement(payload).jsonObject), resume, "kitsu:123")
    private class Engine(private val failPrepare: Boolean = false) : PlaybackEngine {
        var listener: (EngineEvent) -> Unit = {}
        var initial = -1L
        var released = false
        val addedSubtitles = mutableListOf<ExternalSubtitle>()
        override var positionMs = 0L
        override var durationMs = 125_000L
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) { this.listener = listener; initial = request.resumeMs; positionMs = initial; if (failPrepare) throw IllegalArgumentException("private-url") }
        override fun play() {}
        override fun pause() {}
        override fun seekTo(positionMs: Long) { this.positionMs = positionMs }
        override fun selectAudio(trackId: String) {}
        override fun selectSubtitle(trackId: String?) {}
        override fun addSubtitles(tracks: List<ExternalSubtitle>) { addedSubtitles.addAll(tracks) }
        override fun release() { released = true }
    }
    @Test fun replacementUsesExplicitNinetySecondResumeAndIgnoresStoppedCallback() = runTest {
        val engines = mutableListOf<Engine>()
        val commands = mutableListOf<CoreCommand>()
        val controller = PlaybackController(backgroundScope, { Engine().also(engines::add) }, { commands += it; CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        controller.play(selection(90_000)); runCurrent()
        assertTrue(engines[0].released)
        assertEquals(90_000L, engines[1].initial)
        assertEquals("kitsu:123", (commands.filterIsInstance<CoreCommand.StartPlayback>().last()).metaId)
        controller.stop(); runCurrent()
        engines[1].listener(EngineEvent.Playing)
        assertEquals(PlaybackPhase.IDLE, controller.state.value.phase)
        assertTrue(engines[1].released)
    }
    @Test fun reportsIdentityAndProgressOnSeekPauseAndStop() = runTest {
        val engine = Engine(); val commands = mutableListOf<CoreCommand>()
        val controller = PlaybackController(backgroundScope, {engine}, {commands += it; CoreCommandResult.Success})
        controller.play(selection()); runCurrent()
        controller.seekTo(30_000); controller.pause(); controller.stop(); runCurrent()
        assertTrue(commands.filterIsInstance<CoreCommand.ReportPlayback>().any { it.positionMs == 30_000L && it.seek })
        assertTrue(commands.filterIsInstance<CoreCommand.ReportPlayback>().any { it.positionMs == 30_000L && it.paused })
        assertTrue(commands.last() is CoreCommand.StopPlayback)
    }
    @Test fun unsupportedSourcesNeverInstantiateEngine() = runTest {
        var count = 0
        val controller = PlaybackController(backgroundScope, { count++; Engine() }, { CoreCommandResult.Success })
        controller.play(selection(90_000, payload = """{"infoHash":"synthetic"}""")); runCurrent()
        assertEquals(PlaybackFailure.UNSUPPORTED_TORRENT, controller.state.value.failure)
        assertEquals(90_000L, controller.state.value.positionMs)
        controller.play(selection(payload = """{"nzbUrl":"https://private.test/token"}""")); runCurrent()
        assertEquals(PlaybackFailure.UNSUPPORTED_NZB, controller.state.value.failure)
        controller.play(selection(payload = """{"nzbUrls":["https://private.test/file.nzb"],"servers":[]}""")); runCurrent()
        assertEquals(PlaybackFailure.UNSUPPORTED_NZB, controller.state.value.failure)
        assertEquals(0, count)
    }
    @Test fun subtitleMetadataAndErrorsNeverExposeSecrets() = runTest {
        val engine = Engine(); val commands = mutableListOf<CoreCommand>()
        val controller = PlaybackController(backgroundScope, {engine}, {commands += it; CoreCommandResult.Success})
        controller.play(selection()); runCurrent()
        val params = commands.filterIsInstance<CoreCommand.SetVideoParameters>().single()
        assertEquals("hash", params.videoHash); assertEquals(123L, params.videoSize); assertEquals("movie.mkv", params.filename)
        engine.listener(EngineEvent.Failed(PlaybackFailure.EXPIRED))
        assertEquals(PlaybackFailure.EXPIRED, controller.state.value.failure)
        assertFalse(controller.state.value.toString().contains("private"))
        assertFalse(PlaybackRequest(selection(), emptyList()).toString().contains("secret"))
    }
    @Test fun returningFromFailureDoesNotEraseTheRecoverableFailure() = runTest {
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        engine.listener(EngineEvent.Failed(PlaybackFailure.CODEC))
        controller.pause()
        assertEquals(PlaybackPhase.FAILED, controller.state.value.phase)
        assertEquals(PlaybackFailure.CODEC, controller.state.value.failure)
    }
    @Test fun optionalSubtitleResolutionDoesNotDelayVideoAndCannotUpdateStoppedEngine() = runTest {
        val pending = kotlinx.coroutines.CompletableDeferred<List<ExternalSubtitle>>()
        val engine = Engine()
        var created = 0
        val controller = PlaybackController(backgroundScope, { created++; engine }, { CoreCommandResult.Success }, SubtitleResolver { _, _, _ ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { pending.await() }
        })
        controller.play(selection()); runCurrent()
        assertEquals(1, created)
        controller.stop()
        pending.complete(listOf(ExternalSubtitle("late", "en", "https://media.test/en.vtt"))); runCurrent()
        assertTrue(engine.addedSubtitles.isEmpty())
        assertTrue(engine.released)
        assertEquals(PlaybackPhase.IDLE, controller.state.value.phase)
    }
    @Test fun lateSubtitleTracksReachOnlyTheCurrentEngine() = runTest {
        val pending = kotlinx.coroutines.CompletableDeferred<List<ExternalSubtitle>>()
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success }, SubtitleResolver { _, _, _ -> pending.await() })
        controller.play(selection()); runCurrent()
        assertEquals(0L, engine.initial)
        pending.complete(listOf(ExternalSubtitle("late", "en", "https://media.test/en.vtt"))); runCurrent()
        assertEquals("late", engine.addedSubtitles.single().id)
    }
    @Test fun systemSessionStopReleasesEngineAndSavesProgress() = runTest {
        val engine = Engine(); val commands = mutableListOf<CoreCommand>()
        val controller = PlaybackController(backgroundScope, {engine}, {commands += it; CoreCommandResult.Success})
        controller.play(selection(90_000)); runCurrent()
        engine.listener(EngineEvent.Playing)
        engine.listener(EngineEvent.Stopped); runCurrent()
        assertTrue(engine.released)
        assertEquals(PlaybackPhase.IDLE, controller.state.value.phase)
        assertTrue(commands.filterIsInstance<CoreCommand.ReportPlayback>().any { it.positionMs == 90_000L && it.paused })
        assertTrue(commands.last() is CoreCommand.StopPlayback)
    }

    @Test fun explicitStopEndsServiceButReplacementDoesNotEndNewSession() = runTest {
        var serviceStops = 0
        val controller = PlaybackController(backgroundScope, { Engine() }, { CoreCommandResult.Success }, onStopped = { serviceStops++ })
        controller.play(selection()); runCurrent()
        controller.play(selection(90_000)); runCurrent()
        assertEquals(0, serviceStops)
        controller.stop(); runCurrent()
        assertEquals(1, serviceStops)
    }

    @Test fun failedPreparationReleasesPartiallyCreatedPlayerAndService() = runTest {
        val engine = Engine(failPrepare = true)
        var serviceStops = 0
        val controller = PlaybackController(backgroundScope, {engine}, { CoreCommandResult.Success }, onStopped = { serviceStops++ })
        controller.play(selection()); runCurrent()
        assertTrue(engine.released)
        assertEquals(1, serviceStops)
        assertEquals(PlaybackFailure.SOURCE, controller.state.value.failure)
        assertFalse(controller.state.value.toString().contains("private-url"))
    }

    @Test fun directSourceWithNullOptionalTorrentFieldsStillPlays() = runTest {
        var created = 0
        val controller = PlaybackController(backgroundScope, { created++; Engine() }, { CoreCommandResult.Success })
        controller.play(selection(payload = """{"url":"https://media.test/movie.mp4","infoHash":null,"nzbUrl":null}""")); runCurrent()
        assertEquals(1, created)
        assertNull(controller.state.value.failure)
    }

    @Test fun replacementRejectsOldSubtitleCompletion() = runTest {
        val pending = kotlinx.coroutines.CompletableDeferred<List<ExternalSubtitle>>()
        val engines = mutableListOf<Engine>()
        var lookups = 0
        val controller = PlaybackController(backgroundScope, { Engine().also(engines::add) }, { CoreCommandResult.Success }, SubtitleResolver { _, _, _ ->
            if (lookups++ == 0) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { pending.await() }
            else listOf(ExternalSubtitle("current", "en", "https://media.test/current.vtt"))
        })
        controller.play(selection()); runCurrent()
        controller.play(selection(90_000)); runCurrent()
        pending.complete(listOf(ExternalSubtitle("old", "en", "https://media.test/old.vtt"))); runCurrent()
        assertTrue(engines[0].addedSubtitles.isEmpty())
        assertEquals(listOf("current"), engines[1].addedSubtitles.map { it.id })
        assertEquals(90_000L, engines[1].initial)
    }

    @Test fun thrownStartFailureDoesNotPrepareAndQueueRecoversForNextSession() = runTest {
        var starts = 0; var created = 0
        val commands = mutableListOf<CoreCommand>()
        val controller = PlaybackController(backgroundScope, { created++; Engine() }, {
            commands += it
            if (it is CoreCommand.StartPlayback && starts++ == 0) throw IllegalStateException("https://private.test/token")
            CoreCommandResult.Success
        })
        controller.play(selection(90_000)); runCurrent()
        assertEquals(0, created)
        assertEquals(PlaybackFailure.CORE_STARTUP, controller.state.value.failure)
        assertEquals(90_000L, controller.state.value.positionMs)
        assertFalse(commands.any { it is CoreCommand.SetVideoParameters })
        assertFalse(controller.state.value.toString().contains("private.test"))
        controller.play(selection(90_000)); runCurrent()
        assertEquals(1, created)
        assertNull(controller.state.value.failure)
    }
    @Test fun returnedCoreFailurePreventsEnginePreparation() = runTest {
        var created = 0
        val controller = PlaybackController(backgroundScope, { created++; Engine() }, {
            if (it is CoreCommand.StartPlayback) CoreCommandResult.Failure(CoreError(CoreOperation.PLAYBACK, "command", CoreErrorCategory.INVALID_INPUT))
            else CoreCommandResult.Success
        })
        controller.play(selection()); runCurrent()
        assertEquals(0, created)
        assertEquals(PlaybackFailure.CORE_STARTUP, controller.state.value.failure)
    }
    @Test fun progressFailureIsVisibleAndCanBeRetriedWithoutRestartingVideo() = runTest {
        val engine = Engine(); var created = 0; var reports = 0
        val controller = PlaybackController(backgroundScope, { created++; engine }, {
            if (it is CoreCommand.ReportPlayback && reports++ == 0) CoreCommandResult.Failure(CoreError(CoreOperation.STORAGE, "command", CoreErrorCategory.STORAGE))
            else CoreCommandResult.Success
        })
        controller.play(selection()); runCurrent()
        controller.seekTo(90_000); runCurrent()
        assertEquals(CoreErrorCategory.STORAGE, controller.state.value.progressFailure)
        controller.retryProgress(); runCurrent()
        assertEquals(2, reports)
        assertEquals(1, created)
        assertNull(controller.state.value.progressFailure)
        assertEquals(90_000L, engine.positionMs)
    }
    @Test fun delayedOldReportFailureCannotWarnOrRetryAgainstReplacement() = runTest {
        val pending = kotlinx.coroutines.CompletableDeferred<CoreCommandResult>()
        var reports = 0
        val controller = PlaybackController(backgroundScope, { Engine() }, {
            if (it is CoreCommand.ReportPlayback && reports++ == 0) pending.await() else CoreCommandResult.Success
        })
        controller.play(selection()); runCurrent()
        controller.seekTo(30_000); runCurrent()
        controller.play(selection(90_000)); runCurrent()
        pending.complete(CoreCommandResult.Failure(CoreError(CoreOperation.STORAGE, "command", CoreErrorCategory.STORAGE))); runCurrent()
        assertNull(controller.state.value.progressFailure)
        val prior = reports
        controller.retryProgress(); runCurrent()
        assertEquals(prior, reports)
    }

    @Test fun stoppedSessionSaveCanRetryWithoutAnEngineAndEndsCoreSession() = runTest {
        val commands = mutableListOf<CoreCommand>(); var reports = 0; var created = 0
        val controller = PlaybackController(backgroundScope, { created++; Engine() }, {
            commands += it
            if (it is CoreCommand.ReportPlayback && reports++ == 0) CoreCommandResult.Failure(CoreError(CoreOperation.STORAGE, "command", CoreErrorCategory.STORAGE))
            else CoreCommandResult.Success
        })
        controller.play(selection(90_000)); runCurrent()
        controller.stop(); runCurrent()
        assertEquals(CoreErrorCategory.STORAGE, controller.state.value.progressFailure)
        controller.retryProgress(); runCurrent()
        assertEquals(1, created)
        assertEquals(2, reports)
        assertEquals(2, commands.filterIsInstance<CoreCommand.StartPlayback>().size)
        assertTrue(commands.last() is CoreCommand.StopPlayback)
        assertEquals(PlaybackPhase.IDLE, controller.state.value.phase)
        assertNull(controller.state.value.progressFailure)
    }

    @Test fun immediateStopSaveFailureRemainsVisible() = runTest {
        val immediate = kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
        val controller = PlaybackController(immediate, { Engine() }, {
            if (it is CoreCommand.ReportPlayback) CoreCommandResult.Failure(CoreError(CoreOperation.STORAGE, "command", CoreErrorCategory.STORAGE))
            else CoreCommandResult.Success
        })
        controller.play(selection(90_000))
        controller.stop()
        assertEquals(PlaybackPhase.IDLE, controller.state.value.phase)
        assertEquals(CoreErrorCategory.STORAGE, controller.state.value.progressFailure)
    }

    @Test fun replacementCancelsStoppedSessionRetryBeforeItCanReportAgainstNewPlayer() = runTest {
        val pending = kotlinx.coroutines.CompletableDeferred<CoreCommandResult>()
        val engines = mutableListOf<Engine>(); var starts = 0; var reports = 0
        val controller = PlaybackController(backgroundScope, { Engine().also(engines::add) }, {
            when {
                it is CoreCommand.StartPlayback && ++starts == 2 -> pending.await()
                it is CoreCommand.ReportPlayback -> { reports++; CoreCommandResult.Failure(CoreError(CoreOperation.STORAGE, "command", CoreErrorCategory.STORAGE)) }
                else -> CoreCommandResult.Success
            }
        })
        controller.play(selection(90_000)); runCurrent()
        controller.stop(); runCurrent()
        controller.retryProgress(); runCurrent()
        controller.play(selection(120_000)); runCurrent()
        pending.complete(CoreCommandResult.Success); runCurrent()
        assertEquals(1, reports)
        assertEquals(120_000L, engines.last().initial)
        assertNull(controller.state.value.progressFailure)
    }

    @Test fun nativeLibraryFailureStaysVisibleUntilMatchingPersistenceRecovery() = runTest {
        val errors = kotlinx.coroutines.flow.MutableStateFlow<List<CoreError>>(emptyList())
        val library = CoreError(CoreOperation.STORAGE, "runtime-library", CoreErrorCategory.STORAGE)
        val profile = CoreError(CoreOperation.STORAGE, "runtime-profile", CoreErrorCategory.STORAGE)
        val commands = mutableListOf<CoreCommand>()
        val controller = PlaybackController(backgroundScope, { Engine() }, { commands += it; CoreCommandResult.Success }, runtimeErrors = errors)
        controller.play(selection()); runCurrent()
        errors.value = listOf(library, profile); runCurrent()
        assertEquals(CoreErrorCategory.STORAGE, controller.state.value.progressFailure)
        controller.seekTo(90_000); runCurrent() // Synchronous acceptance is not a completed write.
        assertEquals(CoreErrorCategory.STORAGE, controller.state.value.progressFailure)
        errors.value = listOf(library); runCurrent() // Profile recovery cannot acknowledge library failure.
        assertEquals(CoreErrorCategory.STORAGE, controller.state.value.progressFailure)
        controller.retryProgress(); runCurrent()
        assertTrue(commands.last() is CoreCommand.RetryLibraryPersistence)
        assertEquals(CoreErrorCategory.STORAGE, controller.state.value.progressFailure)
        errors.value = emptyList(); runCurrent()
        assertNull(controller.state.value.progressFailure)
        assertFalse(controller.state.value.canRetryProgress)
    }
    @Test fun nativeStorageWarningSurvivesStopAndReplacementWithoutReplayingOldProgress() = runTest {
        val errors = kotlinx.coroutines.flow.MutableStateFlow<List<CoreError>>(emptyList())
        val pending = kotlinx.coroutines.CompletableDeferred<CoreCommandResult>()
        val commands = mutableListOf<CoreCommand>()
        val engines = mutableListOf<Engine>()
        val controller = PlaybackController(backgroundScope, { Engine().also(engines::add) }, {
            commands += it
            if (it is CoreCommand.RetryLibraryPersistence) pending.await() else CoreCommandResult.Success
        }, runtimeErrors = errors)
        controller.play(selection(90_000)); runCurrent()
        errors.value = listOf(CoreError(CoreOperation.STORAGE, "runtime-library", CoreErrorCategory.STORAGE)); runCurrent()
        controller.stop(); runCurrent()
        assertEquals(CoreErrorCategory.STORAGE, controller.state.value.progressFailure)
        controller.retryProgress(); runCurrent()
        val reportCount = commands.filterIsInstance<CoreCommand.ReportPlayback>().size
        controller.play(selection(120_000)); runCurrent()
        errors.value = emptyList(); runCurrent()
        pending.complete(CoreCommandResult.Failure(CoreError(CoreOperation.STORAGE, "command", CoreErrorCategory.STORAGE))); runCurrent()
        assertEquals(reportCount, commands.filterIsInstance<CoreCommand.ReportPlayback>().size)
        assertEquals(120_000L, engines.last().initial)
        assertNull(controller.state.value.progressFailure)
    }

    @Test fun rejectedPersistenceRetryRemainsRetryableAndMatchingRecoveryClearsWarning() = runTest {
        val errors = kotlinx.coroutines.flow.MutableStateFlow<List<CoreError>>(emptyList())
        val controller = PlaybackController(backgroundScope, { Engine() }, {
            if (it is CoreCommand.RetryLibraryPersistence) CoreCommandResult.Failure(CoreError(CoreOperation.STORAGE, "command", CoreErrorCategory.UNAVAILABLE))
            else CoreCommandResult.Success
        }, runtimeErrors = errors)
        controller.play(selection()); runCurrent()
        errors.value = listOf(CoreError(CoreOperation.STORAGE, "runtime-library", CoreErrorCategory.STORAGE)); runCurrent()
        controller.retryProgress(); runCurrent()
        assertEquals(CoreErrorCategory.STORAGE, controller.state.value.progressFailure)
        assertTrue(controller.state.value.canRetryProgress)
        errors.value = emptyList(); runCurrent()
        assertNull(controller.state.value.progressFailure)
        assertFalse(controller.state.value.canRetryProgress)
    }

}
