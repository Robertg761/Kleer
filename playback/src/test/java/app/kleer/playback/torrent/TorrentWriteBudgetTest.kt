package app.kleer.playback.torrent

import org.junit.Assert.*
import org.junit.Test

class TorrentWriteBudgetTest {
    private val layout = TorrentLayout(16_384, 1_638_407, emptyList())
    @Test fun obsoleteWindowsRetainEveryPieceReservationUntilDrainAcknowledgment() {
        val budget = TorrentWriteBudget(layout, 65_536)
        assertTrue(budget.reserve(setOf(0, 1)))
        assertTrue(budget.reserve(setOf(2, 3))) // Previous windows may still be writing.
        assertFalse(budget.reserve(setOf(4)))
        assertTrue(budget.reserve(emptySet())) // Removing deadlines must not refund old writes.
        assertFalse(budget.reserve(setOf(4)))
        assertTrue(budget.beginDrain())
        assertFalse(budget.reserve(setOf(4))) // Requesting pause is not its acknowledgment.
        assertTrue(budget.acknowledgeDrain())
        assertTrue(budget.reserve(setOf(4, 5, 6, 7)))
    }
    @Test fun staleAcknowledgmentCannotRefundNewEpochAndRepeatedPauseDoesNotCreateNewBarrier() {
        val budget = TorrentWriteBudget(layout, 16_384)
        assertTrue(budget.reserve(setOf(0)))
        assertFalse(budget.acknowledgeDrain())
        assertFalse(budget.reserve(setOf(1)))
        assertTrue(budget.beginDrain()); assertFalse(budget.beginDrain())
        assertTrue(budget.acknowledgeDrain()); assertTrue(budget.reserve(setOf(1)))
        assertFalse(budget.acknowledgeDrain()); assertFalse(budget.reserve(setOf(2)))
    }
    @Test fun sharedPiecesAreChargedOnceAndShortFinalPieceUsesActualSize() {
        val budget = TorrentWriteBudget(layout, 16_391)
        assertTrue(budget.reserve(setOf(0)))
        assertTrue(budget.reserve(setOf(0, 100))) // Piece100 is only seven bytes.
        assertFalse(budget.reserve(setOf(1)))
    }
    @Test fun tenThousandSeekTransitionsCannotOutrunNativeWrites() {
        val budget = TorrentWriteBudget(layout, 65_536)
        val possibleWrites = mutableSetOf<Int>()
        var fences = 0
        repeat(10_000) { seek ->
            val wanted = setOf(seek % 96, seek % 96 + 1)
            val union = possibleWrites + wanted
            val expectedFits = union.size <= 4
            assertEquals(expectedFits, budget.reserve(wanted))
            if (!expectedFits) {
                assertTrue(budget.beginDrain())
                repeat(5) { assertFalse(budget.reserve(setOf((seek + it) % 100))) }
                assertTrue(budget.acknowledgeDrain())
                possibleWrites.clear(); fences++
                assertTrue(budget.reserve(wanted))
            }
            possibleWrites += wanted
            assertTrue(possibleWrites.size * 16_384 <= 65_536)
        }
        assertTrue(fences > 1000)
    }
}
