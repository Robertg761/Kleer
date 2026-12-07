package app.kleer.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** One way to write a length of time across the app (GitHub issue #20). */
class TimeWordsTest {
    @Test fun durationsReadAsHoursAndMinutesWithoutPadding() {
        assertEquals("45m", durationWords(45))
        assertEquals("1h", durationWords(60))
        assertEquals("2h 5m", durationWords(125))
        assertEquals("1m", durationWords(0))
    }
    @Test fun addonRuntimesAllComeOutInTheSameFormat() {
        assertEquals("2h 15m", formatRuntime("135 min"))
        assertEquals("2h 5m", formatRuntime("125 min"))
        assertEquals("2h 15m", formatRuntime("2h 15min"))
        assertEquals("2h 49m", formatRuntime("2h 49min"))
        assertEquals("45m", formatRuntime("45m"))
        assertEquals("1h", formatRuntime("1h"))
        assertEquals("Varies", formatRuntime("Varies"))
        assertNull(formatRuntime(" "))
    }
    @Test fun timeLeftUsesTheSameFormat() {
        assertEquals("1h 5m left", remainingLabel(10 * 60_000L, 75 * 60_000L))
        assertEquals("4m left", remainingLabel(6 * 60_000L, 10 * 60_000L))
        assertNull(remainingLabel(0, 10 * 60_000L))
        assertEquals("Resume from 12m", resumeFromLabel(12 * 60_000L + 5))
    }
    @Test fun secondsAreWrittenWithoutASpace() {
        assertEquals("10s", secondsWords(10))
        assertEquals("+10s", secondsWords(10, signed = true))
        assertEquals("−10s", secondsWords(-10, signed = true))
    }
}
