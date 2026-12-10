package app.kleer.playback

import app.kleer.core.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Sound timing in the controller: per video, kept across restarts of the same file, given to every new engine first. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SoundTimingControllerTest {
    private fun selection(url: String = "https://media.test/v.mkv") = SelectedStream("movie", "tt1", StreamDescriptor("addon",
        Json.parseToJsonElement("""{"url":"$url"}""").jsonObject), 0, "tt1")

    private class Engine : PlaybackEngine {
        var listener: (EngineEvent) -> Unit = {}
        val calls = mutableListOf<String>()
        var sound: Long? = null
        override var positionMs = 0L
        override var durationMs = 600_000L
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) { this.listener = listener; calls += "prepare" }
        override fun play() {}
        override fun pause() {}
        override fun seekTo(positionMs: Long) { this.positionMs = positionMs }
        override fun selectAudio(trackId: String) {}
        override fun selectSubtitle(trackId: String?) {}
        override fun setSoundDelay(delayMs: Long) { sound = delayMs; calls += "sound $delayMs" }
        override fun release() {}
    }

    @Test fun stepsAreHeldToTheRangeAndReachTheEngine() = runTest {
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.setSoundDelay(100)
        assertEquals("nothing is playing: ignored", 0L, controller.state.value.soundDelayMs)
        controller.play(selection()); runCurrent()
        assertEquals(listOf("sound 0", "prepare"), engine.calls)
        controller.adjustSoundDelay(SOUND_DELAY_STEP_MS); controller.adjustSoundDelay(SOUND_DELAY_STEP_MS)
        assertEquals(100L, controller.state.value.soundDelayMs)
        assertEquals(100L, engine.sound)
        repeat(100) { controller.adjustSoundDelay(-SOUND_DELAY_STEP_MS) }
        assertEquals(-MAX_SOUND_DELAY_MS, controller.state.value.soundDelayMs)
        controller.setSoundDelay(0)
        assertEquals(0L, engine.sound)
    }

    @Test fun aRestartOfTheSameFileKeepsItAndAnotherFileStartsInSync() = runTest {
        val engines = mutableListOf<Engine>()
        val controller = PlaybackController(backgroundScope, { Engine().also(engines::add) }, { CoreCommandResult.Success })
        val first = selection()
        controller.play(first); runCurrent()
        controller.setSoundDelay(-250)
        // The viewer's retry after a failure.
        engines[0].listener(EngineEvent.Failed(PlaybackFailure.NETWORK)); runCurrent()
        controller.retry(); runCurrent()
        assertEquals(listOf("sound -250", "prepare"), engines[1].calls)
        assertEquals(-250L, controller.state.value.soundDelayMs)
        // The automatic restart after an audio output failure.
        engines[1].listener(EngineEvent.Failed(PlaybackFailure.AUDIO_OUTPUT)); runCurrent()
        assertEquals(3, engines.size)
        assertEquals(-250L, engines[2].sound)
        assertEquals(-250L, controller.state.value.soundDelayMs)
        // Another video (or another source of it) is another file.
        controller.play(selection("https://media.test/other.mkv")); runCurrent()
        assertEquals(0L, engines.last().sound)
        assertEquals(0L, controller.state.value.soundDelayMs)
    }

    @Test fun passthroughIsReported() = runTest {
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        engine.listener(EngineEvent.Capabilities(false, Seekability.SEEKABLE, bitstreamAudio = true))
        assertTrue(controller.state.value.soundPassthrough)
        engine.listener(EngineEvent.Capabilities(true, Seekability.SEEKABLE))
        assertFalse(controller.state.value.soundPassthrough)
    }

    @Test fun withTheSoundLaterThePositionStopsAtTheDuration() {
        assertEquals(600_000L, positionWithinDuration(601_500L, 600_000L))
        assertEquals(599_000L, positionWithinDuration(599_000L, 600_000L))
        // Media3's unset duration (negative) or a live stream's 0 leave the position alone.
        assertEquals(601_500L, positionWithinDuration(601_500L, androidx.media3.common.C.TIME_UNSET))
        assertEquals(601_500L, positionWithinDuration(601_500L, 0L))
    }

    @Test fun theControllerNeverReportsMoreThanTheDurationAtTheEnd() = runTest {
        // The engine holds its position at the duration (see Media3Engine.positionMs); the controller passes it on as is.
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
        controller.play(selection()); runCurrent()
        controller.setSoundDelay(MAX_SOUND_DELAY_MS)
        engine.listener(EngineEvent.Playing)
        engine.positionMs = positionWithinDuration(engine.durationMs + 1_500, engine.durationMs)
        advanceTimeBy(2_000); runCurrent()
        assertTrue(controller.state.value.positionMs <= engine.durationMs)
        engine.listener(EngineEvent.Ended); runCurrent()
        assertEquals(PlaybackPhase.ENDED, controller.state.value.phase)
    }
}
