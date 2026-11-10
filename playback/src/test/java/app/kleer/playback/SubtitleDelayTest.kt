package app.kleer.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class SubtitleDelayTest {
    private val rendererOffsetUs = 1_000_000_000_000L

    @Test fun positiveDelayRendersAnEarlierPositionSoCuesShowLater() {
        assertEquals(rendererOffsetUs + 9_000_000, delayedRenderPositionUs(rendererOffsetUs + 10_000_000, 1_000_000))
    }

    @Test fun negativeDelayRendersAhead() {
        assertEquals(rendererOffsetUs + 10_250_000, delayedRenderPositionUs(rendererOffsetUs + 10_000_000, -250_000))
    }

    @Test fun zeroDelayIsUntouchedAndTheResultNeverGoesNegative() {
        assertEquals(42L, delayedRenderPositionUs(42L, 0))
        assertEquals(0L, delayedRenderPositionUs(5L, MAX_SUBTITLE_DELAY_MS * 1_000))
    }
}
