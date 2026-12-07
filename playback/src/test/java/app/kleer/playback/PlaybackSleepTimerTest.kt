package app.kleer.playback

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackSleepTimerTest {
    @Test fun expiresOnceAndClearsItsCountdown() = runTest {
        var paused = 0
        val timer = PlaybackSleepTimer(backgroundScope, { paused++ }, { testScheduler.currentTime })
        timer.schedule(2_000)
        assertEquals(2_000L, timer.remainingMs.value)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(1, paused); assertNull(timer.remainingMs.value)
        advanceTimeBy(10_000); assertEquals(1, paused)
    }
    @Test fun cancellationAndReplacementCannotFireAnOldTimer() = runTest {
        var paused = 0
        val timer = PlaybackSleepTimer(backgroundScope, { paused++ }, { testScheduler.currentTime })
        timer.schedule(2_000); advanceTimeBy(1_000)
        timer.schedule(5_000); advanceTimeBy(2_000); runCurrent()
        assertEquals(0, paused)
        timer.schedule(null); advanceTimeBy(10_000); runCurrent()
        assertEquals(0, paused); assertNull(timer.remainingMs.value)
    }
    @Test fun remembersWhichLengthWasChosenUntilItEndsOrIsCleared() = runTest {
        val timer = PlaybackSleepTimer(backgroundScope, {}, { testScheduler.currentTime })
        assertNull(timer.chosenMs.value)
        timer.schedule(30 * 60_000L); advanceTimeBy(60_000); runCurrent()
        assertEquals(30 * 60_000L, timer.chosenMs.value)
        timer.schedule(null)
        assertNull(timer.chosenMs.value)
        timer.schedule(2_000); advanceTimeBy(2_000); runCurrent()
        assertNull("an ended timer has no active choice", timer.chosenMs.value)
    }
}
