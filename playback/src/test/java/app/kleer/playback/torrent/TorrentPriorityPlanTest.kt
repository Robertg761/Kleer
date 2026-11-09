package app.kleer.playback.torrent

import org.junit.Assert.*
import org.junit.Test

class TorrentPriorityPlanTest {
    // 100 pieces of 1 MiB; a 16 MiB budget leaves an 8 MiB background share.
    private val layout = TorrentLayout(1 shl 20, 100L shl 20, emptyList())
    private fun budget(limit: Long = 16L shl 20) = TorrentWriteBudget(layout, limit)

    @Test fun withoutBackgroundThePlanIsTheReaderWindowPlan() {
        val plan = planPriorities(listOf(10..13, 12..14), emptySet(), budget())
        assertFalse(plan.drain)
        assertTrue(plan.low.isEmpty())
        // 250 ms per piece of distance from the nearest window start.
        assertEquals(mapOf(10 to 0, 11 to 250, 12 to 0, 13 to 250, 14 to 500), plan.urgent)
    }

    @Test fun readerWindowsOverBudgetStillDrainAsBefore() {
        val plan = planPriorities(listOf(0..19), setOf(50), budget())
        assertTrue(plan.drain)
        assertTrue(plan.low.isEmpty())
        assertEquals((0..19).toSet(), plan.urgent.keys)
    }

    @Test fun backgroundPiecesWithRoomAreLowAndCarryNoDeadline() {
        val plan = planPriorities(listOf(0..1), setOf(40, 41), budget())
        assertFalse(plan.drain)
        assertEquals(setOf(40, 41), plan.low)
        assertEquals(setOf(0, 1), plan.urgent.keys)
    }

    // Background credit must never bring a fence (which disconnects every peer) forward.
    @Test fun backgroundBeyondItsShareIsDeferredNeverDrainedAndTheWindowIsUnaffected() {
        val shared = budget()
        val plan = planPriorities(listOf(0..3), (40..51).toSet(), shared)
        assertFalse(plan.drain)
        assertEquals((0..3).toSet(), plan.urgent.keys)
        // 4 MiB of window plus at most 4 MiB of background within the 8 MiB share, lowest pieces first.
        assertEquals((40..43).toSet(), plan.low)
        // The reader keeps half the budget: an 8 MiB window move still fits without a fence.
        assertFalse(planPriorities(listOf(4..11), (40..51).toSet(), shared).drain)
    }

    @Test fun deferredBackgroundIsGrantedOnceVerifiedPiecesRefundCredit() {
        val shared = budget()
        assertEquals((40..43).toSet(), planPriorities(listOf(0..3), (40..51).toSet(), shared).low)
        shared.releaseVerified { it in 0..3 || it in 40..43 }
        // Granted pieces stay granted; refunded credit admits the next deferred ones.
        assertEquals((40..51).toSet(), planPriorities(listOf(0..3), (40..51).toSet(), shared).low)
    }

    @Test fun aPieceBothAWindowAndABackgroundReadWantIsUrgentOnly() {
        val plan = planPriorities(listOf(5..6), setOf(6, 7), budget())
        assertEquals(setOf(5, 6), plan.urgent.keys)
        assertEquals(setOf(7), plan.low)
    }

    @Test fun verifiedPiecesCostNoCredit() {
        val shared = budget(4L shl 20)
        assertTrue(shared.reserve(setOf(60, 61, 62, 63)))
        shared.releaseVerified { true }
        // Without the refund the window would not fit; verified background pieces are free as well.
        val plan = planPriorities(listOf(60..63), setOf(60, 61, 62, 63), shared)
        assertFalse(plan.drain)
        val again = planPriorities(listOf(0..1), setOf(62, 63), shared)
        assertFalse(again.drain)
        assertEquals(setOf(62, 63), again.low)
    }

    @Test fun aDrainingBudgetGrantsNothing() {
        val shared = budget()
        shared.beginDrain()
        val plan = planPriorities(emptyList(), setOf(1), shared)
        assertTrue(plan.drain)
        assertTrue(plan.low.isEmpty())
        assertTrue(planPriorities(emptyList(), emptySet(), null).drain)
    }
}
