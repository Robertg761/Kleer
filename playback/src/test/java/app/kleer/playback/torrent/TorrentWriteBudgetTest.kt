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

    @Test fun verifiedPiecesReleaseTheirCreditWithoutAFenceAndAreNeverChargedAgain() {
        val budget = TorrentWriteBudget(layout, 65_536)
        assertTrue(budget.reserve(setOf(0, 1, 2, 3)))
        assertFalse(budget.reserve(setOf(4)))
        assertEquals(2, budget.releaseVerified { it < 2 }) // pieces 0 and 1 passed their hash check
        assertTrue(budget.reserve(setOf(0, 1, 2, 3, 4, 5))) // verified pieces in the window are free
        assertFalse(budget.reserve(setOf(6)))
        assertTrue(budget.beginDrain())
        assertEquals(0, budget.releaseVerified { true }) // no refunds while a fence is pending
        assertTrue(budget.acknowledgeDrain())
    }
    @Test fun linearPlaybackNeverNeedsAFenceWhenPiecesComplete() {
        val budget = TorrentWriteBudget(layout, 65_536)
        val done = mutableSetOf<Int>()
        for (start in 0 until 96) {
            assertTrue("window at $start", budget.reserve((start..start + 3).toSet()))
            done += start
            budget.releaseVerified { it in done }
        }
    }

    // Background credit leaves reader windows half the budget, so it cannot bring their fence forward.
    @Test fun backgroundReservationsStopAtHalfTheBudgetAndChangeNothingWhenRefused() {
        val budget = TorrentWriteBudget(layout, 65_536)
        assertTrue(budget.reserveBackground(setOf(0, 1)))
        assertFalse(budget.reserveBackground(setOf(2)))
        assertTrue(budget.reserveBackground(setOf(0, 1))) // Already counted: free.
        assertTrue(budget.reserve(setOf(2, 3))) // Windows still have the other half.
        assertFalse(budget.reserve(setOf(4)))
        budget.releaseVerified { it == 0 || it == 1 }
        assertFalse("windows use the background share now", budget.reserveBackground(setOf(5)))
        budget.releaseVerified { it == 2 }
        assertTrue(budget.reserveBackground(setOf(5)))
        assertTrue(budget.beginDrain()); assertFalse(budget.reserveBackground(emptySet()))
    }

    // Read-ahead takes a quarter at most, nearest pieces first, and leaves windows three quarters.
    @Test fun readAheadStopsAtItsQuarterAndAtTheFirstPieceThatDoesNotFit() {
        val budget = TorrentWriteBudget(layout, 262_144) // 16 pieces; read-ahead may hold 4
        assertEquals(listOf(10, 11, 12, 13), budget.reserveReadAhead((10..20).toList()))
        assertFalse(budget.hasReadAheadRoom())
        assertEquals(emptyList<Int>(), budget.reserveReadAhead(listOf(14)))
        assertTrue("windows keep three quarters", budget.reserve((30..41).toSet()))
        assertFalse(budget.reserve(setOf(42)))
        val stale = TorrentWriteBudget(layout, 262_144)
        assertTrue(stale.reserve(setOf(0, 1, 2)))
        // One piece of room: 5 fits, 6 does not, and the already reserved 1 after it is not taken out of order.
        assertEquals(listOf(5), stale.reserveReadAhead(listOf(5, 6, 1)))
        assertTrue(stale.reserve(setOf(3)))
        assertEquals("stale window credit leaves read-ahead nothing", emptyList<Int>(), stale.reserveReadAhead(listOf(7)))
    }

    @Test fun verifiedAndAlreadyReservedPiecesCostNothingInReadAhead() {
        val budget = TorrentWriteBudget(layout, 262_144)
        assertTrue(budget.reserve(setOf(0, 1, 2, 3))) // A window fills the read-ahead quarter.
        assertFalse(budget.hasReadAheadRoom())
        assertEquals(listOf(2, 3), budget.reserveReadAhead(listOf(2, 3, 4)))
        assertEquals(4, budget.releaseVerified { it < 4 })
        assertTrue(budget.hasReadAheadRoom())
        assertEquals(listOf(0, 1, 4, 5, 6, 7), budget.reserveReadAhead(listOf(0, 1, 4, 5, 6, 7, 8)))
    }

    @Test fun readAheadIsEmptyWhileDrainingAndRefusalsChangeNothing() {
        val budget = TorrentWriteBudget(layout, 262_144)
        assertEquals(listOf(0, 1, 2, 3), budget.reserveReadAhead((0..9).toList()))
        assertTrue(budget.beginDrain())
        assertFalse(budget.hasReadAheadRoom())
        assertEquals(emptyList<Int>(), budget.reserveReadAhead(listOf(0, 20)))
        assertTrue(budget.acknowledgeDrain())
        assertEquals(listOf(20, 21, 22, 23), budget.reserveReadAhead((20..30).toList()))
        // Refused read-ahead never took credit: windows still get the other twelve pieces.
        assertTrue(budget.reserve((40..51).toSet()))
    }

    // Seeking windows, read-ahead prefixes and refunds against a model of every possible pending write.
    @Test fun readAheadPrefixesBesideSeekingWindowsNeverOutrunNativeWrites() {
        val limit = 16 * 16_384L
        val pieces = 1_000_000 // Room for verified pieces to keep growing without saturating the model.
        val budget = TorrentWriteBudget(TorrentLayout(16_384, 16_384L * pieces, emptyList()), limit)
        val random = kotlin.random.Random(42)
        val possibleWrites = mutableSetOf<Int>()
        val verified = mutableSetOf<Int>()
        var fences = 0
        var readAheadGrants = 0
        var refusals = 0
        repeat(10_000) { step ->
            if (step % 2 == 0) {
                val start = random.nextInt(pieces - 12)
                val window = (start until start + 1 + random.nextInt(12)).toSet()
                val fits = (possibleWrites + (window - verified)).size <= 16
                assertEquals(fits, budget.reserve(window))
                if (!fits) {
                    assertTrue(budget.beginDrain())
                    assertTrue(budget.reserveReadAhead(listOf(start)).isEmpty())
                    assertTrue(budget.acknowledgeDrain())
                    possibleWrites.clear(); fences++
                    assertTrue(budget.reserve(window))
                }
                possibleWrites += window - verified
            }
            // Fresh pieces, with pending or verified ones (free) mixed in.
            val pool = (possibleWrites + verified.take(64)).toList()
            val candidates = List(random.nextInt(12)) { if (pool.isNotEmpty() && random.nextInt(4) == 0) pool.random(random) else random.nextInt(pieces) }
            val granted = budget.reserveReadAhead(candidates)
            assertEquals("a prefix, in order", candidates.take(granted.size), granted)
            val added = granted.filter { it !in possibleWrites && it !in verified }.toSet()
            if (added.isNotEmpty()) assertTrue("read-ahead stays in its quarter", (possibleWrites + added).size <= 4)
            if (granted.size < candidates.size) {
                val next = candidates[granted.size]
                assertTrue("only a piece that does not fit stops the prefix",
                    next !in possibleWrites && next !in verified && (possibleWrites + added + next).size > 4)
                refusals++
            }
            possibleWrites += added
            readAheadGrants += added.size
            // Some pieces pass their hash check; the rest stay pending until a fence.
            val done = possibleWrites.filter { random.nextBoolean() }.toSet()
            budget.releaseVerified { it in done }
            possibleWrites -= done; verified += done
            assertTrue(possibleWrites.size * 16_384L <= limit)
        }
        assertTrue(fences > 0); assertTrue(readAheadGrants > 1_000); assertTrue(refusals > 100)
    }
}
