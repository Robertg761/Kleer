package app.kleer.playback

import app.kleer.core.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Rewind when resuming: when, and how far, playback starts before the place the viewer left. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ResumeRewindTest {
    // When and how far: the rules alone.

    @Test fun aLongPauseRewindsByTheChosenLength() {
        assertEquals(595_000L, ResumeRewind.afterPause(600_000, 5_000, pausedForMs = 60_000, lastJumpMs = 0, live = false))
        assertEquals(570_000L, ResumeRewind.afterPause(600_000, 30_000, pausedForMs = 3_600_000, lastJumpMs = null, live = false))
    }

    @Test fun aShortPauseOffOrLiveDoesNotRewind() {
        assertNull(ResumeRewind.afterPause(600_000, 5_000, pausedForMs = 59_999, lastJumpMs = null, live = false))
        assertNull(ResumeRewind.afterPause(600_000, 5_000, pausedForMs = null, lastJumpMs = null, live = false))
        assertNull(ResumeRewind.afterPause(600_000, 0, pausedForMs = 120_000, lastJumpMs = null, live = false))
        assertNull(ResumeRewind.afterPause(600_000, 5_000, pausedForMs = 120_000, lastJumpMs = null, live = true))
    }

    @Test fun theFirstSecondsOfAVideoAreNotRewound() {
        assertNull(ResumeRewind.afterPause(9_000, 5_000, pausedForMs = 120_000, lastJumpMs = null, live = false))
        assertNull(ResumeRewind.atStart(8_000, 5_000, recent = null))
    }

    @Test fun neverBeforeTheStart() {
        assertEquals(0L, ResumeRewind.afterPause(12_000, 30_000, pausedForMs = 120_000, lastJumpMs = null, live = false))
        assertEquals(0L, ResumeRewind.atStart(20_000, 30_000, recent = null))
    }

    /** A seek, a Skip intro jump or the start of the source just before the pause: rewinding would undo it. */
    @Test fun noRewindRightAfterAJump() {
        assertNull(ResumeRewind.afterPause(600_000, 5_000, pausedForMs = 120_000, lastJumpMs = 597_000, live = false))
        assertNull("A seek made during the pause", ResumeRewind.afterPause(600_000, 5_000, 120_000, lastJumpMs = 600_000, live = false))
        assertEquals(595_000L, ResumeRewind.afterPause(600_000, 5_000, pausedForMs = 120_000, lastJumpMs = 590_000, live = false))
    }

    @Test fun startingAtASavedPlaceRewinds() {
        assertEquals(1_195_000L, ResumeRewind.atStart(1_200_000, 5_000, recent = null))
        assertEquals("Something else was on a moment ago", 1_190_000L, ResumeRewind.atStart(1_200_000, 10_000,
            ResumeRewind.Recent(sameVideo = false, sameTitle = false, pausedForMs = null)))
        assertNull("Start over", ResumeRewind.atStart(0, 5_000, recent = null))
    }

    @Test fun anEpisodeChangeOrAChangeOfSourceDoesNotRewind() {
        assertNull(ResumeRewind.atStart(1_200_000, 5_000, ResumeRewind.Recent(sameVideo = false, sameTitle = true, pausedForMs = null)))
        assertNull(ResumeRewind.atStart(1_200_000, 5_000, ResumeRewind.Recent(sameVideo = true, sameTitle = true, pausedForMs = null)))
        assertNull(ResumeRewind.atStart(1_200_000, 5_000, ResumeRewind.Recent(sameVideo = true, sameTitle = true, pausedForMs = 30_000)))
        assertEquals("It had been paused a long while before the source changed", 1_195_000L,
            ResumeRewind.atStart(1_200_000, 5_000, ResumeRewind.Recent(sameVideo = true, sameTitle = true, pausedForMs = 90_000)))
    }

    @Test fun onlyTheOfferedLengthsAreAccepted() {
        assertEquals(5_000L, PlaybackPreferences().resumeRewindMs)
        ResumeRewind.CHOICES.forEach { PlaybackPreferences(resumeRewindMs = it) }
        assertThrows(IllegalArgumentException::class.java) { PlaybackPreferences(resumeRewindMs = 7_000) }
    }

    @Test fun oneRewindPerLongPause() {
        var now = 0L
        val rewinder = ResumeRewinder { now }
        rewinder.started(0)
        rewinder.active("v", "m", paused = false)
        now += 600_000
        rewinder.active("v", "m", paused = true)
        now += 120_000
        assertEquals(595_000L, rewinder.afterPause(600_000, 5_000, live = false))
        assertNull("The same pause, spent", rewinder.afterPause(595_000, 5_000, live = false))
    }

    // In the controller.

    private fun selection(resume: Long, video: String = "tt1:1:3", meta: String = "tt1") = SelectedStream("series", video,
        StreamDescriptor("addon", Json.parseToJsonElement("""{"url":"https://media.test/v.mkv"}""").jsonObject), resume, meta)

    private class Engine : PlaybackEngine {
        var listener: (EngineEvent) -> Unit = {}
        var request: PlaybackRequest? = null
        val seeks = mutableListOf<Long>()
        override var positionMs = 0L
        override var durationMs = 50 * 60_000L
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
            this.listener = listener; this.request = request; positionMs = request.resumeMs
            listener(EngineEvent.Capabilities(true, Seekability.SEEKABLE)); listener(EngineEvent.Playing)
        }
        override fun play() { listener(EngineEvent.Playing) }
        override fun pause() { listener(EngineEvent.Paused) }
        override fun seekTo(positionMs: Long) { seeks += positionMs; this.positionMs = positionMs }
        override fun selectAudio(trackId: String) {}
        override fun selectSubtitle(trackId: String?) {}
        override fun release() {}
    }

    private class Setup(val controller: PlaybackController, val engines: List<Engine>, val reports: List<Long>, val clock: LongArray)

    private fun TestScope.setup(): Setup {
        val engines = mutableListOf<Engine>()
        val reports = mutableListOf<Long>()
        val clock = longArrayOf(1_000_000)
        val controller = PlaybackController(backgroundScope, { Engine().also(engines::add) }, { command ->
            if (command is CoreCommand.ReportPlayback) reports += command.positionMs
            CoreCommandResult.Success
        }, clock = { clock[0] })
        return Setup(controller, engines, reports, clock)
    }

    @Test fun resumeFromContinueWatchingStartsBeforeTheSavedPlace() = runTest {
        val s = setup()
        s.controller.play(selection(1_200_000), resuming = true); runCurrent()
        assertEquals(1_195_000L, s.engines.last().request!!.resumeMs)
        assertEquals("Resumed from shows the real start", 1_195_000L, s.controller.state.value.startedFromMs)
        assertEquals(1_200_000L, s.controller.state.value.rewoundFromMs)
        // The saved Watch progress is not moved back by the replayed seconds.
        s.controller.pause(); runCurrent()
        assertTrue("reports ${s.reports}", s.reports.isNotEmpty() && s.reports.all { it >= 1_200_000L })
    }

    @Test fun startOverAndOtherStartsAreNotRewound() = runTest {
        val s = setup()
        s.controller.play(selection(0), resuming = true); runCurrent()
        assertEquals(0L, s.engines.last().request!!.resumeMs)
        s.clock[0] += 600_000
        // Not a Resume (a start the controller makes for other reasons, or a caller that does not ask for it).
        s.controller.play(selection(1_200_000, video = "tt2", meta = "tt2")); runCurrent()
        assertEquals(1_200_000L, s.engines.last().request!!.resumeMs)
    }

    @Test fun theNextEpisodeIsNotRewound() = runTest {
        val s = setup()
        s.controller.play(selection(600_000, video = "tt1:1:3"), resuming = true); runCurrent()
        s.clock[0] += 10_000
        s.controller.pause(); runCurrent()
        // Episodes, a moment later: the next one has a saved place of its own.
        s.controller.stop(); runCurrent()
        s.clock[0] += 5_000
        s.controller.play(selection(300_000, video = "tt1:1:4"), resuming = true); runCurrent()
        assertEquals(300_000L, s.engines.last().request!!.resumeMs)
    }

    /**
     * The player is still alive after the pause (not parked): Play carries on from where it is. Media3 keeps no back
     * buffer here, so a step back would throw away what is buffered and make the viewer wait.
     */
    @Test fun playAfterALongPauseWithThePlayerStillThereDoesNotSeekBack() = runTest {
        val s = setup()
        s.controller.play(selection(0), resuming = true); runCurrent()
        val engine = s.engines.single()
        engine.positionMs = 600_000
        s.controller.pause(); runCurrent()
        s.clock[0] += 10 * 60_000
        s.controller.resume(); runCurrent()
        assertTrue(engine.seeks.isEmpty())
        assertEquals(1, s.engines.size)
        assertEquals(PlaybackPhase.PLAYING, s.controller.state.value.phase)
        assertNull(s.controller.state.value.rewoundFromMs)
    }

    @Test fun aShortPauseOrASeekDuringThePauseDoesNotRewind() = runTest {
        val s = setup()
        s.controller.play(selection(0), resuming = true); runCurrent()
        val engine = s.engines.single()
        engine.positionMs = 600_000
        s.controller.pause(); runCurrent()
        s.clock[0] += 30_000
        s.controller.resume(); runCurrent()
        assertTrue(engine.seeks.isEmpty())
        s.controller.pause(); runCurrent()
        s.controller.seekTo(900_000); runCurrent()
        s.clock[0] += 120_000
        s.controller.resume(); runCurrent()
        assertEquals(listOf(900_000L), engine.seeks)
        assertNull(s.controller.state.value.rewoundFromMs)
    }

    /** The TV lets a long-paused player go (parked); Play starts the source again, already a few seconds back. */
    @Test fun aParkedPlayerStartsAgainAlreadyRewound() = runTest {
        val s = setup()
        s.controller.play(selection(0), resuming = true); runCurrent()
        s.engines.single().positionMs = 600_000
        s.controller.pause(); runCurrent()
        s.controller.park(); runCurrent()
        s.clock[0] += 10 * 60_000
        s.controller.resume(); runCurrent()
        val restart = s.engines.last()
        assertEquals(2, s.engines.size)
        assertEquals("One start, at the rewound place", 595_000L, restart.request!!.resumeMs)
        assertTrue("No second seek", restart.seeks.isEmpty())
        assertEquals(595_000L, s.controller.state.value.startedFromMs)
        assertEquals(600_000L, s.controller.state.value.rewoundFromMs)
    }

    @Test fun aSaveNearTheEndThatStartsOverForgetsTheRewind() = runTest {
        val s = setup()
        s.controller.play(selection(49 * 60_000L), resuming = true); runCurrent()
        s.engines.single().listener(EngineEvent.StartPosition(0)); runCurrent()
        assertNull(s.controller.state.value.rewoundFromMs)
    }

    // Saved Watch progress never moves back (the reviewer's five scenarios).

    private fun TestScope.resumeAt20Minutes(s: Setup): Engine {
        s.controller.play(selection(1_200_000), resuming = true); runCurrent()
        return s.engines.last().also { assertEquals(1_195_000L, it.request!!.resumeMs) }
    }

    @Test fun leavingInsideTheReplayedSecondsKeepsTheSavedPlace() = runTest {
        val s = setup()
        resumeAt20Minutes(s)
        s.engines.last().positionMs = 1_197_000
        s.controller.stop(); runCurrent()
        assertTrue("reports ${s.reports}", s.reports.isNotEmpty() && s.reports.all { it >= 1_200_000L })
    }

    @Test fun repeatedShortVisitsNeverWalkTheSavedPlaceBack() = runTest {
        val s = setup()
        var saved = 1_200_000L
        repeat(3) {
            s.controller.play(selection(saved), resuming = true); runCurrent()
            s.engines.last().positionMs = s.engines.last().request!!.resumeMs + 2_000
            s.controller.stop(); runCurrent()
            assertEquals(1_200_000L, s.reports.last())
            saved = s.reports.last()
            s.clock[0] += 10 * 60_000
        }
    }

    @Test fun aParkedRestartThenBackKeepsTheSavedPlace() = runTest {
        val s = setup()
        s.controller.play(selection(0), resuming = true); runCurrent()
        s.engines.single().positionMs = 600_000
        s.controller.pause(); runCurrent()
        s.controller.park(); runCurrent()
        s.clock[0] += 61_000
        s.controller.resume(); runCurrent()
        assertEquals(595_000L, s.engines.last().request!!.resumeMs)
        s.engines.last().positionMs = 596_000
        s.controller.stop(); runCurrent()
        assertTrue("reports ${s.reports}", s.reports.filter { it > 0 }.all { it >= 600_000L })
    }

    @Test fun choosingASourceInsideTheReplayedSecondsStartsWhereTheViewerLeft() = runTest {
        val s = setup()
        resumeAt20Minutes(s)
        s.engines.last().positionMs = 1_197_000
        assertEquals(1_200_000L, s.controller.stopForSourcePicker()); runCurrent()
        assertTrue("reports ${s.reports}", s.reports.all { it >= 1_200_000L })
    }

    @Test fun aRetryInsideTheReplayedSecondsKeepsTheFloor() = runTest {
        val s = setup()
        resumeAt20Minutes(s)
        s.engines.last().positionMs = 1_196_000
        s.engines.last().listener(EngineEvent.Failed(PlaybackFailure.NETWORK)); runCurrent()
        assertEquals(PlaybackPhase.FAILED, s.controller.state.value.phase)
        s.controller.retry(); runCurrent()
        assertEquals(2, s.engines.size)
        assertEquals(1_200_000L, s.controller.state.value.rewoundFromMs)
        s.engines.last().positionMs = 1_197_000
        s.controller.stop(); runCurrent()
        assertTrue("reports ${s.reports}", s.reports.all { it >= 1_200_000L })
    }

    @Test fun aViewerSeekBackOrAnotherVideoDropsTheFloor() = runTest {
        val s = setup()
        resumeAt20Minutes(s)
        s.controller.seekTo(1_000_000); runCurrent()
        assertEquals(1_000_000L, s.reports.last())
        s.clock[0] += 10 * 60_000
        resumeAt20Minutes(s)
        s.clock[0] += 10 * 60_000
        s.controller.play(selection(0, video = "tt9", meta = "tt9")); runCurrent()
        s.engines.last().positionMs = 3_000
        s.controller.pause(); runCurrent()
        assertEquals(3_000L, s.reports.last())
    }

    @Test fun nearTheEndIsJudgedFromTheSavedPlace() = runTest {
        val s = setup()
        resumeAt20Minutes(s)
        assertEquals(1_200_000L, s.engines.last().request!!.restartJudgedFromMs)
    }
}
