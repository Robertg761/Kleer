package app.kleer.playback

import app.kleer.core.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PlaybackOptionFailureProgressTest {
    private class Engine : PlaybackEngine {
        var listener: (EngineEvent) -> Unit = {}
        override var positionMs = 0L
        override val durationMs = 125_000L
        var releases = 0
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
            this.listener = listener
            positionMs = request.resumeMs
        }
        override fun applyOptions(options: PlaybackOptions) { listener(EngineEvent.Failed(PlaybackFailure.CODEC)) }
        override fun play() {}
        override fun pause() {}
        override fun seekTo(positionMs: Long) { this.positionMs = positionMs }
        override fun selectAudio(trackId: String) {}
        override fun selectSubtitle(trackId: String?) {}
        override fun release() { releases++ }
    }

    @Test fun optionFailureKeepsExistingSaveWarningUntilFinalAcknowledgmentAndRetriesOnlyLatestStoppedPosition() = runTest {
        for (finalSucceeds in listOf(true, false)) {
            val selected = SelectedStream("movie", "progress-${finalSucceeds}", StreamDescriptor("fixture", buildJsonObject {
                put("url", "https://media.test/private")
            }), 10_000)
            val engine = Engine()
            var created = 0
            val commands = mutableListOf<CoreCommand>()
            val finalAcknowledgment = CompletableDeferred<CoreCommandResult>()
            val storageFailure = CoreCommandResult.Failure(CoreError(CoreOperation.STORAGE, "command", CoreErrorCategory.STORAGE))
            var reportCount = 0
            val owner = PlaybackController(backgroundScope, { created++; engine }, { command ->
                commands += command
                if (command is CoreCommand.ReportPlayback) when (++reportCount) {
                    1 -> storageFailure
                    2 -> finalAcknowledgment.await()
                    else -> CoreCommandResult.Success
                } else CoreCommandResult.Success
            })
            owner.play(selected); runCurrent()
            owner.seekTo(30_000); runCurrent()
            val oldReport = commands.filterIsInstance<CoreCommand.ReportPlayback>().single()
            assertEquals(CoreErrorCategory.STORAGE, owner.state.value.progressFailure)
            assertTrue(owner.state.value.canRetryProgress)

            engine.positionMs = 45_123
            owner.updatePreferences(PlaybackPreferences(PlaybackOptions(1.5f, VideoFit.CROP)))
            // clear() must not publish a gap before the final persistence acknowledgment.
            assertEquals(CoreErrorCategory.STORAGE, owner.state.value.progressFailure)
            assertEquals(PlaybackPhase.FAILED, owner.state.value.phase)
            assertEquals(PlaybackFailure.CODEC, owner.state.value.failure)
            assertEquals(45_123L, owner.state.value.positionMs)
            assertFalse(owner.state.value.playWhenReady)
            assertEquals(1, engine.releases)
            runCurrent()
            val finalReport = commands.filterIsInstance<CoreCommand.ReportPlayback>().last()
            assertEquals(45_123L, finalReport.positionMs)
            assertTrue(finalReport.paused)
            assertFalse(finalReport.seek)
            assertFalse(finalReport.ended)
            assertNotEquals(oldReport, finalReport)
            val stopped = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { owner.awaitStopped() }
            assertFalse(stopped.isCompleted)
            assertEquals(CoreErrorCategory.STORAGE, owner.state.value.progressFailure)
            owner.retryProgress(); runCurrent()
            assertEquals(listOf(oldReport, finalReport), commands.filterIsInstance<CoreCommand.ReportPlayback>())
            assertEquals(1, commands.filterIsInstance<CoreCommand.StartPlayback>().size)
            assertFalse(stopped.isCompleted)

            finalAcknowledgment.complete(if (finalSucceeds) CoreCommandResult.Success else storageFailure)
            runCurrent()
            assertEquals(if (finalSucceeds) CoreCommandResult.Success else storageFailure, stopped.await())
            assertTrue(commands.last() is CoreCommand.StopPlayback)
            if (finalSucceeds) {
                assertNull(owner.state.value.progressFailure)
                assertFalse(owner.state.value.canRetryProgress)
                owner.retryProgress(); runCurrent()
                assertEquals(listOf(oldReport, finalReport), commands.filterIsInstance<CoreCommand.ReportPlayback>())
            } else {
                assertEquals(CoreErrorCategory.STORAGE, owner.state.value.progressFailure)
                assertTrue(owner.state.value.canRetryProgress)
                owner.retryProgress(); runCurrent()
                assertEquals(listOf(oldReport, finalReport, finalReport), commands.filterIsInstance<CoreCommand.ReportPlayback>())
                assertEquals(2, commands.filterIsInstance<CoreCommand.StartPlayback>().size)
                assertEquals(1, created)
                assertEquals(45_123L, owner.state.value.positionMs)
                assertEquals(PlaybackPhase.FAILED, owner.state.value.phase)
                assertTrue(commands.last() is CoreCommand.StopPlayback)
                assertEquals(CoreCommandResult.Success, owner.awaitStopped())
                assertNull(owner.state.value.progressFailure)
                assertFalse(owner.state.value.canRetryProgress)
            }
        }
    }
}
