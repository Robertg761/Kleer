package app.kleer.playback

import app.kleer.core.*
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Chapters in the controller: read once per file after playback started, kept across restarts, cleared for another file. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ChapterControllerTest {
    private fun selection(url: String = "https://media.test/v.mkv") = SelectedStream("movie", "tt1", StreamDescriptor("addon",
        Json.parseToJsonElement("""{"url":"$url"}""").jsonObject), 0, "tt1")
    private val marks = listOf(Chapter(0, "Opening"), Chapter(600_000, null))

    private class Engine(val found: List<Chapter>, val hang: Boolean = false) : PlaybackEngine {
        var listener: (EngineEvent) -> Unit = {}
        var reads = 0
        var readAtMs = -1L
        var clock: () -> Long = { 0 }
        override var positionMs = 0L
        override var durationMs = 1_200_000L
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) { this.listener = listener }
        override fun play() {}
        override fun pause() {}
        override fun seekTo(positionMs: Long) { this.positionMs = positionMs }
        override fun selectAudio(trackId: String) {}
        override fun selectSubtitle(trackId: String?) {}
        override suspend fun readChapters(durationMs: Long): List<Chapter> {
            reads++; readAtMs = clock()
            if (hang) awaitCancellation()
            return found
        }
        override fun release() {}
    }

    @Test fun readAfterPlaybackStartedAndNotBefore() = runTest {
        val engine = Engine(marks).also { it.clock = { testScheduler.currentTime } }
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        advanceTimeBy(30_000); runCurrent()
        assertEquals("nothing is read before the video plays", 0, engine.reads)
        val started = testScheduler.currentTime
        engine.listener(EngineEvent.Playing); runCurrent()
        assertEquals(emptyList<Chapter>(), controller.state.value.chapters)
        advanceTimeBy(CHAPTER_READ_DELAY_MS + 1); runCurrent()
        assertEquals(1, engine.reads)
        assertTrue(engine.readAtMs - started >= CHAPTER_READ_DELAY_MS)
        assertEquals(marks, controller.state.value.chapters)
        // Pause and play again: no second read.
        engine.listener(EngineEvent.Paused); engine.listener(EngineEvent.Playing); advanceTimeBy(60_000); runCurrent()
        assertEquals(1, engine.reads)
    }

    @Test fun keptAcrossARetryOfTheSameFileAndClearedForAnother() = runTest {
        val engines = mutableListOf<Engine>()
        val controller = PlaybackController(backgroundScope, { Engine(marks).also(engines::add) }, { CoreCommandResult.Success })
        val first = selection()
        controller.play(first); runCurrent()
        engines[0].listener(EngineEvent.Playing); advanceTimeBy(CHAPTER_READ_DELAY_MS + 1); runCurrent()
        assertEquals(marks, controller.state.value.chapters)
        engines[0].listener(EngineEvent.Failed(PlaybackFailure.NETWORK)); runCurrent()
        controller.retry(); runCurrent()
        assertEquals("a retry keeps them", marks, controller.state.value.chapters)
        engines.last().listener(EngineEvent.Playing); advanceTimeBy(60_000); runCurrent()
        assertEquals("and does not read them again", 0, engines.last().reads)
        assertEquals(marks, controller.state.value.chapters)
        controller.play(selection("https://media.test/other.mkv")); runCurrent()
        assertEquals("another file starts without", emptyList<Chapter>(), controller.state.value.chapters)
    }

    @Test fun aReadThatHangsGivesUpWithNoChapters() = runTest {
        val engine = Engine(marks, hang = true)
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        engine.listener(EngineEvent.Playing); advanceTimeBy(CHAPTER_READ_DELAY_MS + CHAPTER_READ_TIMEOUT_MS + 1); runCurrent()
        assertEquals(1, engine.reads)
        assertEquals(emptyList<Chapter>(), controller.state.value.chapters)
        assertEquals(PlaybackPhase.PLAYING, controller.state.value.phase)
    }

    @Test fun aRestartBeforeTheReadFinishedTriesAgain() = runTest {
        val engines = mutableListOf<Engine>()
        val controller = PlaybackController(backgroundScope, { Engine(marks).also(engines::add) }, { CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        engines[0].listener(EngineEvent.Playing); advanceTimeBy(1_000); runCurrent()
        engines[0].listener(EngineEvent.Failed(PlaybackFailure.NETWORK)); runCurrent()
        controller.retry(); runCurrent()
        engines.last().listener(EngineEvent.Playing); advanceTimeBy(CHAPTER_READ_DELAY_MS + 1); runCurrent()
        assertEquals(0, engines[0].reads)
        assertEquals(1, engines.last().reads)
        assertEquals(marks, controller.state.value.chapters)
    }
}
