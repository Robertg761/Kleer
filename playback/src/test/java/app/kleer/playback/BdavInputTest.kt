package app.kleer.playback

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.ExtractorInput
import java.io.EOFException
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class BdavInputTest {
    @Test fun positionMathsRoundTripsAndCollapsesHeaders() {
        for (logical in 0L..10 * 188L) assertEquals(logical, bdavLogical(bdavPhysical(logical)))
        var previous = -1L
        for (physical in 0L..10 * 192L) {
            val logical = bdavLogical(physical)
            assertTrue(logical >= previous)
            previous = logical
            val phase = physical % 192
            if (phase < 4) assertEquals((physical / 192) * 188, logical) // header bytes sit at the packet start
        }
        assertEquals(0L, bdavPhysical(0)); assertEquals(192L, bdavPhysical(188)); assertEquals(5L, bdavPhysical(1))
        for (tail in 0L until 192L) assertEquals(3 * 188 + maxOf(0, tail - 4), bdavLogical(3 * 192 + tail))
        assertEquals(C.LENGTH_UNSET.toLong(), bdavLogical(C.LENGTH_UNSET.toLong()))
        assertEquals(C.LENGTH_UNSET.toLong(), bdavPhysical(C.LENGTH_UNSET.toLong()))
    }

    @Test fun stripKeepsOnlyPayloadFromAnyStart() {
        val stream = Bdav.stream(4, Random(3))
        for (start in listOf(0, 1, 3, 4, 5, 191, 192, 196, 400)) {
            val target = ByteArray(1_000)
            val copied = stripBdavHeaders(stream.physical.copyOfRange(start, stream.physical.size), stream.physical.size - start, start.toLong(), target, 0)
            val from = bdavLogical(start.toLong()).toInt()
            assertEquals(stream.logical.size - from, copied)
            assertArrayEquals(stream.logical.copyOfRange(from, stream.logical.size), target.copyOf(copied))
        }
    }

    @Test fun randomOperationsMatchThePlainStream() {
        val random = Random(11)
        val stream = Bdav.stream(40, random)
        repeat(60) { round ->
            val input = BdavInput(Bdav.input(stream.physical, random = Random(round)))
            val model = Model(stream.logical)
            assertEquals(stream.logical.size.toLong(), input.length)
            repeat(80) { model.step(input, random) }
        }
    }

    @Test fun restartsMidPacketAndInsideHeadersContinueTheLogicalStream() {
        val stream = Bdav.stream(6, Random(5))
        for (start in listOf(0, 2, 4, 100, 191, 192, 193, 195, 196, 384, 1000, stream.physical.size - 1)) {
            val input = BdavInput(Bdav.input(stream.physical, start = start, random = Random(start)))
            val from = bdavLogical(start.toLong()).toInt()
            assertEquals(from.toLong(), input.position)
            assertEquals(from.toLong(), input.peekPosition)
            val rest = ByteArray(stream.logical.size - from)
            assertTrue(input.readFully(rest, 0, rest.size, true))
            assertArrayEquals(stream.logical.copyOfRange(from, stream.logical.size), rest)
            assertFalse(input.readFully(ByteArray(1), 0, 1, true))
            assertEquals(C.RESULT_END_OF_INPUT, input.read(ByteArray(4), 0, 4))
        }
    }

    @Test fun endOfInputFollowsTheExtractorInputContract() {
        val stream = Bdav.stream(3, Random(9))
        val input = BdavInput(Bdav.input(stream.physical))
        assertTrue(input.skipFully(500, true))
        assertThrows(EOFException::class.java) { input.readFully(ByteArray(100), 0, 100) } // 64 bytes left
        val peeking = BdavInput(Bdav.input(stream.physical))
        assertTrue(peeking.peekFully(ByteArray(564), 0, 564, true))
        assertFalse(peeking.peekFully(ByteArray(1), 0, 1, true))
        assertFalse(peeking.advancePeekPosition(1, true))
        peeking.resetPeekPosition()
        assertThrows(EOFException::class.java) { peeking.advancePeekPosition(565) }
        assertEquals(0L, peeking.position)
    }

    @Test fun aTruncatedTailIsNotPartOfTheLogicalStream() {
        val stream = Bdav.stream(3, Random(1))
        for (tail in listOf(0, 1, 3, 4, 5, 100)) {
            val physical = stream.physical.copyOf(2 * 192 + tail)
            val input = BdavInput(Bdav.input(physical))
            val expected = 2 * 188 + maxOf(0, tail - 4)
            assertEquals(expected.toLong(), input.length)
            val all = ByteArray(expected)
            assertTrue(input.readFully(all, 0, expected, true))
            assertArrayEquals(stream.logical.copyOf(expected), all)
            assertEquals(C.RESULT_END_OF_INPUT, input.read(ByteArray(8), 0, 8))
            assertEquals(C.RESULT_END_OF_INPUT, input.skip(8))
            assertEquals(C.RESULT_END_OF_INPUT, input.peek(ByteArray(8), 0, 8))
            assertFalse(input.skipFully(1, true))
        }
    }

    @Test fun unknownLengthAndRetryPositionsTranslate() {
        val stream = Bdav.stream(2, Random(2))
        val input = BdavInput(Bdav.input(stream.physical, length = C.LENGTH_UNSET.toLong()))
        assertEquals(C.LENGTH_UNSET.toLong(), input.length)
        val physical = Bdav.input(stream.physical)
        val retry = assertThrows(IllegalStateException::class.java) { BdavInput(physical).setRetryPosition(190, IllegalStateException("retry")) }
        assertEquals("retry", retry.message)
        assertEquals(198L, physical.position) // 190 = packet 1, payload byte 2
    }

    /** Reference: DefaultExtractorInput semantics over the plain 188-byte stream. */
    private class Model(private val data: ByteArray) {
        private var position = 0
        private var peek = 0

        fun step(input: ExtractorInput, random: Random) {
            val wanted = 1 + random.nextInt(if (random.nextInt(4) == 0) 2_000 else 300)
            // *Fully asks for at most what is left, or for more at the very end (false); partial EOFs are tested separately.
            fun fit(from: Int) = if (from == data.size) wanted else minOf(wanted, data.size - from)
            when (random.nextInt(9)) {
                0 -> {
                    val target = ByteArray(wanted)
                    val read = input.read(target, 0, wanted)
                    if (position == data.size) assertEquals(C.RESULT_END_OF_INPUT, read)
                    else { assertTrue(read in 1..wanted); assertArrayEquals(data.copyOfRange(position, position + read), target.copyOf(read)); consume(read) }
                }
                1 -> {
                    val length = fit(position); val target = ByteArray(length)
                    val ok = input.readFully(target, 0, length, true)
                    assertEquals(position < data.size, ok)
                    if (ok) { assertArrayEquals(data.copyOfRange(position, position + length), target); consume(length) }
                }
                2 -> {
                    val skipped = input.skip(wanted)
                    if (position == data.size) assertEquals(C.RESULT_END_OF_INPUT, skipped) else { assertTrue(skipped in 1..wanted); consume(skipped) }
                }
                3 -> {
                    val length = fit(position)
                    val ok = input.skipFully(length, true)
                    assertEquals(position < data.size, ok)
                    if (ok) consume(length)
                }
                4 -> {
                    val target = ByteArray(wanted)
                    val read = input.peek(target, 0, wanted)
                    if (peek == data.size) assertEquals(C.RESULT_END_OF_INPUT, read)
                    else { assertTrue(read in 1..wanted); assertArrayEquals(data.copyOfRange(peek, peek + read), target.copyOf(read)); peek += read }
                }
                5 -> {
                    val length = fit(peek); val target = ByteArray(length)
                    val ok = input.peekFully(target, 0, length, true)
                    assertEquals(peek < data.size, ok)
                    if (ok) { assertArrayEquals(data.copyOfRange(peek, peek + length), target); peek += length }
                }
                6 -> {
                    val length = fit(peek)
                    val ok = input.advancePeekPosition(length, true)
                    assertEquals(peek < data.size, ok)
                    if (ok) peek += length
                }
                7 -> { input.resetPeekPosition(); peek = position }
                else -> Unit
            }
            assertEquals(position.toLong(), input.position)
            assertEquals(peek.toLong(), input.peekPosition)
        }

        // DefaultExtractorInput drops the peek buffer's read-ahead position on every read or skip.
        private fun consume(count: Int) { position += count; peek = position }
    }
}

