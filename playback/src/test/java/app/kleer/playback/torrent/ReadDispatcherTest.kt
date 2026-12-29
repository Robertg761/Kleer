package app.kleer.playback.torrent

import org.junit.Assert.*
import org.junit.Test

class ReadDispatcherTest {
    private var now = 0L
    private val all: (Int) -> Boolean = { true }
    private fun dispatcher() = ReadDispatcher({ now }, reissueAfterMs = 15_000, maxReissues = 2)

    @Test fun onlyTheLiveTicketCanHandOffItsEvictedBuffer() {
        val reads = dispatcher()
        val cancelled = ByteArray(8)
        val next = ByteArray(8)
        reads.enqueue(1, 5, destination = cancelled)
        assertEquals(5, reads.next(all))
        reads.cancel(1)
        reads.enqueue(2, 5, destination = next)
        assertNull(reads.complete(5)) // Late callback for the cancelled read.
        assertEquals(5, reads.next(all))
        assertNull(reads.complete(7))
        now += 16_000
        assertEquals(5, reads.overdue(all))
        val request = requireNotNull(reads.complete(5))
        assertEquals(2L, request.ticket)
        assertSame(next, request.destination)
        assertNull(reads.complete(5))
    }

    @Test fun backgroundAndReplacementReadsNeverInheritAQueuedBuffer() {
        val reads = dispatcher()
        reads.enqueue(1, 9, background = true)
        reads.enqueue(2, 9, destination = ByteArray(4))
        reads.cancel(2)
        assertEquals(9, reads.next(all))
        assertNull(requireNotNull(reads.complete(9)).destination)
        reads.enqueue(3, 9, destination = ByteArray(4))
        reads.next(all)
        reads.clear()
        assertNull(reads.complete(9))
        reads.enqueue(4, 9)
        reads.next(all)
        assertNull(requireNotNull(reads.complete(9)).destination)
    }

    // Two flights would hold two native piece buffers; a completion must free the slot at once.
    @Test fun oneFlightAtATimeAndNextReadIssuedImmediatelyOnCompletion() {
        val reads = dispatcher()
        reads.enqueue(1, 5); reads.enqueue(2, 6)
        assertEquals(5, reads.next(all))
        assertNull(reads.next(all))
        assertEquals(1L, reads.complete(5)?.ticket)
        assertEquals(6, reads.next(all))
        assertEquals(2L, reads.complete(6)?.ticket)
        assertNull(reads.next(all)); assertFalse(reads.waiting)
    }

    // read_piece on a piece libtorrent does not have fails the whole torrent.
    @Test fun unavailablePieceIsNotIssuedUntilHave() {
        val reads = dispatcher()
        val have = mutableSetOf<Int>()
        reads.enqueue(1, 5)
        assertNull(reads.next { it in have }); assertTrue(reads.isQueued(5)); assertTrue(reads.waiting)
        have += 5
        assertEquals(5, reads.next { it in have }); assertFalse(reads.isQueued(5))
    }

    // An available later piece is not held behind an unavailable earlier one.
    @Test fun fifoOrderAcrossIndicesSkipsUnavailablePieces() {
        val reads = dispatcher()
        reads.enqueue(1, 9); reads.enqueue(2, 3); reads.enqueue(3, 7)
        assertEquals(3, reads.next { it != 9 }); assertEquals(2L, reads.complete(3)?.ticket)
        assertEquals(9, reads.next(all)); assertEquals(1L, reads.complete(9)?.ticket)
        assertEquals(7, reads.next(all)); assertEquals(3L, reads.complete(7)?.ticket)
    }

    @Test fun ticketsForTheSameIndexAreServedInOrder() {
        val reads = dispatcher()
        reads.enqueue(1, 4); reads.enqueue(2, 4)
        assertEquals(4, reads.next(all)); assertEquals(1L, reads.complete(4)?.ticket)
        assertTrue(reads.isQueued(4))
        assertEquals(4, reads.next(all)); assertEquals(2L, reads.complete(4)?.ticket)
        assertFalse(reads.isQueued(4))
    }

    // ReadPieceAlert names only a piece: an old alert must never fill a newer reader's ticket.
    @Test fun cancelledFlightTombstoneBlocksSameIndexAndNeverDeliversToNewTicket() {
        val reads = dispatcher()
        reads.enqueue(1, 5)
        assertEquals(5, reads.next(all))
        reads.cancel(1)
        reads.enqueue(2, 5)
        assertNull(reads.next(all))
        assertNull(reads.complete(5))
        assertEquals(5, reads.next(all))
        assertEquals(2L, reads.complete(5)?.ticket)
    }

    @Test fun strayAlertForAnotherIndexLeavesTheFlightAlone() {
        val reads = dispatcher()
        reads.enqueue(1, 5); assertEquals(5, reads.next(all))
        assertNull(reads.complete(6))
        assertEquals(1L, reads.complete(5)?.ticket)
        assertNull(reads.complete(5))
    }

    @Test fun cancelRemovesQueuedTicketAndEmptyIndex() {
        val reads = dispatcher()
        reads.enqueue(1, 5); reads.enqueue(2, 5); reads.enqueue(3, 6)
        reads.cancel(1)
        assertTrue(reads.isQueued(5))
        reads.cancel(2)
        assertFalse(reads.isQueued(5))
        reads.cancel(99)
        assertEquals(6, reads.next(all)); assertEquals(3L, reads.complete(6)?.ticket)
        assertFalse(reads.waiting)
    }

