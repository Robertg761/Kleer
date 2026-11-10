package app.kleer.playback

import app.kleer.core.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Controller behaviour added for resilient playback: retry, live, recovery, warnings and metadata. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PlaybackRecoveryTest {
    private fun selection(resume: Long = 0) = SelectedStream("movie", "tt1", StreamDescriptor("addon",
        Json.parseToJsonElement("""{"url":"https://media.test/v.mkv"}""").jsonObject), resume, "tt1")

    private class Engine : PlaybackEngine {
        var listener: (EngineEvent) -> Unit = {}
        var request: PlaybackRequest? = null
        var released = false
        var videoChoice: String? = "unset"
        var delay: Long? = null
        var liveEdge = 0
        var inset = -1
        override var positionMs = 0L
        override var durationMs = 600_000L
        override var progressReady = true
        override var liveOffsetMs: Long? = null
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
            this.listener = listener; this.request = request; positionMs = request.resumeMs
        }
        override fun play() {}
        override fun pause() {}
        override fun seekTo(positionMs: Long) { this.positionMs = positionMs }
        override fun selectAudio(trackId: String) {}
        override fun selectSubtitle(trackId: String?) {}
        override fun selectVideo(trackId: String?) { videoChoice = trackId }
        override fun setSubtitleDelay(delayMs: Long) { delay = delayMs; listener(EngineEvent.SubtitleStatus(false, delayMs)) }
        override fun seekToLiveEdge() { liveEdge++ }
        override fun setSubtitleInset(px: Int) { inset = px }
        override fun release() { released = true }
    }

    @Test fun retryRestartsAFailedSourceAtItsPositionWithTheSameMetadata() = runTest {
        val engines = mutableListOf<Engine>()
        val controller = PlaybackController(backgroundScope, { Engine().also(engines::add) }, { CoreCommandResult.Success })
        val metadata = PlaybackMetadata("Movie", "S1 · E2", "https://art.test/poster.jpg")
        controller.play(selection(), metadata); runCurrent()
        engines[0].positionMs = 42_000
        engines[0].listener(EngineEvent.Failed(PlaybackFailure.NETWORK)); runCurrent()
        assertEquals(PlaybackPhase.FAILED, controller.state.value.phase)
        assertTrue(controller.state.value.failure!!.retryable)
        controller.retry(); runCurrent()
        assertEquals(2, engines.size)
        assertEquals(42_000L, engines[1].request!!.resumeMs)
        assertSame(metadata, engines[1].request!!.metadata)
        assertEquals(42_000L, controller.state.value.startedFromMs)
    }

    @Test fun nonRetryableFailuresIgnoreRetry() = runTest {
        val engines = mutableListOf<Engine>()
        val controller = PlaybackController(backgroundScope, { Engine().also(engines::add) }, { CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        engines[0].listener(EngineEvent.Failed(PlaybackFailure.FORMAT)); runCurrent()
        controller.retry(); runCurrent()
        assertEquals(1, engines.size)
        assertEquals(PlaybackFailure.FORMAT, controller.state.value.failure)
    }

    @Test fun audioOutputFailureRestartsOnceAutomatically() = runTest {
        val engines = mutableListOf<Engine>()
        val controller = PlaybackController(backgroundScope, { Engine().also(engines::add) }, { CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        engines[0].positionMs = 5_000
        engines[0].listener(EngineEvent.Failed(PlaybackFailure.AUDIO_OUTPUT)); runCurrent()
        assertEquals(2, engines.size)
        assertEquals(5_000L, engines[1].request!!.resumeMs)
        engines[1].listener(EngineEvent.Failed(PlaybackFailure.AUDIO_OUTPUT)); runCurrent()
        assertEquals("only one automatic restart per source", 2, engines.size)
        assertEquals(PlaybackFailure.AUDIO_OUTPUT, controller.state.value.failure)
    }

    @Test fun liveStreamsNeverSaveAResumePoint() = runTest {
        val engine = Engine()
        val commands = mutableListOf<CoreCommand>()
        val controller = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        engine.listener(EngineEvent.Capabilities(true, Seekability.SEEKABLE, live = true))
        engine.positionMs = 90_000; engine.liveOffsetMs = 120_000
        engine.listener(EngineEvent.Playing)
        assertTrue(controller.state.value.live)
        assertEquals(120_000L, controller.state.value.liveOffsetMs)
        controller.pause(); controller.stop(); runCurrent()
        val reports = commands.filterIsInstance<CoreCommand.ReportPlayback>()
        assertTrue(reports.isNotEmpty())
        assertTrue(reports.all { it.positionMs == 0L && it.durationMs == 0L && !it.ended && it.seek })
    }

    @Test fun unknownDurationIsReportedAsASeekSoTheCoreDoesNotMarkItWatched() = runTest {
        val engine = Engine().apply { durationMs = 0 }
        val commands = mutableListOf<CoreCommand>()
        val controller = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        engine.positionMs = 30_000
        engine.listener(EngineEvent.Playing)
        controller.pause(); controller.stop(); runCurrent()
        val reports = commands.filterIsInstance<CoreCommand.ReportPlayback>()
        assertTrue(reports.isNotEmpty())
        assertTrue(reports.all { it.seek && it.positionMs == 30_000L })
    }

    @Test fun goLiveOnlyAppliesToLiveStreams() = runTest {
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        engine.listener(EngineEvent.Playing)
        controller.seekToLiveEdge()
        assertEquals(0, engine.liveEdge)
        engine.listener(EngineEvent.Capabilities(true, Seekability.SEEKABLE, live = true))
        controller.seekToLiveEdge()
        assertEquals(1, engine.liveEdge)
    }

    @Test fun forcedOutputSpeedDoesNotReplaceTheSavedPreference() = runTest {
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.updatePreferences(PlaybackPreferences(PlaybackOptions(speed = 1.5f)))
        controller.play(selection()); runCurrent()
        engine.listener(EngineEvent.Parameters(1f, persist = false))
        assertEquals(1f, controller.state.value.effectiveSpeed, 0f)
        assertEquals(1.5f, controller.state.value.preferences.options.speed, 0f)
        engine.listener(EngineEvent.Parameters(1.25f))
        assertEquals(1.25f, controller.state.value.preferences.options.speed, 0f)
    }

    @Test fun startPositionCorrectionClearsTheResumeOffer() = runTest {
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.play(selection(resume = 598_000)); runCurrent()
        assertEquals(598_000L, controller.state.value.startedFromMs)
        engine.positionMs = 0
        engine.listener(EngineEvent.StartPosition(0))
        assertEquals(0L, controller.state.value.startedFromMs)
        assertEquals(0L, controller.state.value.positionMs)
    }

    @Test fun recoveringWarningsQualityAndSubtitleTimingReachState() = runTest {
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.setSubtitleInset(120)
        controller.play(selection()); runCurrent()
        assertEquals(120, engine.inset)
        engine.listener(EngineEvent.Playing)
        engine.listener(EngineEvent.Recovering(true))
        assertTrue(controller.state.value.reconnecting)
        assertEquals(PlaybackPhase.BUFFERING, controller.state.value.phase)
        engine.listener(EngineEvent.Playing)
        assertFalse(controller.state.value.reconnecting)
        val warning = PlaybackWarning(PlaybackWarningKind.AUDIO_UNSUPPORTED, "DTS")
        engine.listener(EngineEvent.Warnings(listOf(warning)))
        assertEquals(listOf(warning), controller.state.value.warnings)
        assertTrue(warning.message.contains("DTS"))
        val slow = PlaybackWarning(PlaybackWarningKind.SLOW_SEEKING)
        engine.listener(EngineEvent.Warnings(listOf(warning, slow)))
        assertEquals(listOf(warning, slow), controller.state.value.warnings)
        assertTrue(slow.message.isNotBlank())
        assertTrue(PlaybackWarningKind.entries.all { PlaybackWarning(it).message.isNotBlank() })
        engine.listener(EngineEvent.Tracks(emptyList(), emptyList(), listOf(PlaybackTrack("0:1", "1080p")), qualityAutomatic = false))
        assertFalse(controller.state.value.qualityAutomatic)
        controller.selectVideo(null)
        assertNull(engine.videoChoice)
        controller.adjustSubtitleDelay(250); controller.adjustSubtitleDelay(250)
        assertEquals(500L, controller.state.value.subtitleDelayMs)
        controller.setSubtitleDelay(Long.MAX_VALUE)
        assertEquals(MAX_SUBTITLE_DELAY_MS, engine.delay)
        controller.setSubtitleInset(0)
        assertEquals(0, engine.inset)
    }

    @Test fun failureClearsReconnectingAndSubtitleLoading() = runTest {
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        engine.listener(EngineEvent.Recovering(true))
        engine.listener(EngineEvent.SubtitleStatus(true, 0))
        engine.listener(EngineEvent.Failed(PlaybackFailure.NETWORK)); runCurrent()
        assertFalse(controller.state.value.reconnecting)
        assertFalse(controller.state.value.subtitleLoading)
    }

    @Test fun progressiveSubtitleResultsAreDeliveredAsTheyArrive() = runTest {
        val engine = object : PlaybackEngine by Engine() {
            val batches = mutableListOf<List<String>>()
            override fun addSubtitles(tracks: List<ExternalSubtitle>) { batches += tracks.map { it.id } }
        }
        val resolver = object : SubtitleResolver {
            override suspend fun resolve(type: String, videoId: String, stream: StreamDescriptor) = emptyList<ExternalSubtitle>()
            override fun updates(type: String, videoId: String, stream: StreamDescriptor) = flow {
                emit(listOf(ExternalSubtitle("a", "en", "https://s.test/a")))
                kotlinx.coroutines.delay(1_000)
                emit(listOf(ExternalSubtitle("a", "en", "https://s.test/a"), ExternalSubtitle("b", "fr", "https://s.test/b")))
            }
        }
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success }, resolver)
        controller.play(selection()); runCurrent()
        assertEquals(listOf(listOf("a")), engine.batches)
        assertTrue(controller.state.value.subtitlesSearching)
        advanceTimeBy(1_500); runCurrent()
        assertEquals(listOf(listOf("a"), listOf("a", "b")), engine.batches)
        assertFalse(controller.state.value.subtitlesSearching)
    }

    @Test fun parkingKeepsThePlaceAndPlayRestartsThere() = runTest {
        val engines = mutableListOf<Engine>()
        val commands = mutableListOf<CoreCommand>()
        val stopped = mutableListOf<Unit>()
        val controller = PlaybackController(backgroundScope, { Engine().also(engines::add) }, { commands += it; CoreCommandResult.Success },
            onStopped = { stopped += Unit })
        val metadata = PlaybackMetadata("Movie")
        controller.play(selection(), metadata); runCurrent()
        engines[0].positionMs = 47_000
        engines[0].listener(EngineEvent.Playing)
        controller.pause()
        controller.park(); runCurrent()
        assertTrue(engines[0].released)
        assertEquals(1, stopped.size)
        assertTrue(commands.last() is CoreCommand.StopPlayback)
        with(controller.state.value) {
            assertEquals(PlaybackPhase.PAUSED, phase); assertTrue(parked); assertEquals(47_000L, positionMs); assertNull(failure)
        }
        controller.pause(); controller.seekBy(10_000)
        assertEquals(57_000L, controller.state.value.positionMs)
        controller.resume(); runCurrent()
        assertEquals(2, engines.size)
        assertEquals(57_000L, engines[1].request!!.resumeMs)
        assertSame(metadata, engines[1].request!!.metadata)
        assertFalse(controller.state.value.parked)
    }

    @Test fun parkingAFinishedOrIdlePlayerSimplyStops() = runTest {
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.park()
        assertEquals(PlaybackPhase.IDLE, controller.state.value.phase)
        assertFalse(controller.state.value.parked)
    }

    @Test fun retryableFailureWhileHiddenAndPausedParksInsteadOfShowingAnError() = runTest {
        val engines = mutableListOf<Engine>()
        val controller = PlaybackController(backgroundScope, { Engine().also(engines::add) }, { CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        engines[0].positionMs = 12_000
        engines[0].listener(EngineEvent.Playing)
        controller.setForeground(false); controller.pauseForBackground()
        engines[0].listener(EngineEvent.Failed(PlaybackFailure.CODEC)); runCurrent()
        assertTrue(controller.state.value.parked)
        assertNull(controller.state.value.failure)
        controller.setForeground(true)
        controller.resume(); runCurrent()
        assertEquals(12_000L, engines[1].request!!.resumeMs)
        engines[1].listener(EngineEvent.Failed(PlaybackFailure.CODEC)); runCurrent()
        assertEquals("visible failures are still shown", PlaybackFailure.CODEC, controller.state.value.failure)
    }

    @Test fun backgroundPauseLetsAStartingSourceKeepLoading() = runTest {
        val held = mutableListOf<String>()
        val engine = object : PlaybackEngine by Engine() {
            override var progressReady = false
            override fun pause() { held += "pause" }
            override fun holdStart() { held += "hold" }
        }
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        controller.pauseForBackground()
        assertEquals(listOf("hold"), held)
        assertFalse(controller.state.value.playWhenReady)
        assertEquals(PlaybackPhase.PAUSED, controller.state.value.phase)
    }

    @Test fun subtitleChoicesAreMarkedManualBeforePreferencesReachTheEngine() = runTest {
        val calls = mutableListOf<String>()
        val inner = Engine()
        val engine = object : PlaybackEngine by inner {
            override fun applyOptions(options: PlaybackOptions) { calls += "options" }
            override fun noteManualSubtitleChoice() { calls += "manual" }
            override fun selectSubtitle(trackId: String?) { calls += "select" }
            override fun selectSubtitleAutomatically() { calls += "automatic" }
        }
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        inner.listener(EngineEvent.Tracks(emptyList(), listOf(PlaybackTrack("external:a", "English · Addon", language = "en"))))
        calls.clear()
        controller.selectSubtitle("external:a")
        assertEquals(listOf("manual", "options", "select"), calls)
        calls.clear()
        controller.selectSubtitleAutomatically()
        assertEquals(listOf("manual", "options", "automatic"), calls)
    }

    @Test fun torrentStorageExhaustionAfterProgressRestartsInPlaceButNotAtStartup() = runTest {
        val engines = mutableListOf<Engine>()
        val controller = PlaybackController(backgroundScope, { Engine().also(engines::add) }, { CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        engines[0].listener(EngineEvent.Failed(PlaybackFailure.TORRENT_STORAGE)); runCurrent()
        assertEquals("no progress: a full device must not loop", 1, engines.size)
        controller.retry(); runCurrent()
        engines[1].positionMs = 40 * 60_000L
        engines[1].listener(EngineEvent.Playing)
        engines[1].listener(EngineEvent.Failed(PlaybackFailure.TORRENT_STORAGE)); runCurrent()
        assertEquals(3, engines.size)
        assertEquals(40 * 60_000L, engines[2].request!!.resumeMs)
        engines[2].positionMs = 42 * 60_000L
        engines[2].listener(EngineEvent.Playing)
        engines[2].listener(EngineEvent.Failed(PlaybackFailure.TORRENT_STORAGE)); runCurrent()
        assertEquals("only after another five minutes of progress", 3, engines.size)
        assertEquals(PlaybackFailure.TORRENT_STORAGE, controller.state.value.failure)
    }
}
