package app.kleer.playback.torrent

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WakeablePollerTest {
    private fun TestScope.start(poller: WakeablePoller, steps: MutableList<Pair<Long, Boolean>>) =
        backgroundScope.launch { poller.run { steps += testScheduler.currentTime to it } }

    @Test fun periodicStepsRunEveryPeriodWithoutWakes() = runTest {
        val steps = mutableListOf<Pair<Long, Boolean>>()
        start(WakeablePoller(250) { testScheduler.currentTime }, steps)
        runCurrent(); advanceTimeBy(500); runCurrent()
        assertEquals(listOf(0L to true, 250L to true, 500L to true), steps)
    }

    // A wake must not push the storage check, refund and stall detection back.
    @Test fun wakeRunsAnExtraStepWithoutPostponingThePeriodicOne() = runTest {
        val steps = mutableListOf<Pair<Long, Boolean>>()
        val poller = WakeablePoller(250) { testScheduler.currentTime }
        start(poller, steps)
        runCurrent(); advanceTimeBy(100)
        poller.wake(); runCurrent()
        advanceTimeBy(150); runCurrent()
        assertEquals(listOf(0L to true, 100L to false, 250L to true), steps)
    }

    @Test fun burstOfWakesRunsOneStep() = runTest {
        val steps = mutableListOf<Pair<Long, Boolean>>()
        val poller = WakeablePoller(250) { testScheduler.currentTime }
        start(poller, steps)
        runCurrent(); advanceTimeBy(100)
        repeat(5) { poller.wake() }
        runCurrent()
        assertEquals(listOf(0L to true, 100L to false), steps)
    }

    // An alert arriving while a step runs must not be lost until the next tick.
    @Test fun wakeDuringAStepRunsAnotherStep() = runTest {
        val steps = mutableListOf<Pair<Long, Boolean>>()
        val poller = WakeablePoller(250) { testScheduler.currentTime }
        backgroundScope.launch {
            poller.run { periodic ->
                steps += testScheduler.currentTime to periodic
                if (steps.size == 1) poller.wake()
            }
        }
        runCurrent()
        assertEquals(listOf(0L to true, 0L to false), steps)
    }

    @Test fun wakeBeforeRunIsNotLost() = runTest {
        val steps = mutableListOf<Pair<Long, Boolean>>()
        val poller = WakeablePoller(250) { testScheduler.currentTime }
        poller.wake()
        start(poller, steps)
        runCurrent()
        assertEquals(listOf(0L to true), steps) // The first step already satisfies it.
        advanceTimeBy(100); poller.wake(); runCurrent()
        assertEquals(listOf(0L to true, 100L to false), steps)
    }

    @Test fun cancellationStopsTheLoop() = runTest {
        val steps = mutableListOf<Pair<Long, Boolean>>()
        val poller = WakeablePoller(250) { testScheduler.currentTime }
        val job = start(poller, steps)
        runCurrent()
        job.cancel(); runCurrent()
        assertTrue(job.isCompleted)
        poller.wake(); advanceTimeBy(1_000); runCurrent()
        assertEquals(listOf(0L to true), steps)
    }
}
