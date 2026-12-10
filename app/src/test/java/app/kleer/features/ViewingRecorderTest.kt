package app.kleer.features

import app.kleer.core.CoreCommand
import app.kleer.core.CoreCommandResult
import app.kleer.core.SelectedStream
import app.kleer.core.StreamDescriptor
import app.kleer.playback.EngineEvent
import app.kleer.playback.ExternalSubtitle
import app.kleer.playback.PlaybackController
import app.kleer.playback.PlaybackEngine
import app.kleer.playback.PlaybackRequest
import app.kleer.playback.Seekability
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Playback writes the viewing log by itself, from the controller's state, and sends nothing more to the core. */
@OptIn(ExperimentalCoroutinesApi::class)
class ViewingRecorderTest {
    private val dir: File = Files.createTempDirectory("recorder").toFile()
    @After fun clean() { dir.deleteRecursively() }

    private class Engine : PlaybackEngine {
        var listener: (EngineEvent) -> Unit = {}
        override var positionMs = 0L
        override var durationMs = 3_000_000L
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) { this.listener = listener; positionMs = request.resumeMs }
        override fun play() {}
        override fun pause() {}
        override fun seekTo(positionMs: Long) { this.positionMs = positionMs }
        override fun selectAudio(trackId: String) {}
        override fun selectSubtitle(trackId: String?) {}
        override fun addSubtitles(tracks: List<ExternalSubtitle>) {}
        override fun release() {}
    }

    private val selection = SelectedStream("series", "tt9:1:2", StreamDescriptor("addon", buildJsonObject { put("url", "https://media.test/v.mkv") }), 0, "tt9")

    /** One viewing: 95 s playing, 60 s paused, 20 s playing, then stopped. The core's commands, in order. */
    private fun TestScope.view(log: ViewingLog?, days: Iterator<Int> = generateSequence { 500 }.iterator()): List<String> {
        val commands = mutableListOf<String>()
        val engine = Engine()
        val controller = PlaybackController(backgroundScope, { engine }, { commands += it.javaClass.simpleName; CoreCommandResult.Success })
        log?.let {
            ViewingRecorder(backgroundScope, controller.state, controller.nowPlaying, { "p1" }, it,
                clock = { testScheduler.currentTime }, today = { days.next() }, io = StandardTestDispatcher(testScheduler)).start()
        }
        controller.play(selection); runCurrent()
        engine.listener(EngineEvent.Capabilities(true, Seekability.SEEKABLE))
        engine.listener(EngineEvent.Playing); runCurrent()
        repeat(95) { engine.positionMs += 1_000; advanceTimeBy(1_000) }
        controller.pause(); engine.listener(EngineEvent.Paused); runCurrent()
        advanceTimeBy(60_000)
        controller.resume(); engine.listener(EngineEvent.Playing); runCurrent()
        repeat(20) { engine.positionMs += 1_000; advanceTimeBy(1_000) }
        controller.stop(); runCurrent()
        advanceTimeBy(5_000); runCurrent()
        return commands
    }

    @Test fun playbackWritesTheLogWithoutExtraProgressReports() {
        lateinit var without: List<String>
        runTest { without = view(null) }
        val log = ViewingLog(dir)
        lateinit var with: List<String>
        runTest { with = view(log) }
        assertEquals(without, with)
        assertTrue(with.contains("ReportPlayback"))
        // Only playing time counts: 95 s + 20 s, paused time does not.
        val lines = ViewingLog(dir).entries("p1")
        assertEquals(listOf(ViewingLogEntry(500, "series", "tt9", 115_000)), lines)
    }

    @Test fun aViewingAcrossMidnightIsSplitAtACheckpoint() {
        val log = ViewingLog(dir)
        var today = 500
        val days = generateSequence { today }.iterator()
        runTest {
            val engine = Engine()
            val controller = PlaybackController(backgroundScope, { engine }, { CoreCommandResult.Success })
            ViewingRecorder(backgroundScope, controller.state, controller.nowPlaying, { "p1" }, log,
                clock = { testScheduler.currentTime }, today = { days.next() }, io = StandardTestDispatcher(testScheduler)).start()
            controller.play(selection); runCurrent()
            engine.listener(EngineEvent.Playing); runCurrent()
            advanceTimeBy(60_000); runCurrent()
            today = 501
            advanceTimeBy(60_000); runCurrent()
            engine.listener(EngineEvent.Paused); runCurrent()
        }
        log.flush()
        val byDay = ViewingLog(dir).entries("p1").associate { it.day to it.ms }
        assertEquals(mapOf(500 to 60_000L, 501 to 60_000L), byDay)
    }
}
