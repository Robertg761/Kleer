package app.kleer.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** Settings > Skip step reads like a person would say it (issue #31). */
class SkipStepLabelTest {
    @Test fun wholeMinutesReadAsMinutes() {
        assertEquals("5 seconds", skipStepLabel(5_000))
        assertEquals("30 seconds", skipStepLabel(30_000))
        assertEquals("1 minute", skipStepLabel(60_000))
        assertEquals("2 minutes", skipStepLabel(120_000))
        assertEquals("90 seconds", skipStepLabel(90_000))
        assertEquals("1 second", skipStepLabel(1_000))
    }
}
