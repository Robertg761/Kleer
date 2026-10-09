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
        val controller = PlaybackController(backgroundScope, { Engine().also(engines::add) }, { commands += it })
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
        val controller = PlaybackController(backgroundScope, {engine}, {commands += it})
        controller.play(selection()); runCurrent()
        controller.seekTo(30_000); controller.pause(); controller.stop(); runCurrent()
        assertTrue(commands.filterIsInstance<CoreCommand.ReportPlayback>().any { it.positionMs == 30_000L && it.seek })
        assertTrue(commands.filterIsInstance<CoreCommand.ReportPlayback>().any { it.positionMs == 30_000L && it.paused })
        assertTrue(commands.last() is CoreCommand.StopPlayback)
    }
    @Test fun unsupportedSourcesNeverInstantiateEngine() = runTest {
        var count = 0
        val controller = PlaybackController(backgroundScope, { count++; Engine() }, {})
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
        val controller = PlaybackController(backgroundScope, {engine}, {commands += it})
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
        val controller = PlaybackController(backgroundScope, { engine }, {})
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
        val controller = PlaybackController(backgroundScope, { created++; engine }, {}, SubtitleResolver { _, _, _ ->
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
        val controller = PlaybackController(backgroundScope, { engine }, {}, SubtitleResolver { _, _, _ -> pending.await() })
        controller.play(selection()); runCurrent()
        assertEquals(0L, engine.initial)
        pending.complete(listOf(ExternalSubtitle("late", "en", "https://media.test/en.vtt"))); runCurrent()
        assertEquals("late", engine.addedSubtitles.single().id)
    }
    @Test fun systemSessionStopReleasesEngineAndSavesProgress() = runTest {
        val engine = Engine(); val commands = mutableListOf<CoreCommand>()
        val controller = PlaybackController(backgroundScope, {engine}, {commands += it})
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
        val controller = PlaybackController(backgroundScope, { Engine() }, {}, onStopped = { serviceStops++ })
        controller.play(selection()); runCurrent()
        controller.play(selection(90_000)); runCurrent()
        assertEquals(0, serviceStops)
        controller.stop(); runCurrent()
        assertEquals(1, serviceStops)
    }

    @Test fun failedPreparationReleasesPartiallyCreatedPlayerAndService() = runTest {
        val engine = Engine(failPrepare = true)
        var serviceStops = 0
        val controller = PlaybackController(backgroundScope, {engine}, {}, onStopped = { serviceStops++ })
        controller.play(selection()); runCurrent()
        assertTrue(engine.released)
        assertEquals(1, serviceStops)
        assertEquals(PlaybackFailure.SOURCE, controller.state.value.failure)
        assertFalse(controller.state.value.toString().contains("private-url"))
    }

    @Test fun directSourceWithNullOptionalTorrentFieldsStillPlays() = runTest {
        var created = 0
        val controller = PlaybackController(backgroundScope, { created++; Engine() }, {})
        controller.play(selection(payload = """{"url":"https://media.test/movie.mp4","infoHash":null,"nzbUrl":null}""")); runCurrent()
        assertEquals(1, created)
        assertNull(controller.state.value.failure)
    }

    @Test fun replacementRejectsOldSubtitleCompletion() = runTest {
        val pending = kotlinx.coroutines.CompletableDeferred<List<ExternalSubtitle>>()
        val engines = mutableListOf<Engine>()
        var lookups = 0
        val controller = PlaybackController(backgroundScope, { Engine().also(engines::add) }, {}, SubtitleResolver { _, _, _ ->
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

}
