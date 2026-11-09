package app.kleer.playback

import app.kleer.core.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** The second, hash-carrying subtitle request: when it is made, what it sends, and that it never disturbs playback. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class VideoIdentityControllerTest {
    private fun selection(payload: String = """{"url":"https://media.test/movie.mkv","behaviorHints":{"filename":"Movie.2020.mkv"}}""") =
        SelectedStream("movie", "tt1", StreamDescriptor("addon", Json.parseToJsonElement(payload).jsonObject), 0, "tt1")
    private val computed = VideoIdentity("0123456789abcdef", 300_000, "file.mkv")

    private class Engine : PlaybackEngine {
        var listener: (EngineEvent) -> Unit = {}
        var identity: suspend () -> VideoIdentity? = { null }
        var identityCalls = 0
        val added = mutableListOf<List<String>>()
        val ranked = mutableListOf<List<String>>()
        override var positionMs = 0L
        override var durationMs = 600_000L
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) { this.listener = listener }
        override fun play() {}
        override fun pause() {}
        override fun seekTo(positionMs: Long) {}
        override fun selectAudio(trackId: String) {}
        override fun selectSubtitle(trackId: String?) {}
        override fun addSubtitles(tracks: List<ExternalSubtitle>) { added += tracks.map { it.id } }
        override fun rankSubtitles(tracks: List<ExternalSubtitle>) { ranked += tracks.map { it.id } }
        override suspend fun videoIdentity(): VideoIdentity? { identityCalls++; return identity() }
        override fun release() {}
    }

    private class Rounds : SubtitleResolver {
        var rounds = 0
        override suspend fun resolve(type: String, videoId: String, stream: StreamDescriptor) = emptyList<ExternalSubtitle>()
        override fun updates(type: String, videoId: String, stream: StreamDescriptor) = flow {
            if (++rounds == 1) emit(listOf(ExternalSubtitle("addon:os:1", "en", "https://s.test/1")))
            else {
                delay(1_000)
                emit(listOf(ExternalSubtitle("addon:os:2", "en", "https://s.test/2"), ExternalSubtitle("addon:os:1", "en", "https://s.test/1")))
            }
        }
    }

    @Test fun hashIsComputedAfterPlayingStartsAndAddonsAreAskedAgainWithIt() = runTest {
        val engine = Engine().apply { identity = { computed } }
        val commands = mutableListOf<CoreCommand>()
        val resolver = Rounds()
        val controller = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success }, resolver)
        controller.play(selection()); runCurrent()
        assertEquals(listOf(listOf("addon:os:1")), engine.added)
        advanceTimeBy(60_000); runCurrent()
        assertEquals("nothing before playing starts", 0, engine.identityCalls)
        engine.listener(EngineEvent.Playing); runCurrent()
        advanceTimeBy(VIDEO_IDENTITY_DELAY_MS - 1); runCurrent()
        assertEquals(0, engine.identityCalls)
        advanceTimeBy(1); runCurrent()
        assertEquals(1, engine.identityCalls)
        val parameters = commands.filterIsInstance<CoreCommand.SetVideoParameters>()
        assertEquals(2, parameters.size)
        assertNull(parameters[0].videoHash)
        with(parameters[1]) {
            assertEquals("0123456789abcdef", videoHash); assertEquals(300_000L, videoSize)
            assertEquals("the addon's file name wins", "Movie.2020.mkv", filename)
        }
        assertEquals(2, resolver.rounds)
        assertFalse("round two is a quiet refinement", controller.state.value.subtitlesSearching)
        advanceTimeBy(1_001); runCurrent()
        assertEquals(listOf(listOf("addon:os:2", "addon:os:1")), engine.ranked)
        assertEquals(PlaybackPhase.PLAYING, controller.state.value.phase)
        assertNull(controller.state.value.failure)
    }

    @Test fun theComputedFileNameIsSentWhenTheAddonGaveNone() = runTest {
        val engine = Engine().apply { identity = { computed } }
        val commands = mutableListOf<CoreCommand>()
        val controller = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success })
        controller.play(selection("""{"infoHash":"0123456789012345678901234567890123456789"}""")); runCurrent()
        engine.listener(EngineEvent.Playing); runCurrent()
        advanceTimeBy(VIDEO_IDENTITY_DELAY_MS); runCurrent()
        assertEquals("file.mkv", commands.filterIsInstance<CoreCommand.SetVideoParameters>().last().filename)
    }

    @Test fun noHashWhenTheAddonSuppliedOneOrTheStreamIsLiveOrNeverPlays() = runTest {
        fun check(payload: String, events: List<EngineEvent>) {
            val engine = Engine().apply { identity = { computed } }
            val commands = mutableListOf<CoreCommand>()
            val controller = PlaybackController(backgroundScope, { engine }, { commands += it; CoreCommandResult.Success })
            controller.play(selection(payload)); runCurrent()
            events.forEach(engine.listener); runCurrent()
            advanceTimeBy(60_000); runCurrent()
            assertEquals(payload, 0, engine.identityCalls)
            assertEquals(1, commands.filterIsInstance<CoreCommand.SetVideoParameters>().size)
            controller.stop(); runCurrent()
        }
        check("""{"url":"https://media.test/m.mkv","behaviorHints":{"videoHash":"feedfacecafebeef","videoSize":5}}""", listOf(EngineEvent.Playing))
        check("""{"url":"https://media.test/live.m3u8"}""", listOf(EngineEvent.Capabilities(false, Seekability.UNSEEKABLE, live = true), EngineEvent.Playing))
        check("""{"url":"https://media.test/m.mkv"}""", listOf(EngineEvent.Buffering))
    }

    @Test fun aReplacedPlaybackNeverSendsItsHash() = runTest {
        val pending = CompletableDeferred<VideoIdentity?>()
        val first = Engine().apply { identity = { pending.await() } }
        val engines = mutableListOf(first, Engine())
        val commands = mutableListOf<CoreCommand>()
        val controller = PlaybackController(backgroundScope, { engines.removeAt(0) }, { commands += it; CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        first.listener(EngineEvent.Playing); runCurrent()
        advanceTimeBy(VIDEO_IDENTITY_DELAY_MS); runCurrent()
        assertEquals(1, first.identityCalls)
        controller.play(selection("""{"url":"https://media.test/other.mkv"}""")); runCurrent()
        pending.complete(computed); runCurrent()
        assertTrue(commands.filterIsInstance<CoreCommand.SetVideoParameters>().none { it.videoHash != null })
    }

    // A stale video-params command must never reach a newer core player, even if it was already queued.
    @Test fun queuedParametersOfAReplacedPlaybackAreNotDispatched() = runTest {
        val pending = CompletableDeferred<VideoIdentity?>()
        val first = Engine().apply { identity = { pending.await() } }
        val engines = mutableListOf(first, Engine())
        val commands = mutableListOf<CoreCommand>()
        var gate: CompletableDeferred<Unit>? = null
        val controller = PlaybackController(backgroundScope, { engines.removeAt(0) }, {
            commands += it
            if (it is CoreCommand.ReportPlayback) gate?.await()
            CoreCommandResult.Success
        })
        controller.play(selection()); runCurrent()
        first.listener(EngineEvent.Playing); runCurrent()
        advanceTimeBy(VIDEO_IDENTITY_DELAY_MS); runCurrent()
        gate = CompletableDeferred()
        controller.pause(); runCurrent() // Its progress report now holds the command queue.
        pending.complete(computed); runCurrent() // Queued behind it with the old token.
        controller.play(selection("""{"url":"https://media.test/other.mkv"}""")); runCurrent()
        gate!!.complete(Unit); runCurrent()
        assertTrue(commands.filterIsInstance<CoreCommand.SetVideoParameters>().none { it.videoHash == computed.hash })
        assertTrue("the new playback still starts", commands.last() is CoreCommand.SetVideoParameters)
    }

    @Test fun retryingTheSameStreamSendsTheKnownHashFirstAndDoesNotRecompute() = runTest {
        val engines = mutableListOf<Engine>()
        val commands = mutableListOf<CoreCommand>()
        val controller = PlaybackController(backgroundScope, { Engine().apply { identity = { computed } }.also(engines::add) },
            { commands += it; CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        engines[0].listener(EngineEvent.Playing); runCurrent()
        advanceTimeBy(VIDEO_IDENTITY_DELAY_MS); runCurrent()
        engines[0].listener(EngineEvent.Failed(PlaybackFailure.NETWORK)); runCurrent()
        commands.clear()
        controller.retry(); runCurrent()
        val restarted = commands.filterIsInstance<CoreCommand.SetVideoParameters>().single()
        assertEquals(computed.hash, restarted.videoHash); assertEquals(computed.size, restarted.videoSize)
        assertEquals("Movie.2020.mkv", restarted.filename)
        engines[1].listener(EngineEvent.Playing); runCurrent()
        advanceTimeBy(60_000); runCurrent()
        assertEquals(0, engines[1].identityCalls)
        assertEquals(1, commands.filterIsInstance<CoreCommand.SetVideoParameters>().size)
    }

    @Test fun anyFailureSkipsTheSecondRoundQuietly() = runTest {
        suspend fun TestScope.check(identity: suspend () -> VideoIdentity?, parametersFail: Boolean) {
            val engine = Engine().apply { this.identity = identity }
            val resolver = Rounds()
            var parameterCalls = 0
            val controller = PlaybackController(backgroundScope, { engine }, {
                if (it is CoreCommand.SetVideoParameters && parametersFail && ++parameterCalls == 2)
                    CoreCommandResult.Failure(CoreError(CoreOperation.PLAYBACK, "command", CoreErrorCategory.UNAVAILABLE))
                else CoreCommandResult.Success
            }, resolver)
            controller.play(selection()); runCurrent()
            engine.listener(EngineEvent.Playing); runCurrent()
            advanceTimeBy(VIDEO_IDENTITY_DELAY_MS + 5_000); runCurrent()
            assertEquals(1, engine.identityCalls)
            assertEquals(1, resolver.rounds)
            assertTrue(engine.ranked.isEmpty())
            assertEquals(PlaybackPhase.PLAYING, controller.state.value.phase)
            assertNull(controller.state.value.failure)
            controller.stop(); runCurrent()
        }
        check({ null }, parametersFail = false)
        check({ throw IllegalStateException("https://private.test") }, parametersFail = false)
        check({ computed }, parametersFail = true)
    }
}
