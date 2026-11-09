package app.kleer.playback.torrent

import org.junit.Assert.*
import org.junit.Test

class TorrentGrantsTest {
    private enum class P { TOP, LOW, IGNORE }

    /** Native piece priorities, and a swarm that only ever completes pieces libtorrent is allowed to download. */
    private class FakeNative : TorrentGrants.Native {
        val priority = HashMap<Int, P>()
        val have = HashSet<Int>()
        var throwAfter = Int.MAX_VALUE
        private fun call(piece: Int, value: P) { if (throwAfter-- <= 0) error("native"); priority[piece] = value }
        override fun urgent(piece: Int, deadlineMs: Int) = call(piece, P.TOP)
        override fun low(piece: Int) = call(piece, P.LOW)
        override fun ignore(piece: Int) = call(piece, P.IGNORE)
        fun granted(piece: Int) = priority[piece] == P.TOP || priority[piece] == P.LOW
        fun download(pieces: Iterable<Int> = priority.keys.toList()) { pieces.filterTo(have, ::granted) }
    }

    /** LibtorrentBackend's calls, in its order: applyPriorities, the tick, and a fence acknowledged at once. */
    private class Harness(val layout: TorrentLayout, limit: Long) {
        val native = FakeNative()
        val grants = TorrentGrants(native)
        var budget = TorrentWriteBudget(layout, limit)
        val windows = HashMap<Long, IntRange>()
        var background = emptySet<Int>()
        var range: IntRange? = null
        var fences = 0
        val verified = { piece: Int -> piece in native.have }

        fun apply(refreshUrgent: Boolean = true) {
            grants.release(windows.values, background)
            val plan = planPriorities(windows.values, background, budget)
            if (plan.drain) { if (refreshUrgent) fence(); return }
            grants.grant(plan, refreshUrgent)
        }
        fun fence() {
            assertTrue(budget.beginDrain())
            grants.drain()
            assertTrue(budget.acknowledgeDrain())
            fences++
            apply()
        }
        fun tick(starved: Boolean = false) {
            grants.refund(budget, verified)
            if (grants.deferred(background)) apply(refreshUrgent = false)
            grants.pollReadAhead(range, windows.values, grants.deferred(background), budget, verified, starved)
        }
        fun assertConsistent() {
            val sets = listOf(grants.urgent, grants.background, grants.spare, grants.revoked)
            for (i in sets.indices) for (j in i + 1 until sets.size) assertTrue("sets $i and $j are disjoint", (sets[i] intersect sets[j]).isEmpty())
            grants.urgent.forEach { assertEquals("urgent $it", P.TOP, native.priority[it]) }
            (grants.background + grants.spare).forEach { assertEquals("low $it", P.LOW, native.priority[it]) }
            grants.revoked.forEach { assertEquals("revoked $it", P.IGNORE, native.priority[it]) }
            // No write is ever unaccounted: whatever libtorrent may still download is tracked and reserved.
            for (piece in native.priority.keys) if (native.granted(piece) && piece !in native.have) {
                assertTrue("tracked $piece", piece in grants.all)
                assertTrue("reserved $piece", budget.isReserved(piece))
            }
        }
    }

    private val mib = 1 shl 20
    // 16 MiB pieces of a large remux: the 64 MiB budget holds four, read-ahead's quarter one, background's half two.
    private fun remux() = Harness(TorrentLayout(16 * mib, 1000L * 16 * mib, emptyList()), TorrentSession.MAX_WINDOW_BYTES)

    @Test fun aCancelledBackgroundReadFinishesItsPiecesAndItsCreditReturnsWithoutAFence() {
        val h = remux()
        h.windows[1] = 0..0; h.apply(); h.native.download(listOf(0)); h.tick()
        h.background = setOf(500, 900); h.apply(refreshUrgent = false) // A subtitle file and the video's tail for its hash.
        assertEquals(setOf(500, 900), h.grants.background)
        // Both reads time out or the user picks other subtitles: the pieces keep LOW, without a deadline.
        h.background = emptySet(); h.apply(refreshUrgent = false)
        assertEquals(setOf(500, 900), h.grants.spare)
        assertEquals(P.LOW, h.native.priority[500]); assertEquals(P.LOW, h.native.priority[900])
        h.assertConsistent()
        assertFalse(h.budget.hasReadAheadRoom())
        h.background = setOf(700); h.apply(refreshUrgent = false)
        assertTrue("the background half is still held", h.grants.deferred(h.background))
        h.native.download(); h.tick()
        // Verified, so refunded: the next subtitle read is granted, without acknowledgeDrain.
        assertEquals(setOf(700), h.grants.background)
        assertTrue(h.grants.spare.isEmpty())
        h.native.download(); h.background = emptySet(); h.apply(refreshUrgent = false); h.tick()
        assertTrue(h.budget.hasReadAheadRoom())
        assertTrue(h.budget.reserveBackground(setOf(800, 801)))
        assertEquals(0, h.fences)
        h.assertConsistent()
    }

