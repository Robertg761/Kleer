package app.kleer.playback.torrent

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.coroutines.resume

@OptIn(ExperimentalCoroutinesApi::class)
class PieceReaderTest {
    private class BytesSource(private val pieces: Map<Int, ByteArray>) : VerifiedPieceSource {
        val reads = mutableListOf<Pair<Long, Int>>()
        val priorities = mutableMapOf<Long, IntRange>()
        val calls = mutableListOf<Triple<Long, Int, Int>>()
        val cancelled = mutableListOf<Long>()
        override suspend fun readVerifiedPiece(readerId: Long, index: Int): ByteArray {
            reads += readerId to index
            return pieces[index] ?: awaitCancellation()
        }
        override fun prioritize(readerId: Long, firstPiece: Int, lastPiece: Int) {
            calls += Triple(readerId, firstPiece, lastPiece); priorities[readerId] = firstPiece..lastPiece
        }
        override fun cancelReader(readerId: Long) { priorities.remove(readerId); cancelled += readerId }
    }
    private fun layout(piece: Int = 4, total: Long = 10, offset: Long = 2, size: Long = 7) =
        TorrentLayout(piece, total, listOf(TorrentFile(0, "film.mkv", offset, size)))
    private fun reader(layout: TorrentLayout, source: VerifiedPieceSource) = PieceReader(layout, layout.files.single(), source)

    @Test fun cachedBlockingReadsKeepPieceAndFileBoundsWithoutRunningTheEventLoop() = runBlocking {
        val source = BytesSource(mapOf(0 to byteArrayOf(10,11,12,13), 1 to byteArrayOf(14,15,16,17), 2 to byteArrayOf(18,19)))
        val reader = reader(layout(), source)
        val output = ByteArray(9) { 99 }
        reader.seek(0)
        repeat(3) { reader.readBlocking(output, 0, output.size) }
        val oldId = source.calls.first().first
        reader.seek(1)
        output.fill(99)

        // A nested runBlocking would drain this task before returning the cached bytes.
        val queued = launch { }
        assertThrows(IllegalArgumentException::class.java) { reader.readBlocking(output, 2, 8) }
        assertEquals(0, reader.readBlocking(output, 1, 0))
        assertEquals(1, reader.readBlocking(output, 1, 8))
        assertEquals(4, reader.readBlocking(output, 2, 7))
        assertEquals(1, reader.readBlocking(output, 6, 3))
        assertEquals(-1, reader.readBlocking(output, 7, 2))
        assertFalse(queued.isCompleted)
        assertArrayEquals(byteArrayOf(99,13,14,15,16,17,18,99,99), output)
        assertEquals(listOf(0,1,2), source.reads.map { it.second })
        val id = source.calls.last().first
        assertNotEquals(oldId, id)
        assertEquals(listOf(Triple(id,0,2), Triple(id,1,2), Triple(id,2,2)), source.calls.takeLast(3))
        reader.close()
        queued.join()
    }

    @Test fun cachedBlockingReadHonorsThreadInterruptionWithoutConsumingBytes() {
        val reader = reader(layout(), BytesSource(mapOf(0 to byteArrayOf(10,11,12,13))))
        reader.seek(0)
        val output = ByteArray(1)
        assertEquals(1, reader.readBlocking(output, 0, 1))
        try {
            Thread.currentThread().interrupt()
            assertThrows(InterruptedException::class.java) { reader.readBlocking(output, 0, 1) }
        } finally { Thread.interrupted() }
        assertEquals(12, output[0].toInt())
        assertEquals(1, reader.readBlocking(output, 0, 1))
        assertEquals(13, output[0].toInt())
        reader.close()
    }

