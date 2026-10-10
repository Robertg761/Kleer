package app.kleer.playback

import org.junit.Assert.*
import org.junit.Test

class PlaybackTimeTest {
    @Test fun relativeSeeksUseMediaMillisecondsAndClampAtBothEndpoints() {
        val cases = listOf(
            Triple(50_000L, 10_000L, 60_000L),
            Triple(50_000L, -10_000L, 40_000L),
            Triple(5_000L, -10_000L, 0L),
            Triple(95_000L, 10_000L, 100_000L),
            Triple(100_000L, 0L, 100_000L),
        )
        for ((position, delta, expected) in cases) assertEquals(expected, seekTarget(position, delta, 100_000L))
    }

    @Test fun saturatedRelativeAdditionCannotWrapAcrossTheMediaStartOrEnd() {
        assertEquals(Long.MAX_VALUE, seekTarget(Long.MAX_VALUE - 5, 10, null))
        assertEquals(100_000L, seekTarget(50_000, Long.MAX_VALUE, 100_000))
        assertEquals(0L, seekTarget(50_000, Long.MIN_VALUE, 100_000))
        assertEquals(0L, seekTarget(Long.MAX_VALUE, Long.MIN_VALUE, null))
        assertEquals(Long.MAX_VALUE - 1, seekTarget(Long.MAX_VALUE, -1, null))
    }

    @Test fun unavailableDurationDoesNotInventAnEndAndZeroDurationIsAnEndpoint() {
        assertEquals(60_000L, seekTarget(50_000, 10_000, null))
        assertEquals(60_000L, seekTarget(50_000, 10_000, -9223372036854775807L))
        assertEquals(0L, seekTarget(50_000, 10_000, 0))
    }

    @Test fun invalidNegativePositionIsNormalizedBeforeApplyingTheDelta() {
        assertEquals(5_000L, seekTarget(-50_000, 5_000, null))
        assertEquals(0L, seekTarget(Long.MIN_VALUE, -5_000, null))
        assertEquals(100_000L, seekTarget(150_000, 0, 100_000))
    }

    @Test fun durationFormattingUsesWholeSecondsAndConventionalClockGroups() {
        for ((ms, expected) in listOf(
            0L to "0:00", 999L to "0:00", 1_000L to "0:01", 59_999L to "0:59",
            60_000L to "1:00", 3_599_999L to "59:59", 3_600_000L to "1:00:00",
            36_661_000L to "10:11:01", 360_000_000L to "100:00:00",
            Long.MAX_VALUE to "2562047788015:12:55",
        )) assertEquals(expected, formatPlaybackTime(ms))
    }

    @Test fun unknownAndNegativeDurationsHaveAnExplicitPlaceholder() {
        assertEquals("--:--", formatPlaybackTime(null))
        assertEquals("--:--", formatPlaybackTime(-1))
        assertEquals("--:--", formatPlaybackTime(Long.MIN_VALUE))
    }

    @Test fun remainingTimeClampsOutOfRangePositionsAndKeepsUnknownDistinctFromZero() {
        assertEquals(75_000L, remainingTimeMs(25_000, 100_000))
        assertEquals(0L, remainingTimeMs(150_000, 100_000))
        assertEquals(100_000L, remainingTimeMs(-50_000, 100_000))
        assertEquals(0L, remainingTimeMs(0, 0))
        assertNull(remainingTimeMs(25_000, null))
        assertNull(remainingTimeMs(25_000, -1))
    }

    @Test fun finishEstimateUsesTheEffectiveSpeedAndInjectedWallClock() {
        val now = { 1_000_000L }
        assertEquals(1_040_000L, finishTimeEpochMs(20_000, 100_000, 2f, true, now))
        assertEquals(1_160_000L, finishTimeEpochMs(20_000, 100_000, 0.5f, true, now))
        // Engine feedback may differ from a selectable menu speed.
        assertEquals(1_100_000L, finishTimeEpochMs(20_000, 100_000, 0.8f, true, now))
    }

    @Test fun pausedAndUnknownDurationHaveNoMovingFinishEstimate() {
        val forbiddenClock = { throw AssertionError("No clock should be sampled without an estimate") }
        assertNull(finishTimeEpochMs(20_000, 100_000, 1f, false, forbiddenClock))
        assertNull(finishTimeEpochMs(20_000, null, 1f, true, forbiddenClock))
        assertNull(finishTimeEpochMs(20_000, -1, 1f, true, forbiddenClock))
    }

    @Test fun invalidEffectiveSpeedsDoNotProduceClockEstimates() {
        for (speed in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            assertNull(finishTimeEpochMs(0, 100_000, speed, true) { error("invalid speed") })
        }
    }

    @Test fun finishEstimateRoundsFractionalMillisecondsUpAndDoesNotOverflow() {
        assertEquals(1_001L, finishTimeEpochMs(0, 1, 2f, true) { 1_000L })
        assertEquals(Long.MAX_VALUE, finishTimeEpochMs(0, 100, 1f, true) { Long.MAX_VALUE - 50 })
        assertEquals(Long.MAX_VALUE, finishTimeEpochMs(0, Long.MAX_VALUE, 0.5f, true) { 0 })
        assertEquals(Long.MAX_VALUE, finishTimeEpochMs(0, 1, Float.MIN_VALUE, true) { 0L })
        assertEquals(9_007_199_254_740_993L, finishTimeEpochMs(0, 9_007_199_254_740_993L, 1f, true) { 0L })
        assertEquals(Long.MAX_VALUE - 1, finishTimeEpochMs(0, Long.MAX_VALUE, 0.5f, true) { Long.MIN_VALUE })
    }

    @Test fun finishEstimateAtOrBeyondEndIsNowAndNegativePositionCannotInflateRemainingTime() {
        assertEquals(1_000L, finishTimeEpochMs(200_000, 100_000, 1f, true) { 1_000L })
        assertEquals(101_000L, finishTimeEpochMs(Long.MIN_VALUE, 100_000, 1f, true) { 1_000L })
    }
}