    @Test fun readAheadASeekLeavesBehindFinishesAndReadAheadResumesWithoutAFence() {
        val h = remux()
        h.windows[1] = 10..10; h.apply(); h.native.download(listOf(10)); h.tick()
        h.range = 11..30; h.tick()
        assertEquals("one 16 MiB piece fills the quarter", setOf(11), h.grants.spare)
        // Seek: the reader stops (the range first, then its window) and a new one starts far ahead.
        h.range = null; h.windows.remove(1); h.apply()
        h.windows[2] = 400..400; h.apply()
        assertEquals("not ignored: it finishes", P.LOW, h.native.priority[11])
        h.assertConsistent()
        h.native.download(); h.tick()
        assertTrue(h.grants.spare.isEmpty())
        assertTrue("its credit came back", h.budget.hasReadAheadRoom())
        h.windows[2] = 401..401; h.apply(); h.native.download(listOf(401))
        h.range = 402..420; h.tick()
        assertEquals(setOf(402), h.grants.spare)
        assertEquals(0, h.fences)
        h.assertConsistent()
    }

    @Test fun aSmallerRangeOrAWindowClaimsSpareReadAheadAtNoCost() {
        val h = Harness(TorrentLayout(mib, 100L * mib, emptyList()), 16L * mib) // Read-ahead may hold four pieces.
        h.windows[1] = 0..3; h.apply(); h.native.download(0..3); h.tick()
        h.range = 4..20; h.tick()
        assertEquals(setOf(4, 5, 6, 7), h.grants.spare)
        h.range = 4..5; h.tick() // Less free space: the rest still finishes.
        assertEquals(setOf(4, 5, 6, 7), h.grants.spare)
        h.windows[1] = 1..5; h.apply()
        assertEquals((1..5).toSet(), h.grants.urgent)
        assertEquals(setOf(6, 7), h.grants.spare)
        assertEquals(P.TOP, h.native.priority[4])
        h.background = setOf(6, 50); h.apply(refreshUrgent = false)
        assertEquals("already reserved, so free", setOf(6, 50), h.grants.background)
        assertEquals(setOf(7), h.grants.spare)
        h.assertConsistent()
    }

    // The old starvation path ignored and forgot read-ahead: a full quarter could then never be granted again.
    @Test fun starvationRevokesSpareGrantsAndGivesThemBackOnceWindowsVerify() {
        val h = Harness(TorrentLayout(mib, 100L * mib, emptyList()), 16L * mib)
        h.windows[1] = 0..3; h.apply(); h.native.download(0..3); h.tick()
        h.range = 4..20; h.tick()
        h.background = setOf(60); h.apply(refreshUrgent = false)
        h.background = emptySet(); h.apply(refreshUrgent = false)
        assertEquals(setOf(4, 5, 6, 7, 60), h.grants.spare)
        h.windows[1] = 1..4; h.apply()
        h.tick(starved = true)
        assertEquals(setOf(5, 6, 7, 60), h.grants.revoked)
        assertTrue(h.grants.spare.isEmpty())
        h.assertConsistent()
        h.native.download(); assertFalse("ignored pieces download nothing", 5 in h.native.have)
        h.tick(starved = true) // Revoked once; nothing is sent again.
        h.tick() // Window piece 4 is verified, so the windows are: granted again at no cost.
        assertEquals(setOf(5, 6, 7, 60), h.grants.spare)
        h.assertConsistent()
        h.native.download(); h.tick()
        assertTrue(h.grants.revoked.isEmpty())
        assertEquals("their credit came back: read-ahead continues", setOf(8, 9, 10, 11), h.grants.spare)
        assertEquals(0, h.fences)
    }

    @Test fun revokedPiecesWaitForUnverifiedWindowsAndAWindowCanClaimThem() {
        val h = Harness(TorrentLayout(mib, 100L * mib, emptyList()), 16L * mib)
        h.windows[1] = 0..3; h.apply(); h.native.download(0..3); h.tick()
        h.range = 4..20; h.tick()
        h.windows[1] = 2..5; h.apply(); h.tick(starved = true)
        assertEquals(setOf(6, 7), h.grants.revoked)
        h.tick() // Not starved, but window pieces 4 and 5 are not verified yet.
        assertEquals(setOf(6, 7), h.grants.revoked)
        h.windows[1] = 4..7; h.apply()
        assertEquals((4..7).toSet(), h.grants.urgent)
        assertTrue(h.grants.revoked.isEmpty())
        assertEquals(P.TOP, h.native.priority[7])
        h.assertConsistent()
    }

