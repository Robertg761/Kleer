package app.kleer.playback

import app.kleer.core.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Automatic recovery: a failure or stuck playback restarts the source or starts another before any error is shown. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PlaybackHealingTest {
    private fun selection(name: String = "a", resume: Long = 0) = SelectedStream("movie", "tt1", StreamDescriptor("addon",
        Json.parseToJsonElement("""{"url":"https://media.test/$name.mkv"}""").jsonObject), resume, "tt1")

    private class Engine : PlaybackEngine {
        var listener: (EngineEvent) -> Unit = {}
        var request: PlaybackRequest? = null
        var released = false
        override var positionMs = 0L
        override var durationMs = 7_200_000L
        override var bufferedPositionMs = 0L
        override var progressReady = true
        override var transferredBytes = -1L
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
            this.listener = listener; this.request = request; positionMs = request.resumeMs
        }
        override fun play() {}
        override fun pause() {}
        override fun seekTo(positionMs: Long) { this.positionMs = positionMs }
        override fun selectAudio(trackId: String) {}
        override fun selectSubtitle(trackId: String?) {}
        override fun release() { released = true }
        fun playing() { listener(EngineEvent.Capabilities(true, Seekability.SEEKABLE)); listener(EngineEvent.Playing) }
    }
    private class Net(override var online: Boolean = true, var reaches: Boolean = true) : Connectivity {
        var probes = 0
        override suspend fun reachable(url: String): Boolean { probes++; return reaches }
    }
    private class Rig(scope: TestScope, val net: Net = Net(), policy: HealingPolicy = HealingPolicy()) {
        val engines = mutableListOf<Engine>()
        val commands = mutableListOf<CoreCommand>()
        val phases = mutableListOf<PlaybackPhase>()
        val controller = PlaybackController(scope.backgroundScope, { Engine().also(engines::add) },
            { commands += it; CoreCommandResult.Success }, healing = policy, connectivity = net)
        val state get() = controller.state.value
        val last get() = engines.last()
    }

    @Test fun aFailureWhilePlayingStartsTheSourceAgainWhereItStoppedWithoutShowingAnError() = runTest {
        val rig = Rig(this)
        val seen = mutableListOf<PlaybackPhase>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rig.controller.state.collect { seen += it.phase } }
        val first = selection()
        rig.controller.play(first, choice = SourceChoice.AUTOMATIC); runCurrent()
        rig.last.playing()
        rig.last.positionMs = 3_600_000
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.NETWORK)); runCurrent()
        assertEquals(PlaybackPhase.RESOLVING, rig.state.phase)
        assertEquals(PlaybackRecovery.RESTARTING, rig.state.recovery)
        assertEquals(3_600_000L, rig.state.positionMs)
        assertTrue(rig.engines[0].released)
        advanceTimeBy(1_001); runCurrent()
        assertEquals(2, rig.engines.size)
        assertSame(first.stream, rig.last.request!!.selection.stream)
        assertEquals(3_600_000L, rig.last.request!!.resumeMs)
        assertTrue("a restart comes back where it was, even near the end", rig.last.request!!.exactStart)
        assertEquals(PlaybackRecovery.RESTARTING, rig.state.recovery)
        rig.last.playing()
        assertNull(rig.state.recovery)
        assertEquals(PlaybackPhase.PLAYING, rig.state.phase)
        assertFalse("no error was ever on screen", PlaybackPhase.FAILED in seen)
    }

    @Test fun aSourceThatCannotBeDecodedIsReplacedByTheNextOne() = runTest {
        val rig = Rig(this)
        val first = selection("a", resume = 600_000); val second = selection("b")
        val requests = mutableListOf<AlternativeRequest>()
        rig.controller.alternativeSource = { requests += it; second }
        rig.controller.play(first, choice = SourceChoice.AUTOMATIC); runCurrent()
        rig.controller.sleepTimer.schedule(3_600_000)
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.CODEC)); runCurrent()
        assertEquals(2, rig.engines.size)
        assertSame(second.stream, rig.last.request!!.selection.stream)
        assertEquals("the new source starts where the title was left", 600_000L, rig.last.request!!.resumeMs)
        assertEquals(PlaybackRecovery.SWITCHING, rig.state.recovery)
        assertEquals(1, rig.state.sourceSwitches)
        assertSame(first.stream, requests.single().current.stream)
        assertEquals(PlaybackFailure.CODEC, requests.single().failure)
        assertEquals(SourceChoice.AUTOMATIC, requests.single().choice)
        assertNotNull("a change of source Kleer made keeps the sleep timer", rig.controller.sleepTimer.remainingMs.value)
        rig.last.playing()
        assertNull(rig.state.recovery)
        assertEquals(1, rig.state.sourceSwitches)
    }

    @Test fun whenNoSourceWorksTheFirstSourcesFailureIsShownWithHowManyWereTried() = runTest {
        val rig = Rig(this)
        val others = listOf(selection("b"), selection("c"))
        rig.controller.alternativeSource = { request -> others.firstOrNull { other -> request.tried.none { it.stream === other.stream } } }
        rig.controller.play(selection("a"), choice = SourceChoice.AUTOMATIC); runCurrent()
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.FORMAT)); runCurrent()
        assertEquals(PlaybackRecovery.SWITCHING, rig.state.recovery)
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.CODEC)); runCurrent()
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.DOLBY_VISION)); runCurrent()
        assertEquals(3, rig.engines.size)
        assertEquals(PlaybackPhase.FAILED, rig.state.phase)
        assertEquals("the failure of the source Play chose, not of the last stand-in", PlaybackFailure.FORMAT, rig.state.failure)
        assertEquals(2, rig.state.sourceSwitches)
        assertNull(rig.state.recovery)
        assertFalse(rig.state.waitingForConnection)
    }

    @Test fun aDeadLinkAtTheStartGetsOneFreshStartThenAnotherSource() = runTest {
        val rig = Rig(this)
        val second = selection("b")
        rig.controller.alternativeSource = { second }
        rig.controller.play(selection("a"), choice = SourceChoice.AUTOMATIC); runCurrent()
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.EXPIRED)); advanceTimeBy(1_001); runCurrent()
        assertEquals(2, rig.engines.size)
        assertEquals("a.mkv", rig.last.request!!.selection.stream.payload["url"]!!.jsonPrimitive.content.substringAfterLast('/'))
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.EXPIRED)); runCurrent()
        assertEquals(3, rig.engines.size)
        assertSame(second.stream, rig.last.request!!.selection.stream)
    }

    /**
     * Paused for a long time, the player was let go (parked). Play starts the same source again where it was paused; its
     * link may have died meanwhile, so it gets a fresh start, then the next best source, at the same place, and no error
     * or source list is shown on the way.
     */
    @Test fun playAfterALongPauseFindsTheSourceAgainOrTheNextBestAtTheSamePlace() = runTest {
        val rig = Rig(this)
        val seen = mutableListOf<PlaybackPhase>()
        val first = selection("a"); val second = selection("b")
        rig.controller.alternativeSource = { second }
        rig.controller.play(first, choice = SourceChoice.PICKED); runCurrent()
        rig.last.playing()
        rig.last.positionMs = 1_800_000
        rig.controller.pause(); rig.controller.park(); runCurrent()
        assertTrue(rig.state.parked)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rig.controller.state.collect { seen += it.phase } }
        rig.controller.resume(); runCurrent()
        assertEquals(2, rig.engines.size)
        assertSame(first.stream, rig.last.request!!.selection.stream)
        assertEquals(1_800_000L, rig.last.request!!.resumeMs)
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.EXPIRED)); advanceTimeBy(1_001); runCurrent()
        assertSame("a dead link first gets a fresh start", first.stream, rig.last.request!!.selection.stream)
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.EXPIRED)); runCurrent()
        assertSame("then the next best source", second.stream, rig.last.request!!.selection.stream)
        assertEquals(1_800_000L, rig.last.request!!.resumeMs)
        rig.last.playing()
        assertEquals(PlaybackPhase.PLAYING, rig.state.phase)
        assertFalse("no error was ever on screen", PlaybackPhase.FAILED in seen)
    }

    @Test fun whenEverySourceFailsAlikeEachStandInGetsOneStart() = runTest {
        val rig = Rig(this)
        val others = List(6) { selection("other$it") }
        rig.controller.alternativeSource = { request -> others.firstOrNull { other -> request.tried.none { it.stream === other.stream } } }
        rig.controller.play(selection("a"), choice = SourceChoice.AUTOMATIC); runCurrent()
        repeat(8) { if (rig.state.phase != PlaybackPhase.FAILED) { rig.last.listener(EngineEvent.Failed(PlaybackFailure.NOT_MEDIA)); advanceTimeBy(1_001); runCurrent() } }
        // The source Play chose twice, then three others once each.
        assertEquals(5, rig.engines.size)
        assertEquals(PlaybackPhase.FAILED, rig.state.phase)
        assertEquals(3, rig.state.sourceSwitches)
    }

    @Test fun aSourceTheViewerChoseKnowingItIsSlowIsNeverSwapped() = runTest {
        val rig = Rig(this)
        var asked = 0
        rig.controller.alternativeSource = { asked++; selection("b") }
        rig.controller.play(selection("a"), choice = SourceChoice.PICKED_SLOW); runCurrent()
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.CODEC)); runCurrent()
        assertEquals(0, asked)
        assertEquals(PlaybackPhase.FAILED, rig.state.phase)
        assertEquals(PlaybackFailure.CODEC, rig.state.failure)
        // And it is given all the time it needs to start.
        rig.controller.play(selection("a"), choice = SourceChoice.PICKED_SLOW); runCurrent()
        rig.last.progressReady = false
        advanceTimeBy(10 * 60_000L); runCurrent()
        assertEquals(PlaybackPhase.RESOLVING, rig.state.phase)
    }

    @Test fun withTheConnectionGoneNothingIsUsedUpAndPlaybackCarriesOnWhenItIsBack() = runTest {
        val net = Net()
        val rig = Rig(this, net)
        var asked = 0
        rig.controller.alternativeSource = { asked++; selection("b") }
        val first = selection("a")
        rig.controller.play(first, choice = SourceChoice.AUTOMATIC); runCurrent()
        rig.last.playing()
        rig.last.positionMs = 1_200_000
        net.reaches = false
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.NETWORK)); runCurrent()
        assertEquals(PlaybackPhase.FAILED, rig.state.phase)
        assertTrue(rig.state.waitingForConnection)
        assertEquals(0, asked)
        assertEquals(1, rig.engines.size)
        advanceTimeBy(35_000); runCurrent()
        assertEquals("still waiting", 1, rig.engines.size)
        net.reaches = true
        advanceTimeBy(10_001); runCurrent()
        assertEquals(2, rig.engines.size)
        assertSame(first.stream, rig.last.request!!.selection.stream)
        assertEquals(1_200_000L, rig.last.request!!.resumeMs)
        assertFalse(rig.state.waitingForConnection)
        assertNull(rig.state.failure)
    }

    @Test fun whileTheAppIsHiddenAReturningConnectionLeavesAPausedPlayerNotPlayback() = runTest {
        val net = Net(reaches = false)
        val rig = Rig(this, net)
        rig.controller.play(selection("a"), choice = SourceChoice.AUTOMATIC); runCurrent()
        rig.last.playing(); rig.last.positionMs = 90_000
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.NETWORK)); runCurrent()
        assertTrue(rig.state.waitingForConnection)
        rig.controller.setForeground(false)
        net.reaches = true
        advanceTimeBy(10_001); runCurrent()
        assertEquals(1, rig.engines.size)
        assertTrue(rig.state.parked)
        assertEquals(PlaybackPhase.PAUSED, rig.state.phase)
        rig.controller.setForeground(true)
        rig.controller.resume(); runCurrent()
        assertEquals(2, rig.engines.size)
        assertEquals(90_000L, rig.last.request!!.resumeMs)
    }

    @Test fun aViewerWhoHadPausedStaysPausedAcrossARestart() = runTest {
        val rig = Rig(this)
        rig.controller.play(selection("a")); runCurrent()
        rig.last.playing(); rig.last.positionMs = 50_000
        rig.controller.pause()
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.SOURCE)); runCurrent()
        assertEquals(PlaybackPhase.PAUSED, rig.state.phase)
        advanceTimeBy(1_001); runCurrent()
        assertEquals(2, rig.engines.size)
        assertFalse(rig.last.request!!.playWhenReady)
        assertEquals(50_000L, rig.last.request!!.resumeMs)
        assertFalse(rig.state.playWhenReady)
    }

    @Test fun aSourceThatNeverStartsIsRestartedThenReplaced() = runTest {
        val rig = Rig(this)
        val second = selection("b")
        rig.controller.alternativeSource = { second }
        rig.controller.play(selection("a"), choice = SourceChoice.AUTOMATIC); runCurrent()
        rig.last.progressReady = false
        advanceTimeBy(19_000); runCurrent()
        assertEquals(1, rig.engines.size)
        advanceTimeBy(2_500); runCurrent()   // twenty seconds with nothing arriving, then the restart's short wait
        assertEquals(2, rig.engines.size)
        assertNull("a source that had not started is simply still starting", rig.state.recovery)
        rig.last.progressReady = false
        advanceTimeBy(21_000); runCurrent()
        assertEquals(3, rig.engines.size)
        assertSame(second.stream, rig.last.request!!.selection.stream)
        assertEquals(PlaybackRecovery.SWITCHING, rig.state.recovery)
        // Silence from that one too is not about the sources any more: the viewer is told.
        rig.last.progressReady = false
        advanceTimeBy(21_000); runCurrent()
        assertEquals(3, rig.engines.size)
        assertEquals(PlaybackPhase.FAILED, rig.state.phase)
        assertEquals(PlaybackFailure.NETWORK, rig.state.failure)
    }

    @Test fun aSlowStartThatKeepsReceivingIsLeftAlone() = runTest {
        val rig = Rig(this)
        rig.controller.alternativeSource = { selection("b") }
        rig.controller.play(selection("a"), choice = SourceChoice.AUTOMATIC); runCurrent()
        rig.last.progressReady = false
        rig.last.transferredBytes = 0
        repeat(240) { rig.last.transferredBytes += 100_000; advanceTimeBy(500); runCurrent() }
        assertEquals("two minutes of a slow but live download", 1, rig.engines.size)
        assertEquals(PlaybackPhase.RESOLVING, rig.state.phase)
    }

    @Test fun bufferingWithNothingArrivingIsTreatedAsALostConnection() = runTest {
        val rig = Rig(this)
        rig.controller.play(selection("a"), choice = SourceChoice.AUTOMATIC); runCurrent()
        rig.last.playing(); rig.last.positionMs = 400_000; rig.last.bufferedPositionMs = 400_000
        rig.last.listener(EngineEvent.Buffering)
        advanceTimeBy(44_000); runCurrent()
        assertEquals(1, rig.engines.size)
        advanceTimeBy(3_000); runCurrent()
        assertEquals(2, rig.engines.size)
        assertEquals(400_000L, rig.last.request!!.resumeMs)
        // A buffer that is filling, however slowly, is not stuck.
        rig.last.playing(); rig.last.positionMs = 500_000; rig.last.bufferedPositionMs = 500_000
        rig.last.listener(EngineEvent.Buffering)
        repeat(240) { rig.last.bufferedPositionMs += 100; advanceTimeBy(500); runCurrent() }
        assertEquals(2, rig.engines.size)
    }

    @Test fun aPictureThatIsPlayingButNotMovingIsRestarted() = runTest {
        val rig = Rig(this)
        rig.controller.play(selection("a")); runCurrent()
        rig.last.playing(); rig.last.positionMs = 700_000
        advanceTimeBy(14_000); runCurrent()
        assertEquals(1, rig.engines.size)
        advanceTimeBy(3_500); runCurrent()
        assertEquals(2, rig.engines.size)
        assertEquals(700_000L, rig.last.request!!.resumeMs)
        // Paused, or moving, nothing is restarted.
        rig.last.playing()
        repeat(120) { rig.last.positionMs += 500; advanceTimeBy(500); runCurrent() }
        rig.controller.pause()
        advanceTimeBy(120_000); runCurrent()
        assertEquals(2, rig.engines.size)
    }

    @Test fun aShortClipInPlaceOfTheVideoIsSwappedOnlyWhenKleerChoseTheSource() = runTest {
        val film = PlaybackMetadata("Film", expectedDurationMs = 169 * 60_000L)
        for (choice in listOf(SourceChoice.AUTOMATIC, SourceChoice.PICKED)) {
            val rig = Rig(this)
            val second = selection("b")
            rig.controller.alternativeSource = { request -> assertNull(request.failure); second }
            rig.controller.play(selection("a", resume = 80 * 60_000L), film, choice); runCurrent()
            rig.last.durationMs = 20_000
            rig.last.positionMs = 0
            rig.last.playing()
            advanceTimeBy(1_100); runCurrent()
            if (choice == SourceChoice.AUTOMATIC) {
                assertEquals(2, rig.engines.size)
                assertSame(second.stream, rig.last.request!!.selection.stream)
                assertEquals("the real video starts where the title was left", 80 * 60_000L, rig.last.request!!.resumeMs)
                assertEquals(PlaybackRecovery.SWITCHING, rig.state.recovery)
                assertTrue("nothing about the clip is saved", rig.commands.none { it is CoreCommand.ReportPlayback })
                // Only once: a second short video is left playing with its warning.
                rig.last.durationMs = 20_000; rig.last.playing()
                advanceTimeBy(1_100); runCurrent()
                assertEquals(2, rig.engines.size)
                assertTrue(rig.state.shortSource)
            } else {
                assertEquals(1, rig.engines.size)
                assertTrue(rig.state.shortSource)
            }
        }
    }

    @Test fun playingForAWhileEndsAnIncidentSoTheNextFailureGetsItsRestartsAgain() = runTest {
        val rig = Rig(this)
        rig.controller.play(selection("a")); runCurrent()
        repeat(4) { round ->
            rig.last.playing()
            repeat(130) { rig.last.positionMs += 500; advanceTimeBy(500); runCurrent() }
            rig.last.listener(EngineEvent.Failed(PlaybackFailure.NETWORK)); advanceTimeBy(1_001); runCurrent()
            assertEquals(round + 2, rig.engines.size)
            assertNull(rig.state.failure)
        }
        // Failing again and again without playing in between runs out: two restarts once it has played, then the error.
        rig.last.playing()
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.NETWORK)); advanceTimeBy(1_001); runCurrent()
        rig.last.playing()
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.NETWORK)); advanceTimeBy(4_001); runCurrent()
        rig.last.playing()
        val before = rig.engines.size
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.NETWORK)); advanceTimeBy(10_000); runCurrent()
        assertEquals(before, rig.engines.size)
        assertEquals(PlaybackPhase.FAILED, rig.state.phase)
        assertEquals(PlaybackFailure.NETWORK, rig.state.failure)
    }

    @Test fun tryAgainGoesBackToTheSourceThatLastPlayed() = runTest {
        val rig = Rig(this, policy = HealingPolicy(restartsAfterPlaying = 0))
        val first = selection("a"); val second = selection("b"); val third = selection("c")
        rig.controller.alternativeSource = { request -> listOf(second, third).firstOrNull { other -> request.tried.none { it.stream === other.stream } } }
        rig.controller.play(first, choice = SourceChoice.AUTOMATIC); runCurrent()
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.CODEC)); runCurrent()
        rig.last.playing(); rig.last.positionMs = 240_000          // the second source plays
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.EXPIRED)); runCurrent()   // then its link dies
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.CODEC)); runCurrent()    // and the third never starts
        assertEquals(PlaybackPhase.FAILED, rig.state.phase)
        assertEquals("what is shown is about the source that was playing", PlaybackFailure.EXPIRED, rig.state.failure)
        rig.controller.retry(); runCurrent()
        assertEquals(PlaybackPhase.RESOLVING, rig.state.phase)
        assertSame(second.stream, rig.last.request!!.selection.stream)
        assertEquals(240_000L, rig.last.request!!.resumeMs)
    }

    @Test fun stoppingOrChoosingSomethingElseEndsAnyRecovery() = runTest {
        val rig = Rig(this)
        rig.controller.play(selection("a")); runCurrent()
        rig.last.playing()
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.NETWORK)); runCurrent()
        rig.controller.stop(); runCurrent()
        advanceTimeBy(60_000); runCurrent()
        assertEquals(1, rig.engines.size)
        assertEquals(PlaybackPhase.IDLE, rig.state.phase)
    }

    @Test fun failuresAboutTheDeviceAreShownAtOnce() = runTest {
        val rig = Rig(this)
        var asked = 0
        rig.controller.alternativeSource = { asked++; selection("b") }
        rig.controller.play(selection("a"), choice = SourceChoice.AUTOMATIC); runCurrent()
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.TORRENT_RELEASE)); runCurrent()
        assertEquals(PlaybackPhase.FAILED, rig.state.phase)
        assertEquals(0, asked)
    }

    @Test fun theStepForEachFailure() {
        // Fresh start first, another source when that is spent.
        for (failure in listOf(PlaybackFailure.NETWORK, PlaybackFailure.EXPIRED, PlaybackFailure.SOURCE, PlaybackFailure.NOT_MEDIA)) {
            assertEquals(HealStep.RESTART, healStep(failure, played = false, restartLeft = true))
            assertEquals(HealStep.ALTERNATIVE, healStep(failure, played = true, restartLeft = false))
        }
        // About the source unless it was playing a moment ago.
        for (failure in listOf(PlaybackFailure.CODEC, PlaybackFailure.DOLBY_VISION, PlaybackFailure.FORMAT, PlaybackFailure.HOST_NOT_FOUND)) {
            assertEquals(HealStep.ALTERNATIVE, healStep(failure, played = false, restartLeft = true))
            assertEquals(HealStep.RESTART, healStep(failure, played = true, restartLeft = true))
        }
        assertEquals(HealStep.ALTERNATIVE, healStep(PlaybackFailure.PROTECTED, played = true, restartLeft = true))
        assertEquals(HealStep.SURFACE, healStep(PlaybackFailure.AUDIO_OUTPUT, played = true, restartLeft = true))
        assertEquals(HealStep.SURFACE, healStep(PlaybackFailure.CORE_STARTUP, played = false, restartLeft = true))
        // Every failure has an answer.
        PlaybackFailure.entries.forEach { healStep(it, played = false, restartLeft = false) }
    }
}
