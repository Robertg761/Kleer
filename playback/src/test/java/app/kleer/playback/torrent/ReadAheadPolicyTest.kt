package app.kleer.playback.torrent

import org.junit.Assert.*
import org.junit.Test

class ReadAheadPolicyTest {
    private val mib = 1 shl 20
    // Reader 7 of a 1000-piece file in 1 MiB pieces: its window is the current piece plus 8 MiB.
    private fun plan(window: IntRange, origin: Int, rate: Long = mib.toLong(), last: Int = 999, pieceLength: Int = mib,
        spare: Long = Long.MAX_VALUE / 2, ranges: Map<Long, IntRange> = mapOf(7L to window), origins: Map<Long, Int> = mapOf(7L to origin)) =
        ReadAheadPolicy.plan(ranges, origins, last, pieceLength, rate, spare)

    @Test fun noRateNoReadAhead() {
        assertNull(plan(100..108, 0, rate = 0))
        assertNull(plan(100..108, 0, rate = -5))
        // 1 MiB/s for 120 s: 120 pieces right after the window.
        assertEquals(109..228, plan(100..108, 0))
    }

    // Header, Cues/moov/idx1 and fresh seek reads never trigger read-ahead.
    @Test fun freshReaderNotEligibleUntilFourMiBOrTwoPiecesOfLinearAdvance() {
        assertNull(plan(500..508, 500))
        assertNull(plan(503..511, 500))
        assertEquals(513..632, plan(504..512, 500))
        // 4 MiB pieces: one piece is 4 MiB but two pieces of advance are required.
        assertNull(plan(51..53, 50, pieceLength = 4 * mib, last = 249))
        assertEquals(55..84, plan(52..54, 50, pieceLength = 4 * mib, last = 249))
        assertNull("behind its origin is no advance", plan(40..48, 50))
    }

    @Test fun extentScalesWithRateAndClipsToSelectedFileEnd() {
        assertEquals(109..168, plan(100..108, 0, rate = mib / 2L))
        assertEquals(109..348, plan(100..108, 0, rate = 2L * mib))
        assertEquals(109..150, plan(100..108, 0, last = 150))
        assertNull("the window already reaches the file's end", plan(142..150, 0, last = 150))
        // Below 32 KiB/s the rate counts as 32 KiB/s: 3.75 MiB, three whole pieces.
        assertEquals(109..111, plan(100..108, 0, rate = 1_000))
    }

    @Test fun extentCappedAt256MiBAnd1024Pieces() {
        assertEquals(109..364, plan(100..108, 0, rate = 64L * mib))
        assertEquals(109..364, plan(100..108, 0, rate = Long.MAX_VALUE))
        // 16 KiB pieces: 256 MiB would be 16384 pieces.
        assertEquals(1513..2536, plan(1000..1512, 0, rate = 64L * mib, pieceLength = 16_384, last = 100_000))
        // 32 MiB pieces: 256 MiB is eight.
        assertEquals(13..20, plan(10..12, 0, rate = 64L * mib, pieceLength = 32 * mib, last = 99))
    }

    @Test fun newestReaderIsPrimary() {
        val ranges = mapOf(3L to 200..208, 9L to 600..608)
        // The newest reader just seeked: nothing, although the older one has advanced far.
        assertNull(plan(0..0, 0, ranges = ranges, origins = mapOf(3L to 0, 9L to 600)))
        assertEquals(609..728, plan(0..0, 0, ranges = ranges, origins = mapOf(3L to 0, 9L to 500)))
        assertNull("a reader without an origin is never trusted", plan(0..0, 0, ranges = ranges, origins = mapOf(3L to 0)))
        assertNull(plan(0..0, 0, ranges = emptyMap(), origins = emptyMap()))
    }

    // Half the free space above the storage floor, so read-ahead fades before low storage stops playback.
    @Test fun lowStorageShrinksTheExtentToNothing() {
        assertEquals(109..118, plan(100..108, 0, spare = 20L * mib))
        assertNull(plan(100..108, 0, spare = mib.toLong()))
        assertNull(plan(100..108, 0, spare = 0))
        assertNull(plan(100..108, 0, spare = -1))
    }

    @Test fun averageBytesPerSecondNeedsBothSizeAndDuration() {
        assertEquals(1_000_000L, ReadAheadPolicy.averageBytesPerSecond(7_200_000_000L, 7_200_000))
        assertEquals(0L, ReadAheadPolicy.averageBytesPerSecond(7_200_000_000L, Long.MIN_VALUE + 1)) // C.TIME_UNSET
        assertEquals(0L, ReadAheadPolicy.averageBytesPerSecond(0, 1_000))
        assertEquals(0L, ReadAheadPolicy.averageBytesPerSecond(1_000, 0))
        assertEquals(Long.MAX_VALUE, ReadAheadPolicy.averageBytesPerSecond(Long.MAX_VALUE, 1))
    }
}
