package app.kleer.playback

import org.junit.Assert.*
import org.junit.Test

class PlaybackPreferencesTest {
    @Test fun defaultsGiveNormalSpeedFitTenSecondProgressiveSeekingAndElapsedTotal() {
        val value = PlaybackPreferences()
        assertEquals(1f, value.options.speed, 0f)
        assertEquals(VideoFit.FIT, value.options.videoFit)
        assertEquals(10_000L, value.seekStepMs)
        assertTrue(value.progressiveSeeking)
        assertEquals(TimeDisplay.ELAPSED_TOTAL, value.timeDisplay)
    }

    @Test fun acceptsEachInitialMenuSpeed() {
        for (speed in listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)) {
            assertEquals(speed, PlaybackOptions(speed = speed).speed, 0f)
        }
    }

    @Test fun refusesNonfiniteAndNonpositiveSpeedsAtConstruction() {
        for (speed in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -1f, 0f, -Float.MIN_VALUE)) {
            assertThrows("speed=$speed", IllegalArgumentException::class.java) { PlaybackOptions(speed = speed) }
        }
    }

    @Test fun acceptsFinitePositiveExternalSpeedsAndCopy() {
        for (speed in listOf(Float.MIN_VALUE, 0.1f, 0.6f, 1.1f, 3f, 8f, 9f, Float.MAX_VALUE)) {
            assertEquals(speed, PlaybackOptions(speed = speed).speed, 0f)
            assertEquals(speed, PlaybackOptions().copy(speed = speed).speed, 0f)
        }
    }

    @Test fun acceptsEachInitialSeekStep() {
        for (step in listOf(5_000L, 10_000L, 20_000L, 30_000L, 60_000L)) {
            assertEquals(step, PlaybackPreferences(seekStepMs = step).seekStepMs)
        }
    }

    @Test fun refusesNonpositiveUnlistedAndOverflowSizedSeekSteps() {
        for (step in listOf(Long.MIN_VALUE, -1L, 0L, 1L, 15_000L, Long.MAX_VALUE)) {
            assertThrows("step=$step", IllegalArgumentException::class.java) { PlaybackPreferences(seekStepMs = step) }
        }
    }

    @Test fun copyCannotBypassSpeedOrStepValidation() {
        assertThrows(IllegalArgumentException::class.java) { PlaybackOptions().copy(speed = Float.NaN) }
        assertThrows(IllegalArgumentException::class.java) { PlaybackPreferences().copy(seekStepMs = -10_000) }
    }
}
