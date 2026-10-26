package app.kleer.imports

import org.junit.Assert.assertEquals
import org.junit.Test

class ImportElapsedTest {
    @Test fun elapsedIsACompactCounter() {
        assertEquals("0s", formatElapsed(-3))
        assertEquals("12s", formatElapsed(12))
        assertEquals("59s", formatElapsed(59))
        assertEquals("1m 05s", formatElapsed(65))
        assertEquals("12m 00s", formatElapsed(720))
    }
}
