package app.kleer.playback

import app.kleer.core.*
import kotlinx.coroutines.launch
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
        var initialPlaying = true
        var released = false
        var failControl: String? = null
        val addedSubtitles = mutableListOf<ExternalSubtitle>()
        override var positionMs = 0L
        override var durationMs = 125_000L
        override var progressReady = true
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) { this.listener = listener; initial = request.resumeMs; initialPlaying = request.playWhenReady; positionMs = initial; if (failPrepare) throw IllegalArgumentException("private-url") }
        override fun play() { if (failControl == "play") listener(EngineEvent.Failed(PlaybackFailure.TORRENT_STORAGE)) }
        override fun pause() { if (failControl == "pause") listener(EngineEvent.Failed(PlaybackFailure.TORRENT_STORAGE)) }
        override fun seekTo(positionMs: Long) {
            if (failControl == "seek") listener(EngineEvent.Failed(PlaybackFailure.TORRENT_STORAGE))
            else this.positionMs = positionMs
        }
        override fun selectAudio(trackId: String) {}
        var selectedSubtitle: String? = null
        override fun selectSubtitle(trackId: String?) { selectedSubtitle = trackId }
        override fun addSubtitles(tracks: List<ExternalSubtitle>) { addedSubtitles.addAll(tracks) }
        override fun release() { released = true }
    }
    @Test fun resumingAnAlreadyCreatedBufferingPlayerDoesNotReturnToSourceResolution() = runTest {
        val engine = Engine().apply { progressReady = false }
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        engine.listener(EngineEvent.Capabilities(true, Seekability.SEEKABLE))
        engine.listener(EngineEvent.Buffering)
        controller.pause(); controller.resume()
        assertEquals(PlaybackPhase.BUFFERING, controller.state.value.phase)
        assertTrue(controller.state.value.playWhenReady)
    }

    @Test fun captionsRestoreTheAddonTrackWithoutForgettingItsLanguage() = runTest {
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        val track = PlaybackTrack("external:one", "Spanish", selected = true, language = "es")
        engine.listener(EngineEvent.Tracks(emptyList(), listOf(track)))
        controller.selectSubtitle(track.id)
        controller.toggleCaptions()
        assertFalse(controller.state.value.preferences.options.subtitlesEnabled)
        engine.listener(EngineEvent.Tracks(emptyList(), listOf(track.copy(selected = false))))
        controller.toggleCaptions()
        assertEquals(track.id, engine.selectedSubtitle)
        assertTrue(controller.state.value.preferences.options.subtitlesEnabled)
        assertEquals("es", controller.state.value.preferences.options.preferredSubtitleLanguage)
    }

    @Test fun captionsRestoreThePendingAddonEvenWhileEmbeddedTextIsVisible() = runTest {
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        val embedded = PlaybackTrack("embedded", "English", selected = true, language = "en")
        val addon = PlaybackTrack("external:two", "French", selected = true, language = "fr", pendingSelection = true)
        engine.listener(EngineEvent.Tracks(emptyList(), listOf(embedded, addon)))
        controller.selectSubtitle(addon.id)
        controller.toggleCaptions()
        engine.listener(EngineEvent.Tracks(emptyList(), listOf(embedded.copy(selected = false),
            addon.copy(selected = false, pendingSelection = false))))
        controller.toggleCaptions()
        assertEquals(addon.id, engine.selectedSubtitle)
        assertEquals("fr", controller.state.value.preferences.options.preferredSubtitleLanguage)
    }

    @Test fun manualLanguageChoicesPersistAcrossSourceChangesAndAutomaticResetsThem() = runTest {
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        engine.listener(EngineEvent.Tracks(listOf(PlaybackTrack("fr", "French", language = "fr_CA")),
            listOf(PlaybackTrack("es", "Spanish", language = "es"))))
        controller.selectAudio("fr"); controller.selectSubtitle("es")
        assertEquals("fr-ca", controller.state.value.preferences.options.preferredAudioLanguage)
        assertEquals("es", controller.state.value.preferences.options.preferredSubtitleLanguage)
        controller.selectSubtitle(null)
        assertFalse(controller.state.value.preferences.options.subtitlesEnabled)
        controller.sleepTimer.schedule(60_000)
        controller.play(selection()); runCurrent()
        assertNull(controller.sleepTimer.remainingMs.value)
        assertEquals("fr-ca", controller.state.value.preferences.options.preferredAudioLanguage)
        assertFalse(controller.state.value.preferences.options.subtitlesEnabled)
        controller.selectAudioAutomatically(); controller.selectSubtitleAutomatically()
        assertNull(controller.state.value.preferences.options.preferredAudioLanguage)
        assertNull(controller.state.value.preferences.options.preferredSubtitleLanguage)
        assertTrue(controller.state.value.preferences.options.subtitlesEnabled)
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
    @Test fun aShortClipUnderTheTitleSavesNothingAndKeepsTheTitlesPlace() = runTest {
        val film = PlaybackMetadata("Film", expectedDurationMs = 169 * 60_000L)
        val engine = Engine().apply { durationMs = 5 * 60_000L }; val commands = mutableListOf<CoreCommand>()
        val controller = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success })
        controller.play(selection(80 * 60_000L), film); runCurrent()
        engine.listener(EngineEvent.Capabilities(true, Seekability.SEEKABLE)); engine.listener(EngineEvent.Playing)
        assertTrue(controller.state.value.shortSource)
        // The engine's own warnings come and go without dropping the short-clip one.
        engine.listener(EngineEvent.Warnings(listOf(PlaybackWarning(PlaybackWarningKind.SLOW_SEEKING))))
        assertEquals(setOf(PlaybackWarningKind.SLOW_SEEKING, PlaybackWarningKind.SHORT_SOURCE), controller.state.value.warnings.map { it.kind }.toSet())
        engine.listener(EngineEvent.Warnings(emptyList()))
        assertTrue(controller.state.value.shortSource)
        engine.positionMs = 120_000; advanceTimeBy(5_001); runCurrent()
        controller.seekTo(200_000); controller.pause()
        engine.positionMs = 5 * 60_000L; engine.listener(EngineEvent.Ended); runCurrent()
        assertEquals(PlaybackPhase.ENDED, controller.state.value.phase)
        assertTrue("the ended card still knows it was a clip", controller.state.value.shortSource)
        assertTrue(commands.none { it is CoreCommand.ReportPlayback })
        // The source chosen next starts where the film was left, not where the clip stopped.
        assertEquals(80 * 60_000L, controller.stopForSourcePicker()); runCurrent()
        assertTrue(commands.none { it is CoreCommand.ReportPlayback })
        assertTrue(commands.last() is CoreCommand.StopPlayback)
    }
    @Test fun aFullLengthSourceAndAnUnknownRuntimeAreSavedAsUsual() = runTest {
        for (metadata in listOf(PlaybackMetadata("Film", expectedDurationMs = 169 * 60_000L), PlaybackMetadata("Film"), null)) {
            // 150 minutes for a listed 169, and a 5 minute video with no listed runtime: both are real.
            val engine = Engine().apply { durationMs = if (metadata?.expectedDurationMs != null) 150 * 60_000L else 5 * 60_000L }
            val commands = mutableListOf<CoreCommand>()
            val controller = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success })
            controller.play(selection(), metadata); runCurrent()
            engine.listener(EngineEvent.Playing)
            assertFalse(controller.state.value.shortSource)
            controller.seekTo(30_000); controller.stop(); runCurrent()
            assertTrue(commands.filterIsInstance<CoreCommand.ReportPlayback>().any { it.positionMs == 30_000L && it.seek })
        }
        // Under a fifth of the listed runtime, but never more than ten minutes: a 15 minute cut of a long film is kept.
        assertTrue(isShortSource(5 * 60_000L, 169 * 60_000L))
        assertFalse(isShortSource(15 * 60_000L, 169 * 60_000L))
        assertTrue(isShortSource(4 * 60_000L, 22 * 60_000L)); assertFalse(isShortSource(5 * 60_000L, 22 * 60_000L))
        assertFalse(isShortSource(0, 169 * 60_000L)); assertFalse(isShortSource(60_000, null)); assertFalse(isShortSource(60_000, 0))
    }
    @Test fun unsupportedSourcesNeverInstantiateEngine() = runTest {
        var count = 0
        val controller = PlaybackController(backgroundScope, { count++; Engine() }, { CoreCommandResult.Success })
        controller.play(selection(payload = """{"nzbUrl":"https://private.test/token"}""")); runCurrent()
        assertEquals(PlaybackFailure.UNSUPPORTED_NZB, controller.state.value.failure)
        controller.play(selection(payload = """{"nzbUrls":["https://private.test/file.nzb"],"servers":[]}""")); runCurrent()
        assertEquals(PlaybackFailure.UNSUPPORTED_NZB, controller.state.value.failure)
        assertEquals(0, count)
    }
    @Test fun torrentAndMagnetUseAcknowledgedCoreStartupBeforeEngineCreation() = runTest {
        for (payload in listOf("""{"infoHash":"0123456789012345678901234567890123456789","fileIdx":2}""",
            """{"url":"magnet:?xt=urn:btih:0123456789012345678901234567890123456789"}""")) {
            val ready = kotlinx.coroutines.CompletableDeferred<CoreCommandResult>()
            val engines = mutableListOf<Engine>()
            val commands = mutableListOf<CoreCommand>()
            val controller = PlaybackController(backgroundScope, { Engine().also(engines::add) }, {
                commands += it
                if (it is CoreCommand.StartPlayback) ready.await() else CoreCommandResult.Success
            })
            controller.play(selection(90_000, payload)); runCurrent()
            assertEquals(PlaybackPhase.RESOLVING, controller.state.value.phase)
            assertTrue(engines.isEmpty())
            ready.complete(CoreCommandResult.Success); runCurrent()
            assertEquals(90_000L, engines.single().initial)
            assertTrue(commands.any { it is CoreCommand.SetVideoParameters })
            controller.stop(); runCurrent()
        }
    }
    @Test fun replacingDirectWithTorrentAndBackRetainsResumeAndRejectsOldEvents() = runTest {
        val engines = mutableListOf<Engine>()
        val commands = mutableListOf<CoreCommand>()
        val controller = PlaybackController(backgroundScope, { Engine().also(engines::add) }, { commands += it; CoreCommandResult.Success })
        controller.play(selection(90_000)); runCurrent()
        controller.play(selection(90_000, """{"infoHash":"0123456789012345678901234567890123456789"}""")); runCurrent()
        assertEquals(2, engines.size)
        assertTrue(engines.first().released)
        assertEquals(90_000L, engines.last().initial)
        engines.first().listener(EngineEvent.Failed(PlaybackFailure.SOURCE))
        assertNull(controller.state.value.failure)
        controller.play(selection(90_000)); runCurrent()
        assertTrue(engines[1].released)
        engines[1].listener(EngineEvent.Stopped)
        assertEquals(PlaybackPhase.RESOLVING, controller.state.value.phase)
        assertEquals(90_000L, engines.last().initial)
        assertEquals(3, commands.filterIsInstance<CoreCommand.StartPlayback>().size)
        controller.stop()
    }
    @Test fun unresolvedEngineCannotOverwriteResumeWithPlaceholderProgress() = runTest {
        val engine = Engine(); val commands = mutableListOf<CoreCommand>()
        val controller = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success })
        controller.play(selection(90_000)); runCurrent()
        engine.progressReady = false; engine.positionMs = 0; engine.durationMs = 0
        engine.listener(EngineEvent.Buffering)
        advanceTimeBy(5_001); runCurrent()
        assertEquals(90_000L, controller.state.value.positionMs)
        assertTrue(commands.filterIsInstance<CoreCommand.ReportPlayback>().isEmpty())
        controller.stop(); runCurrent()
        assertTrue(commands.filterIsInstance<CoreCommand.ReportPlayback>().isEmpty())
        assertTrue(engine.released)
    }
    @Test fun terminalEngineFailureReleasesResourcesAndCannotBeRevivedByLateEvents() = runTest {
        val engine = Engine(); val commands = mutableListOf<CoreCommand>()
        var stops = 0
        val controller = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success }, onStopped = { stops++ })
        controller.play(selection(90_000)); runCurrent()
        engine.listener(EngineEvent.Failed(PlaybackFailure.NETWORK)); runCurrent()
        assertTrue(engine.released)
        assertEquals(1, stops)
        assertEquals(90_000L, controller.state.value.positionMs)
        assertTrue(commands.last() is CoreCommand.StopPlayback)
        engine.listener(EngineEvent.Playing)
        engine.listener(EngineEvent.Buffering)
        assertEquals(PlaybackPhase.FAILED, controller.state.value.phase)
        assertEquals(PlaybackFailure.NETWORK, controller.state.value.failure)
    }
    @Test fun pauseAndSeekDuringCoreStartupAreAppliedToTheFirstEngineRequest() = runTest {
        val ready = kotlinx.coroutines.CompletableDeferred<CoreCommandResult>()
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, {
            if (it is CoreCommand.StartPlayback) ready.await() else CoreCommandResult.Success
        })
        controller.play(selection(90_000)); runCurrent()
        controller.pause(); controller.seekTo(120_000)
        ready.complete(CoreCommandResult.Success); runCurrent()
        assertEquals(120_000L, engine.initial)
        assertFalse(engine.initialPlaying)
        assertEquals(PlaybackPhase.PAUSED, controller.state.value.phase)
        controller.stop()
    }
    @Test fun sourceStatusDoesNotOverridePauseAndSourcePickerCapturesLatestPosition() = runTest {
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.play(selection(90_000)); runCurrent()
        controller.pause()
        engine.listener(EngineEvent.Buffering)
        engine.listener(EngineEvent.SourceStatus(TorrentPlaybackStatus.STALLED))
        assertEquals(PlaybackPhase.PAUSED, controller.state.value.phase)
        assertEquals(TorrentPlaybackStatus.STALLED, controller.state.value.sourceStatus)
        engine.positionMs = 120_000
        assertEquals(120_000L, controller.stopForSourcePicker())
        assertTrue(engine.released)
        engine.listener(EngineEvent.SourceStatus(TorrentPlaybackStatus.READY))
        assertEquals(PlaybackPhase.IDLE, controller.state.value.phase)
        assertNull(controller.state.value.sourceStatus)
    }
    @Test fun endedSourcePickerDiscardsFinalPositionWhileFailureKeepsRecoverablePosition() = runTest {
        val engines = mutableListOf<Engine>()
        val controller = PlaybackController(backgroundScope, { Engine().also(engines::add) }, { CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        engines.last().positionMs = 125_000
        engines.last().listener(EngineEvent.Ended); runCurrent()
        assertEquals(PlaybackPhase.ENDED, controller.state.value.phase)
        assertEquals(0L, controller.stopForSourcePicker())

        controller.play(selection()); runCurrent()
        engines.last().positionMs = 38_000
        engines.last().listener(EngineEvent.Failed(PlaybackFailure.EXPIRED)); runCurrent()
        assertEquals(38_000L, controller.stopForSourcePicker())
    }

    @Test fun replayRestartsEndedSelectionFromZeroAndPreservesItsIdentity() = runTest {
        val engines = mutableListOf<Engine>()
        val starts = mutableListOf<CoreCommand.StartPlayback>()
        val controller = PlaybackController(backgroundScope, { Engine().also(engines::add) }, {
            if (it is CoreCommand.StartPlayback) starts += it
            CoreCommandResult.Success
        })
        controller.play(selection(90_000)); runCurrent()
        engines.single().positionMs = 125_000
        engines.single().listener(EngineEvent.Ended); runCurrent()
        controller.replay(); runCurrent()
        assertEquals(2, starts.size)
        assertEquals("kitsu:123:7", starts.last().selection.videoId)
        assertEquals(0L, starts.last().selection.resumeMs)
        assertEquals(0L, engines.last().initial)
        assertTrue(controller.state.value.playWhenReady)
    }
    @Test fun requestedPlayIntentIsVisibleDuringStartupAndClearsOnEnd() = runTest {
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.play(selection(90_000)); runCurrent()
        assertEquals(PlaybackPhase.RESOLVING, controller.state.value.phase)
        assertTrue(controller.state.value.playWhenReady)
        controller.pause()
        assertFalse(controller.state.value.playWhenReady)
        controller.resume()
        assertTrue(controller.state.value.playWhenReady)
        engine.listener(EngineEvent.Ended)
        assertTrue(engine.released)
        assertEquals(PlaybackPhase.ENDED, controller.state.value.phase)
        assertFalse(controller.state.value.playWhenReady)
    }
    @Test fun systemPlayAndPauseIntentRemainDistinctFromDecoderReadiness() = runTest {
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.play(selection(90_000)); runCurrent()
        engine.progressReady = false
        engine.listener(EngineEvent.PlayIntent(false))
        engine.listener(EngineEvent.Buffering)
        assertEquals(PlaybackPhase.PAUSED, controller.state.value.phase)
        assertFalse(controller.state.value.playWhenReady)
        engine.listener(EngineEvent.PlayIntent(true))
        engine.listener(EngineEvent.Buffering)
        assertEquals(PlaybackPhase.BUFFERING, controller.state.value.phase)
        assertTrue(controller.state.value.playWhenReady)
        // An autoplaying player can briefly be ready without isPlaying, or lose audio focus.
        engine.listener(EngineEvent.Paused)
        assertTrue(controller.state.value.playWhenReady)
        engine.listener(EngineEvent.PlayIntent(false))
        engine.listener(EngineEvent.Buffering)
        assertEquals(PlaybackPhase.PAUSED, controller.state.value.phase)
        controller.stop()
    }
    @Test fun synchronousPlayFailureRetainsTerminalStateAndProgress() = synchronousControlFailure("play")
    @Test fun synchronousPauseFailureRetainsTerminalStateAndProgress() = synchronousControlFailure("pause")
    @Test fun synchronousSeekFailureRetainsTerminalStateAndProgress() = synchronousControlFailure("seek")
    private fun synchronousControlFailure(control: String) = runTest {
        val engine = Engine()
        val commands = mutableListOf<CoreCommand>()
        var stops = 0
        val controller = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success },
            onStopped = { stops++ })
        controller.play(selection(90_000)); runCurrent()
        engine.failControl = control
        when (control) {
            "play" -> controller.resume()
            "pause" -> controller.pause()
            "seek" -> controller.seekTo(120_000)
        }
        runCurrent()
        assertEquals(PlaybackPhase.FAILED, controller.state.value.phase)
        assertEquals(PlaybackFailure.TORRENT_STORAGE, controller.state.value.failure)
        assertEquals(90_000L, controller.state.value.positionMs)
        assertFalse(controller.state.value.playWhenReady)
        assertTrue(engine.released)
        assertEquals(1, stops)
        assertEquals(90_000L, commands.filterIsInstance<CoreCommand.ReportPlayback>().single().positionMs)
        assertTrue(commands.last() is CoreCommand.StopPlayback)
    }
    @Test fun stopAcknowledgmentWaitsForFinalProgressAndStop() = runTest {
        val engine = Engine()
        val progress = kotlinx.coroutines.CompletableDeferred<CoreCommandResult>()
        val stop = kotlinx.coroutines.CompletableDeferred<CoreCommandResult>()
        var stopping = false
        val controller = PlaybackController(backgroundScope, { engine }, { command ->
            when {
                command is CoreCommand.ReportPlayback -> progress.await()
                command == CoreCommand.StopPlayback && stopping -> stop.await()
                else -> CoreCommandResult.Success
            }
        })
        controller.play(selection(90_000)); runCurrent()
        stopping = true; controller.stop()
        val acknowledged = kotlinx.coroutines.CompletableDeferred<CoreCommandResult>()
        backgroundScope.launch { acknowledged.complete(controller.awaitStopped()) }
        runCurrent(); assertFalse(acknowledged.isCompleted)
        progress.complete(CoreCommandResult.Success); runCurrent()
        assertFalse(acknowledged.isCompleted)
        stop.complete(CoreCommandResult.Success); runCurrent()
        assertEquals(CoreCommandResult.Success, acknowledged.await())
    }
    @Test fun finalProgressFailureSurvivesRepeatedStopAcknowledgment() = runTest {
        val engine = Engine()
        val failure = CoreCommandResult.Failure(CoreError(CoreOperation.PLAYBACK, "report", CoreErrorCategory.UNAVAILABLE))
        val controller = PlaybackController(backgroundScope, { engine }, {
            if (it is CoreCommand.ReportPlayback) failure else CoreCommandResult.Success
        })
        controller.play(selection(90_000)); runCurrent()
        engine.listener(EngineEvent.Ended); controller.stop(); runCurrent()
        assertEquals(failure, controller.awaitStopped())
    }
    @Test fun stopRejectionIsReturnedToResumeReader() = runTest {
        val engine = Engine()
        val failure = CoreCommandResult.Failure(CoreError(CoreOperation.PLAYBACK, "stop", CoreErrorCategory.UNAVAILABLE))
        var stopping = false
        val controller = PlaybackController(backgroundScope, { engine }, {
            if (it == CoreCommand.StopPlayback && stopping) failure else CoreCommandResult.Success
        })
        controller.play(selection(90_000)); runCurrent()
        stopping = true; controller.stop(); runCurrent()
        assertEquals(failure, controller.awaitStopped())
    }
    @Test fun failedFinalProgressCanBeRetriedBeforeImportReopens() = runTest {
        val engine = Engine()
        val failure = CoreCommandResult.Failure(CoreError(CoreOperation.PLAYBACK, "report", CoreErrorCategory.UNAVAILABLE))
        var reject = true
        val controller = PlaybackController(backgroundScope, { engine }, {
            if (it is CoreCommand.ReportPlayback && reject) failure else CoreCommandResult.Success
        })
        controller.play(selection(90_000)); runCurrent()
        controller.stop(); runCurrent()
        assertEquals(failure, controller.awaitStopped())
        reject = false; controller.retryProgress(); runCurrent()
        assertEquals(CoreCommandResult.Success, controller.awaitStopped())
    }
    @Test fun importReopenWaitsForRetryReportAndItsOwnStop() = runTest {
        val engine = Engine()
        val failure = CoreCommandResult.Failure(CoreError(CoreOperation.PLAYBACK, "report", CoreErrorCategory.UNAVAILABLE))
        val retriedReport = kotlinx.coroutines.CompletableDeferred<CoreCommandResult>()
        val retriedStop = kotlinx.coroutines.CompletableDeferred<CoreCommandResult>()
        var retrying = false
        val controller = PlaybackController(backgroundScope, { engine }, {
            when {
                it is CoreCommand.ReportPlayback -> if (retrying) retriedReport.await() else failure
                it == CoreCommand.StopPlayback && retrying -> retriedStop.await()
                else -> CoreCommandResult.Success
            }
        })
        controller.play(selection(90_000)); runCurrent()
        controller.stop(); runCurrent()
        retrying = true; controller.retryProgress(); runCurrent()
        val acknowledged = kotlinx.coroutines.CompletableDeferred<CoreCommandResult>()
        backgroundScope.launch { acknowledged.complete(controller.awaitStopped()) }
        runCurrent(); assertFalse(acknowledged.isCompleted)
        retriedReport.complete(CoreCommandResult.Success); runCurrent()
        assertFalse("The prior Stop cannot acknowledge this retry", acknowledged.isCompleted)
        retriedStop.complete(CoreCommandResult.Success); runCurrent()
        assertEquals(CoreCommandResult.Success, acknowledged.await())
    }
    @Test fun importReopenObservesRetryStartupFailure() = runTest {
        val engine = Engine()
        val initialFailure = CoreCommandResult.Failure(CoreError(CoreOperation.PLAYBACK, "report", CoreErrorCategory.UNAVAILABLE))
        val startFailure = CoreCommandResult.Failure(CoreError(CoreOperation.PLAYBACK, "start", CoreErrorCategory.INVALID_INPUT))
        var retrying = false
        val controller = PlaybackController(backgroundScope, { engine }, {
            when {
                it is CoreCommand.ReportPlayback -> initialFailure
                it is CoreCommand.StartPlayback && retrying -> startFailure
                else -> CoreCommandResult.Success
            }
        })
        controller.play(selection(90_000)); runCurrent()
        controller.stop(); runCurrent()
        retrying = true; controller.retryProgress(); runCurrent()
        assertEquals(startFailure, controller.awaitStopped())
    }
    @Test fun stoppingBeforeRetryStartsSettlesItsCapturedAcknowledgment() = runTest {
        val engine = Engine()
        val failure = CoreCommandResult.Failure(CoreError(CoreOperation.PLAYBACK, "report", CoreErrorCategory.UNAVAILABLE))
        val controller = PlaybackController(backgroundScope, { engine }, {
            if (it is CoreCommand.ReportPlayback) failure else CoreCommandResult.Success
        })
        controller.play(selection(90_000)); runCurrent()
        controller.stop(); runCurrent()
        controller.retryProgress()
        val acknowledged = kotlinx.coroutines.CompletableDeferred<CoreCommandResult>()
        backgroundScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            acknowledged.complete(controller.awaitStopped())
        }
        controller.stop(); runCurrent()
        assertTrue("Cancelling a queued retry must settle its published acknowledgment", acknowledged.isCompleted)
        assertEquals(CoreErrorCategory.CANCELLED, (acknowledged.await() as CoreCommandResult.Failure).error.category)
    }
    @Test fun torrentCoreFailureNeverCreatesDecoderAndPreservesResume() = runTest {
        var created = 0
        val controller = PlaybackController(backgroundScope, { created++; Engine() }, {
            if (it is CoreCommand.StartPlayback) CoreCommandResult.Failure(CoreError(CoreOperation.STORAGE, "command", CoreErrorCategory.STORAGE))
            else CoreCommandResult.Success
        })
        controller.play(selection(90_000, """{"infoHash":"0123456789012345678901234567890123456789"}""")); runCurrent()
        assertEquals(0, created)
        assertEquals(PlaybackFailure.CORE_STARTUP, controller.state.value.failure)
        assertEquals(90_000L, controller.state.value.positionMs)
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
        // A system stop keeps the video's place: paused and resumable, with progress saved.
        assertEquals(PlaybackPhase.PAUSED, controller.state.value.phase)
        assertTrue(controller.state.value.parked)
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