    @Test fun aFenceIgnoresAndForgetsSpareAndRevokedPieces() {
        val h = Harness(TorrentLayout(mib, 100L * mib, emptyList()), 16L * mib)
        h.windows[1] = 0..3; h.apply(); h.native.download(0..3); h.tick()
        h.range = 4..20; h.tick(); h.tick(starved = true)
        h.background = setOf(60); h.apply(refreshUrgent = false); h.background = emptySet(); h.apply(refreshUrgent = false)
        assertEquals(setOf(60), h.grants.spare); assertEquals((4..7).toSet(), h.grants.revoked)
        h.fence()
        assertTrue(h.grants.spare.isEmpty() && h.grants.revoked.isEmpty())
        (4..7).forEach { assertEquals(P.IGNORE, h.native.priority[it]) }
        assertEquals(P.IGNORE, h.native.priority[60])
        h.assertConsistent()
    }

    @Test fun aFormerWindowPieceABackgroundReadWantsLosesItsDeadlineAndOneNobodyWantsIsIgnored() {
        val h = Harness(TorrentLayout(mib, 100L * mib, emptyList()), 16L * mib)
        h.background = setOf(3); h.windows[1] = 0..3; h.apply()
        assertEquals((0..3).toSet(), h.grants.urgent); assertTrue(h.grants.background.isEmpty())
        h.windows[1] = 10..11; h.apply()
        assertEquals(setOf(3), h.grants.background); assertEquals(P.LOW, h.native.priority[3])
        assertEquals("a window abandoned unverified keeps its credit until a fence", P.IGNORE, h.native.priority[0])
        assertTrue(h.budget.isReserved(0))
        h.assertConsistent()
    }

    @Test fun aThrowingNativeCallNeverLeavesAnUntrackedGrant() {
        for (failAt in 0..12) {
            val h = Harness(TorrentLayout(mib, 100L * mib, emptyList()), 16L * mib)
            h.windows[1] = 0..3; h.apply(); h.native.download(0..1); h.tick()
            h.background = setOf(50, 51); h.apply(refreshUrgent = false)
            h.native.throwAfter = failAt
            runCatching {
                h.windows[1] = 20..22; h.apply()
                h.background = setOf(51); h.apply(refreshUrgent = false)
                h.native.download(0..3); h.range = 23..40; h.tick(); h.tick(starved = true); h.tick()
                h.fence()
            }
            h.native.throwAfter = Int.MAX_VALUE
            for (piece in h.native.priority.keys) if (h.native.granted(piece) && piece !in h.native.have) {
                assertTrue("fail at $failAt: $piece tracked", piece in h.grants.all)
                assertTrue("fail at $failAt: $piece reserved", h.budget.isReserved(piece))
            }
        }
    }

    // Seeks, background reads, ranges, starvation and fences in any order, against the sets' contract.
    @Test fun randomScheduleKeepsSetsDisjointWritesAccountedAndStrandsOnlyAbandonedWindows() {
        var fences = 0; var spare = 0; var revoked = 0
        repeat(40) { seed ->
            val random = kotlin.random.Random(seed)
            val h = Harness(TorrentLayout(mib, 64L * mib, emptyList()), 16L * mib)
            var everUrgent = HashSet<Int>()
            fun window() = random.nextInt(60).let { it..it + random.nextInt(4) }
            repeat(400) {
                val before = h.fences
                when (random.nextInt(7)) {
                    0, 1 -> { h.windows[random.nextLong(1, 3)] = window(); h.apply() }
                    2 -> { val reader = random.nextLong(1, 3); h.range = null; h.windows.remove(reader); h.apply() }
                    3 -> { h.background = List(random.nextInt(4)) { random.nextInt(64) }.toSet(); h.apply(refreshUrgent = false) }
                    4 -> h.range = h.windows.values.maxByOrNull { it.last }?.let { (it.last + 1)..minOf(63, it.last + 1 + random.nextInt(12)) }
                    5 -> { h.native.download(h.native.priority.keys.filter { random.nextInt(3) == 0 }); h.tick(starved = random.nextInt(4) == 0) }
                    6 -> if (random.nextInt(8) == 0) h.fence()
                }
                if (h.fences != before) everUrgent = HashSet() // The fence refunded every earlier window.
                everUrgent += h.grants.urgent
                if (h.grants.spare.isNotEmpty()) spare++
                if (h.grants.revoked.isNotEmpty()) revoked++
                h.assertConsistent()
            }
            // Nothing wanted any more: everything granted finishes and is refunded.
            h.windows.clear(); h.background = emptySet(); h.range = null; h.apply()
            repeat(3) { h.native.download(); h.tick() }
            assertTrue(h.grants.all.isEmpty())
            for (piece in 0 until 64) if (h.budget.isReserved(piece)) {
                assertTrue("seed $seed: only an abandoned window strands $piece", piece in everUrgent && !h.native.granted(piece))
            }
            fences += h.fences
        }
        assertTrue("$fences $spare $revoked", fences > 20 && spare > 1000 && revoked > 100)
    }
}