/** Synthetic BDAV material shared by the BDAV tests. */
internal object Bdav {
    class Stream(val physical: ByteArray, val logical: ByteArray)

    /** [packets] 192-byte packets: random 4-byte header, then a 188-byte TS packet with sync 0x47 and random payload. */
    fun stream(packets: Int, random: Random): Stream {
        val physical = ByteArray(packets * 192)
        val logical = ByteArray(packets * 188)
        for (i in 0 until packets) {
            val packet = ByteArray(188).also { random.nextBytes(it); it[0] = 0x47 }
            random.nextBytes(physical, i * 192, i * 192 + 4)
            packet.copyInto(physical, i * 192 + 4)
            packet.copyInto(logical, i * 188)
        }
        return Stream(physical, logical)
    }

    /** A DefaultExtractorInput opened at [start], as a load restarted there would be; reads return random short counts. */
    fun input(bytes: ByteArray, start: Int = 0, length: Long = bytes.size.toLong(), random: Random? = null): DefaultExtractorInput {
        var at = start
        val reader = DataReader { buffer, offset, max ->
            if (max == 0) return@DataReader 0
            if (at == bytes.size) return@DataReader C.RESULT_END_OF_INPUT
            val count = minOf(max, bytes.size - at, if (random == null) Int.MAX_VALUE else 1 + random.nextInt(700))
            bytes.copyInto(buffer, offset, at, at + count)
            at += count
            count
        }
        return DefaultExtractorInput(reader, start.toLong(), length)
    }
}