    @Test fun clearDropsQueuedAndFlights() {
        val reads = dispatcher()
        reads.enqueue(1, 5); reads.enqueue(2, 6)
        assertEquals(5, reads.next(all))
        reads.clear()
        assertFalse(reads.waiting); assertFalse(reads.isQueued(6))
        assertNull(reads.complete(5))
        assertNull(reads.next(all))
    }

    // A dropped ReadPieceAlert would otherwise hold the only read slot forever.
    @Test fun overdueReissuesOnlyLiveFlightsAndAtMostTwice() {
        val reads = dispatcher()
        reads.enqueue(1, 5); assertEquals(5, reads.next(all))
        now = 14_999; assertNull(reads.overdue(all))
        now = 15_000; assertEquals(5, reads.overdue(all))
        assertNull(reads.overdue(all)) // The reissue restarts the clock.
        now = 30_000; assertEquals(5, reads.overdue(all))
        now = 90_000; assertNull(reads.overdue(all))
        assertEquals(1L, reads.complete(5)?.ticket)
        assertNull(reads.overdue(all))
        // A new flight gets its own reissue budget.
        reads.enqueue(2, 7); assertEquals(7, reads.next(all))
        now = 105_000; assertEquals(7, reads.overdue(all))
    }

    @Test fun overdueNeverReissuesAnUnavailablePiece() {
        val reads = dispatcher()
        reads.enqueue(1, 5); assertEquals(5, reads.next(all))
        now = 20_000
        assertNull(reads.overdue { false })
        assertEquals(5, reads.overdue(all))
    }

    // Nobody waits on an idle tombstone; one that blocks queued reads must clear like a live flight.
    @Test fun overdueTombstoneIsReissuedOnlyWhileItBlocksQueuedReads() {
        val reads = dispatcher()
        reads.enqueue(1, 5); assertEquals(5, reads.next(all)); reads.cancel(1)
        now = 20_000
        assertNull(reads.overdue(all))
        reads.enqueue(2, 8)
        assertEquals(5, reads.overdue(all))
        assertNull(reads.complete(5)) // Still never delivered.
        assertEquals(8, reads.next(all)); assertEquals(2L, reads.complete(8)?.ticket)
    }

    // A subtitle or hash read must never delay a playback read that could be issued now.
    @Test fun playbackReadsAreIssuedBeforeBackgroundReads() {
        val reads = dispatcher()
        reads.enqueue(1, 5, background = true); reads.enqueue(2, 9); reads.enqueue(3, 6, background = true)
        assertEquals(9, reads.next(all)); assertEquals(2L, reads.complete(9)?.ticket)
        assertEquals(5, reads.next(all)); assertEquals(1L, reads.complete(5)?.ticket)
        assertEquals(6, reads.next(all)); assertEquals(3L, reads.complete(6)?.ticket)
    }

    @Test fun backgroundReadRunsWhenNoPlaybackPieceIsAvailable() {
        val reads = dispatcher()
        reads.enqueue(1, 9); reads.enqueue(2, 5, background = true)
        assertEquals(5, reads.next { it != 9 })
        assertNull(reads.next(all)) // Still one flight at a time.
        assertEquals(2L, reads.complete(5)?.ticket)
        assertEquals(9, reads.next(all))
    }

    @Test fun playbackTicketForASharedIndexIsServedFirst() {
        val reads = dispatcher()
        reads.enqueue(1, 4, background = true); reads.enqueue(2, 4)
        assertEquals(4, reads.next(all)); assertEquals(2L, reads.complete(4)?.ticket)
        assertEquals(4, reads.next(all)); assertEquals(1L, reads.complete(4)?.ticket)
    }

    // Stall detection: a slow background read is not playback waiting on the swarm.
    @Test fun backgroundTicketsAndFlightsAreNotWaiting() {
        val reads = dispatcher()
        reads.enqueue(1, 5, background = true)
        assertFalse(reads.waiting); assertTrue(reads.isQueued(5))
        assertEquals(5, reads.next(all)); assertFalse(reads.waiting)
        reads.enqueue(2, 6); assertTrue(reads.waiting)
        reads.cancel(2); assertFalse(reads.waiting)
        assertEquals(1L, reads.complete(5)?.ticket)
        reads.enqueue(3, 7); assertEquals(7, reads.next(all)); assertTrue(reads.waiting)
        reads.cancel(3); assertTrue("a playback tombstone still holds the slot", reads.waiting)
    }

    @Test fun cancelledBackgroundFlightIsATombstoneToo() {
        val reads = dispatcher()
        reads.enqueue(1, 5, background = true); assertEquals(5, reads.next(all))
        reads.cancel(1)
        reads.enqueue(2, 5)
        assertNull(reads.next(all))
        assertNull(reads.complete(5))
        assertEquals(5, reads.next(all)); assertEquals(2L, reads.complete(5)?.ticket)
    }

    // Read-ahead yields only while playback waits for a piece the swarm has not delivered.
    @Test fun starvedOnlyWhilePlaybackWaitsForAMissingPiece() {
        val reads = dispatcher()
        val have = mutableSetOf<Int>()
        val verified = { piece: Int -> piece in have }
        assertFalse(reads.starved(verified))
        reads.enqueue(1, 5, background = true)
        assertFalse("a background read never starves playback", reads.starved(verified))
        reads.enqueue(2, 6)
        assertTrue(reads.starved(verified))
        have += 6
        assertFalse("verified and about to be read", reads.starved(verified))
        assertEquals(6, reads.next(verified))
        assertFalse("a read in flight is not starved", reads.starved(verified))
        reads.enqueue(3, 7); assertTrue(reads.starved(verified))
        reads.cancel(3); assertFalse(reads.starved(verified))
        reads.enqueue(4, 5); assertTrue("a playback ticket on a background piece", reads.starved(verified))
    }
}