    @Test fun seekAndCloseInterruptReadsWaitingOnTheCacheBeforeEitherHitOrMiss() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            for (cached in listOf(true, false)) for (close in listOf(true, false)) {
                val layout = layout()
                val cache = VerifiedPieceCache()
                val crossing = CountDownLatch(1)
                val pieces = BytesSource(mapOf(0 to byteArrayOf(10,11,12,13), 1 to byteArrayOf(14,15,16,17)))
                val source = object : VerifiedPieceSource by pieces {
                    var armed = false
                    override fun prioritize(readerId: Long, firstPiece: Int, lastPiece: Int) {
                        pieces.prioritize(readerId, firstPiece, lastPiece)
                        if (armed && firstPiece == 1) crossing.countDown()
                    }
                }
                val reader = PieceReader(layout, layout.files.single(), source, cache)
                val output = ByteArray(2)
                if (cached) {
                    reader.seek(2)
                    reader.readBlocking(output, 0, 2)
                }
                reader.seek(0)
                reader.readBlocking(output, 0, 2)
                source.armed = true

                // Hold the cache while the read crosses into piece 1. It must release the
                // reader monitor so close/seek can finish before the cache is available.
                lateinit var waiting: Future<Result<Int>>
                cache.ifCached(0) {
                    waiting = pool.submit<Result<Int>> { runCatching { reader.readBlocking(output, 0, 2) } }
                    assertTrue(crossing.await(3, TimeUnit.SECONDS))
                    pool.submit { if (close) reader.close() else reader.seek(1) }.get(3, TimeUnit.SECONDS)
                }
                assertTrue(waiting.get(3, TimeUnit.SECONDS).exceptionOrNull() is CancellationException)
                assertArrayEquals(byteArrayOf(12,13), output)
                assertEquals(if (cached) 2 else 1, pieces.reads.size)
                if (!close) {
                    assertEquals(1, reader.readBlocking(output, 0, 1))
                    assertEquals(13, output[0].toInt())
                }
                reader.close()
            }
        } finally { pool.shutdownNow() }
    }

    @Test fun cachedReadWaitsForItsOwnPreviousReadButNotAnotherReadersMiss() = runTest {
        val release = CompletableDeferred<Unit>()
        val pieces = BytesSource(mapOf(0 to byteArrayOf(10,11,12,13), 1 to byteArrayOf(14,15,16,17)))
        val source = object : VerifiedPieceSource by pieces {
            override suspend fun readVerifiedPiece(readerId: Long, index: Int): ByteArray {
                if (index == 0) withContext(NonCancellable) { release.await() }
                return pieces.readVerifiedPiece(readerId, index)
            }
        }
        val layout = layout()
        val cache = VerifiedPieceCache()
        val a = PieceReader(layout, layout.files.single(), source, cache)
        val b = PieceReader(layout, layout.files.single(), source, cache)
        val stale = byteArrayOf(99)
        val output = ByteArray(2)
        a.seek(2)
        a.read(ByteArray(1), 0, 1)
        a.seek(0)
        val old = async { runCatching { a.read(stale, 0, 1) } }
        runCurrent()
        a.seek(2)
        b.seek(3)
        runCurrent()
        val same = async { a.read(output, 0, 1) }
        val other = async(start = CoroutineStart.UNDISPATCHED) { b.read(output, 1, 1) }
        try {
            assertTrue(other.isCompleted)
            runCurrent()
            assertTrue(old.isCompleted)
            assertTrue(old.await().exceptionOrNull() is CancellationException)
            assertFalse(same.isCompleted)
        } finally { release.complete(Unit) }
        assertEquals(1, same.await())
        assertEquals(1, other.await())
        assertArrayEquals(byteArrayOf(14,15), output)
        assertArrayEquals(byteArrayOf(99), stale)
        a.close()
        b.close()
    }

    // Removing file-offset translation exposes neighboring files; treating the last piece as full leaks or rejects valid bytes.
    @Test fun sharedBoundariesAndShortLastPieceYieldOnlySelectedBytes() = runTest {
        val source = BytesSource(mapOf(0 to byteArrayOf(10,11,12,13), 1 to byteArrayOf(14,15,16,17), 2 to byteArrayOf(18,19)))
        val reader = reader(layout(), source)
        assertEquals(7L, reader.seek(0))
        val result = ByteArray(11) { -1 }
        var count = 0
        while (count < 7) count += reader.read(result, 2 + count, 7 - count)
        assertArrayEquals(byteArrayOf(-1,-1,12,13,14,15,16,17,18,-1,-1), result)
        assertEquals(-1, reader.read(result, 0, 1))
        assertEquals(0, reader.read(result, 0, 0))
        reader.close()
    }
    @Test fun unknownLengthAndKnownRangeStopAtSelectedFileBoundary() = runTest {
        val source = BytesSource(mapOf(0 to byteArrayOf(10,11,12,13), 1 to byteArrayOf(14,15,16,17)))
        val reader = reader(layout(), source)
        assertEquals(2L, reader.seek(1,2))
        val output = ByteArray(2)
        assertEquals(1,reader.read(output,0,2))
        assertEquals(1,reader.read(output,1,1))
        assertArrayEquals(byteArrayOf(13,14),output)
        assertEquals(-1,reader.read(output,0,1))
        assertEquals(0L, reader.seek(7,-1))
        assertEquals(-1,reader.read(output,0,1))
        assertEquals(0L, reader.seek(7,0))
        assertEquals(7L, reader.seek(0,100))
        reader.close()
    }
    @Test fun offsetsAboveTwoGiBRemainLong() = runTest {
        val source = BytesSource(mapOf(536870913 to byteArrayOf(90,91,92,93)))
        val reader = reader(layout(total=2147483660L,offset=2147483649L,size=10),source)
        assertEquals(6L,reader.seek(4))
        val output=ByteArray(3)
        assertEquals(3, reader.read(output,0,3))
        assertArrayEquals(byteArrayOf(91,92,93),output)
        reader.close()
    }
    @Test fun invalidRangesFailBeforeNativeRequests() = runTest {
        val source=BytesSource(emptyMap()); val reader=reader(layout(),source)
        for ((position,length) in listOf(-1L to -1L, 8L to -1L, Long.MAX_VALUE to -1L, 1L to Long.MAX_VALUE, 0L to -2L)) {
            assertThrows(TorrentReadException::class.java) { reader.seek(position,length) }
        }
        assertTrue(source.reads.isEmpty()); assertTrue(source.priorities.isEmpty())
        reader.close()
    }
    @Test fun shortOrOversizedVerifiedPieceNeverReturnsPartialBytes() = runTest {
        for (bad in listOf(byteArrayOf(1,2,3), byteArrayOf(1,2,3,4,5))) {
            val reader=reader(layout(),BytesSource(mapOf(0 to bad))); reader.seek(0)
            val output=ByteArray(2){99}
            try { reader.read(output,0,2); fail("Accepted invalid piece") } catch (_: TorrentReadException) { }
            assertArrayEquals(byteArrayOf(99,99),output); reader.close()
        }
    }
    @Test fun unavailablePieceWaitsAndCloseUnblocksWithoutWritingZeros() = runTest {
        val source=BytesSource(emptyMap()); val reader=reader(layout(),source); reader.seek(0)
        val output=ByteArray(4){99}
        val waiting=async { runCatching { reader.read(output,0,4) } }
        runCurrent(); assertFalse(waiting.isCompleted)
        reader.close(); runCurrent()
        assertTrue(waiting.await().isFailure)
        assertArrayEquals(byteArrayOf(99,99,99,99),output)
        assertEquals(1,source.cancelled.size)
    }
    @Test fun closingOneReaderDoesNotCancelAnotherAndLateCallbackCannotFillIt() = runTest {
        val callbacks=mutableMapOf<Long,CancellableContinuation<ByteArray>>()
        val cancelled=mutableListOf<Long>()
        val source=object: VerifiedPieceSource {
            override suspend fun readVerifiedPiece(readerId:Long,index:Int)=suspendCancellableCoroutine<ByteArray>{ callbacks[readerId]=it }
            override fun prioritize(readerId:Long,firstPiece:Int,lastPiece:Int) { }
            override fun cancelReader(readerId:Long) { cancelled+=readerId; callbacks[readerId]?.cancel() }
        }
        val layout=layout(); val cache=VerifiedPieceCache()
        val a=PieceReader(layout,layout.files.single(),source,cache); val b=PieceReader(layout,layout.files.single(),source,cache)
        a.seek(0); val outA=ByteArray(2){99}; val waitA=async { runCatching { a.read(outA,0,2) } }; runCurrent()
        val idA=callbacks.keys.single(); a.close(); runCurrent(); assertTrue(waitA.await().isFailure)
        b.seek(0); val outB=ByteArray(2){98}; val waitB=async { b.read(outB,0,2) }; runCurrent()
        val idB=callbacks.keys.single { it!=idA }; assertNotEquals(idA,idB)
        callbacks.getValue(idB).resume(byteArrayOf(10,11,12,13)); runCurrent(); assertEquals(2,waitB.await())
        callbacks.getValue(idA).resume(byteArrayOf(20,21,22,23)); runCurrent()
        assertArrayEquals(byteArrayOf(12,13),outB); assertArrayEquals(byteArrayOf(99,99),outA)
        assertEquals(listOf(idA),cancelled); b.close()
    }
    @Test fun seekCancelsOldWaitAndReplacesLookaheadWithoutExceedingEightMiB() = runTest {
        val mib=1024*1024; val source=BytesSource(emptyMap()); val layout=layout(3*mib,30L*mib,0,30L*mib)
        val reader=reader(layout,source); reader.seek(0)
        val old=async { runCatching { reader.read(ByteArray(1),0,1) } }; runCurrent()
        assertEquals(listOf(0..2),source.priorities.values.toList())
        reader.seek(24L*mib); runCurrent(); assertTrue(old.await().isFailure)
        assertEquals(listOf(8..9),source.priorities.values.toList())
        reader.close(); assertTrue(source.priorities.isEmpty())
    }
    @Test fun onlyTheFullyEvictedPieceIsReusedAndTheShortTailGetsItsOwnArray() = runTest {
        val size = 8
        val total = 3L * size + 2
        val entries = mutableListOf<ByteArray>()
        val source = object : ReusablePieceSource {
            override suspend fun readVerifiedPiece(readerId: Long, index: Int, destination: ByteArray?): ByteArray {
                if (index == 2) assertSame(entries[1], destination) else assertNull(destination)
                val result = destination ?: ByteArray(if (index == 3) 2 else size)
                result.fill((index + 1).toByte())
                entries += result
                return result
            }
            override fun prioritize(readerId: Long, firstPiece: Int, lastPiece: Int) {}
            override fun cancelReader(readerId: Long) {}
        }
        val layout = layout(size, total, 0, total)
        val reader = PieceReader(layout, layout.files.single(), source, VerifiedPieceCache(2 * size))
        val output = ByteArray(4)
        suspend fun readPiece(index: Int) {
            reader.seek(index.toLong() * size)
            val count = reader.read(output, 0, output.size)
            assertEquals(if (index == 3) 2 else 4, count)
            assertTrue(output.take(count).all { it.toInt() == index + 1 })
        }
        readPiece(0)
        readPiece(1)
        readPiece(0) // Keep 0 hot so the next miss must evict 1.
        readPiece(2)
        readPiece(0)
        readPiece(3)
        assertEquals(4, entries.size)
        assertEquals(2, entries.last().size)
        reader.close()
    }

    @Test fun aCancelledRefillCannotExposeOldBytesOrRecycleItsDestinationTwice() = runTest {
        val size = 16
        val original = ByteArray(size) { 1 }
        val handedOff = CompletableDeferred<Unit>()
        val source = object : ReusablePieceSource {
            override suspend fun readVerifiedPiece(readerId: Long, index: Int, destination: ByteArray?): ByteArray {
                if (index == 1) {
                    assertSame(original, destination)
                    handedOff.complete(Unit)
                    awaitCancellation()
                }
                assertNull(destination)
                return if (index == 0) original else ByteArray(size) { 3 }
            }
            override fun prioritize(readerId: Long, firstPiece: Int, lastPiece: Int) {}
            override fun cancelReader(readerId: Long) {}
        }
        val layout = layout(size, 3L * size, 0, 3L * size)
        val reader = PieceReader(layout, layout.files.single(), source, VerifiedPieceCache(size))
        val output = ByteArray(2)
        reader.seek(0)
        reader.read(output, 0, 2)
        reader.seek(size.toLong())
        output.fill(99)
        val cancelled = async { reader.read(output, 0, 2) }
        handedOff.await()
        reader.seek(2L * size)
        cancelled.join()
        assertTrue(cancelled.isCancelled)
        assertArrayEquals(byteArrayOf(99, 99), output)
        reader.read(output, 0, 2)
        original.fill(42) // A late write still owns only the abandoned buffer.
        reader.read(output, 0, 2)
        assertArrayEquals(byteArrayOf(3, 3), output)
        reader.close()
    }

    @Test fun cacheEvictsAtSixteenMiBAndAllowsOnlyOneOversizedPiece() = runTest {
        suspend fun exercise(pieceSize:Int) {
            val source=BytesSource((0..3).associateWith { index -> ByteArray(pieceSize){index.toByte()} })
            val layout=layout(pieceSize,pieceSize.toLong()*4,0,pieceSize.toLong()*4)
            val reader=reader(layout,source); val out=ByteArray(1)
            reader.seek(0); reader.read(out,0,1)
            reader.seek(pieceSize.toLong()); reader.read(out,0,1)
            reader.seek(0); reader.read(out,0,1)
            val firstReads=source.reads.map { it.second }
            if (pieceSize<=8*1024*1024) assertEquals(listOf(0,1),firstReads) else assertEquals(listOf(0,1,0),firstReads)
            reader.seek(pieceSize.toLong()*2); reader.read(out,0,1)
            reader.seek(pieceSize.toLong()); reader.read(out,0,1)
            assertEquals(1,out[0].toInt()); assertEquals(1,source.reads.last().second)
            reader.close()
        }
        exercise(8*1024*1024); exercise(17*1024*1024); exercise(32*1024*1024)
    }
    @Test fun nonCooperativeCancelledMissIsQuarantinedWithoutBlockingCloseOrAllocatingMore() = runTest {
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val source = object : VerifiedPieceSource {
            override suspend fun readVerifiedPiece(readerId: Long, index: Int): ByteArray {
                calls++
                if (calls == 1) withContext(NonCancellable) { release.await() }
                return if (calls == 1) byteArrayOf(40,41,42,43) else byteArrayOf(10,11,12,13)
            }
            override fun prioritize(readerId: Long, firstPiece: Int, lastPiece: Int) { }
            override fun cancelReader(readerId: Long) { }
        }
        val layout=layout(); val cache=VerifiedPieceCache()
        val a=PieceReader(layout,layout.files.single(),source,cache); val b=PieceReader(layout,layout.files.single(),source,cache)
        a.seek(0); b.seek(0)
        val outA=ByteArray(2){99}; val outB=ByteArray(2){98}
        val waitA=async { runCatching { a.read(outA,0,2) } }; runCurrent()
        a.close(); runCurrent(); assertTrue(waitA.isCompleted); assertTrue(waitA.await().isFailure)
        val waitB=async { b.read(outB,0,2) }; runCurrent()
        assertFalse(waitB.isCompleted); assertEquals(1,calls)
        release.complete(Unit); runCurrent()
        assertEquals(2,waitB.await()); assertEquals(2,calls)
        assertArrayEquals(byteArrayOf(99,99),outA); assertArrayEquals(byteArrayOf(12,13),outB)
        b.close()
    }
    @Test fun finalNativePieceIndexUsesLongMultiplicationAndShortPiece() = runTest {
        val total=Int.MAX_VALUE.toLong()*4-1
        val source=BytesSource(mapOf(Int.MAX_VALUE-1 to byteArrayOf(7,8,9)))
        val reader=reader(layout(4,total,total-2,2),source)
        reader.seek(0); val output=ByteArray(2)
        assertEquals(2,reader.read(output,0,2)); assertArrayEquals(byteArrayOf(8,9),output)
        reader.close()
    }
    @Test fun zeroLengthFileHasNoNativeRequestsAndInvalidDestinationCannotConsumeBytes() = runTest {
        val source=BytesSource(emptyMap()); val reader=reader(layout(4,0,0,0),source)
        assertEquals(0L,reader.seek(0)); assertEquals(0,reader.read(ByteArray(0),0,0))
        assertEquals(-1,reader.read(ByteArray(1),0,1)); assertTrue(source.reads.isEmpty()); assertTrue(source.priorities.isEmpty())
        try { reader.read(ByteArray(1),Int.MAX_VALUE,1); fail("Accepted bad destination") } catch (_: IllegalArgumentException) { }
        reader.close()
    }

    // Extractors read a few bytes at a time; each grant re-posts every window piece's native priority and deadline.
    @Test fun prioritizesOncePerPieceCrossingNotPerRead() = runTest {
        val source=BytesSource(mapOf(0 to byteArrayOf(10,11,12,13), 1 to byteArrayOf(14,15,16,17), 2 to byteArrayOf(18,19)))
        val reader=reader(layout(),source); reader.seek(0)
        val output=ByteArray(1); val bytes=mutableListOf<Byte>()
        while (reader.read(output,0,1)==1) bytes+=output[0]
        assertEquals(listOf<Byte>(12,13,14,15,16,17,18),bytes)
        val id=source.calls.first().first
        assertEquals(listOf(Triple(id,0,2),Triple(id,1,2),Triple(id,2,2)),source.calls)
        reader.close()
    }
    // Seek always replaces the reader id, so the same window must be granted again under the new id.
    @Test fun seekToSameWindowReprioritizesUnderNewReaderId() = runTest {
        val source=BytesSource(mapOf(0 to byteArrayOf(10,11,12,13)))
        val reader=reader(layout(),source); val output=ByteArray(1)
        reader.seek(0); reader.read(output,0,1)
        reader.seek(1); reader.read(output,0,1)
        assertEquals(13,output[0].toInt())
        val (first,second)=source.calls
        assertEquals(2,source.calls.size); assertNotEquals(first.first,second.first)
        assertEquals(Triple(second.first,0,2),second)
        assertEquals(listOf(first.first),source.cancelled); assertEquals(mapOf(second.first to 0..2),source.priorities)
        reader.close()
    }
    // A refused grant (reader limit, low storage) must not be remembered as sent.
    @Test fun failedPrioritizeIsRetriedOnNextRead() = runTest {
        val pieces=BytesSource(mapOf(0 to byteArrayOf(10,11,12,13), 1 to byteArrayOf(14,15,16,17)))
        var refusals=1
        val source=object: VerifiedPieceSource by pieces {
            override fun prioritize(readerId: Long, firstPiece: Int, lastPiece: Int) {
                if (firstPiece==1 && refusals-- > 0) throw TorrentSessionException(TorrentSessionFailure.LIMIT)
                pieces.prioritize(readerId,firstPiece,lastPiece)
            }
        }
        val reader=reader(layout(),source); reader.seek(0)
        val output=ByteArray(2)
        assertEquals(2,reader.read(output,0,2))
        try { reader.read(output,0,1); fail("Refused grant must fail the read") } catch (e: TorrentSessionException) { assertEquals(TorrentSessionFailure.LIMIT,e.failure) }
        assertEquals(1,reader.read(output,0,1)); assertEquals(14,output[0].toInt())
        assertEquals(listOf(0..2,1..2),pieces.calls.map { it.second..it.third })

        // Repeat with both pieces cached and a range ending one byte into the second.
        reader.seek(0, 3)
        assertEquals(2, reader.readBlocking(output, 0, 2))
        refusals = 1
        assertThrows(TorrentSessionException::class.java) { reader.readBlocking(output, 0, 2) }
        assertArrayEquals(byteArrayOf(12,13), output)
        assertEquals(1, reader.readBlocking(output, 0, 2))
        assertArrayEquals(byteArrayOf(14,13), output)
        assertEquals(-1, reader.readBlocking(output, 0, 2))
        assertEquals(listOf(0,1), pieces.reads.map { it.second })
        assertEquals(listOf(0..1,1..1), pieces.calls.takeLast(2).map { it.second..it.third })
        reader.close()
    }

    @Test fun tinyPiecesDoNotGrowCacheMetadataWithoutBound() = runTest {
        val source=BytesSource((0..1024).associateWith { byteArrayOf(7) })
        val reader=reader(layout(1,1025,0,1025),source); val output=ByteArray(1)
        reader.seek(0)
        repeat(1025) { assertEquals(1,reader.read(output,0,1)) }
        reader.seek(0); reader.read(output,0,1)
        assertEquals(1026,source.reads.size)
        assertEquals(7,output[0].toInt()); reader.close()
    }

}
