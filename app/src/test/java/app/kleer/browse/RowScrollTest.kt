package app.kleer.browse

import org.junit.Assert.assertEquals
import org.junit.Test

class RowScrollTest {
    // A 1920 px row whose cards rest 188 px in (clear of the rail) and stop 68 px short of the right edge.
    private val scroll = RowScroll(lead = 188f, trail = 68f)

    @Test fun cardInsideTheGuttersStaysPut() {
        assertEquals(0f, scroll.calculateScrollDistance(188f, 544f, 1920f))
        assertEquals(0f, scroll.calculateScrollDistance(1308f, 544f, 1920f))
    }

    @Test fun cardBehindTheRailComesBackToTheGutter() {
        // Visible in the bare viewport, but under the rail: it must scroll until its edge is at the gutter.
        assertEquals(-188f, scroll.calculateScrollDistance(0f, 544f, 1920f))
        assertEquals(-732f, scroll.calculateScrollDistance(-544f, 544f, 1920f))
    }

    @Test fun cardPastTheRightGutterScrollsOnlyAsFarAsNeeded() {
        assertEquals(68f, scroll.calculateScrollDistance(1376f, 544f, 1920f))
        assertEquals(544f, scroll.calculateScrollDistance(1852f, 544f, 1920f))
    }

    @Test fun cardWiderThanTheGutteredRowIsLeftAlone() {
        assertEquals(0f, scroll.calculateScrollDistance(100f, 1800f, 1920f))
    }
}
