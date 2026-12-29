package app.kleer.playback.torrent

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TorrentDataSourceTest {
    private val uri = Uri.parse("kleer-torrent://selected/0")
    @Test fun cachedReopenReportsOnlyBytesDeliveredToTheNewTransfer() {
        val layout = TorrentLayout(4, 4, listOf(TorrentFile(0, "film.mkv", 0, 4)))
        val source = object : VerifiedPieceSource {
            var reads = 0
            override suspend fun readVerifiedPiece(readerId: Long, index: Int): ByteArray {
                reads++
                return byteArrayOf(10,11,12,13)
            }
            override fun prioritize(readerId: Long, firstPiece: Int, lastPiece: Int) { }
            override fun cancelReader(readerId: Long) { }
        }
        val data = TorrentDataSource.Factory(layout, layout.files.single(), source).createDataSource()
        val transfers = mutableListOf<Pair<Long, Int>>()
        data.addTransferListener(object : TransferListener {
            override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) { }
            override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) { }
            override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) { }
            override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
                transfers += dataSpec.position to bytesTransferred
            }
        })
        try {
            val output = ByteArray(3) { 99 }
            data.open(DataSpec(uri))
            assertEquals(1, data.read(output, 0, 1))
            data.open(DataSpec.Builder().setUri(uri).setPosition(2).build())
            try {
                Thread.currentThread().interrupt()
                assertThrows(InterruptedIOException::class.java) { data.read(output, 1, 2) }
                assertTrue(Thread.currentThread().isInterrupted)
            } finally { Thread.interrupted() }
            assertArrayEquals(byteArrayOf(10,99,99), output)
            assertEquals(2, data.read(output, 1, 2))
            assertArrayEquals(byteArrayOf(10,12,13), output)
            assertEquals(C.RESULT_END_OF_INPUT, data.read(output, 0, 1))
            assertEquals(listOf(0L to 1, 2L to 2), transfers)
            assertEquals(1, source.reads)
        } finally { data.close() }
    }

    @Test fun unknownDataSpecLengthAndLongPositionReturnExactSelectedBytes() {
        val layout = TorrentLayout(4, 2147483660L, listOf(TorrentFile(0,"film.mkv",2147483649L,10)))
        val source = object : VerifiedPieceSource {
            override suspend fun readVerifiedPiece(readerId:Long,index:Int):ByteArray {
                assertEquals(536870913,index)
                return byteArrayOf(90,91,92,93)
            }
            override fun prioritize(readerId:Long,firstPiece:Int,lastPiece:Int) { }
            override fun cancelReader(readerId:Long) { }
        }
        val data=TorrentDataSource.Factory(layout,layout.files.single(),source).createDataSource()
        assertEquals(6L,data.open(DataSpec.Builder().setUri(uri).setPosition(4).setLength(C.LENGTH_UNSET.toLong()).build()))
        assertEquals(uri,data.uri)
        val output=ByteArray(3); assertEquals(3,data.read(output,0,3)); assertArrayEquals(byteArrayOf(91,92,93),output)
        data.close(); assertNull(data.uri)
        assertEquals(0L,data.open(DataSpec.Builder().setUri(uri).setPosition(10).build()))
        assertEquals(0,data.read(output,0,0)); assertEquals(C.RESULT_END_OF_INPUT,data.read(output,0,1))
        data.close()
    }
    @Test fun dataSpecPositionAboveTwoGiBIsNotTruncated() {
        val layout=TorrentLayout(4,2147483660L,listOf(TorrentFile(0,"film.mkv",0,2147483660L)))
        val source=object:VerifiedPieceSource {
            override suspend fun readVerifiedPiece(readerId:Long,index:Int):ByteArray {
                assertEquals(536870913,index); return byteArrayOf(90,91,92,93)
            }
            override fun prioritize(readerId:Long,firstPiece:Int,lastPiece:Int) {}
            override fun cancelReader(readerId:Long) {}
        }
        val data=TorrentDataSource.Factory(layout,layout.files.single(),source).createDataSource()
        assertEquals(3L,data.open(DataSpec.Builder().setUri(uri).setPosition(2147483653L).setLength(3).build()))
        val output=ByteArray(3);assertEquals(3,data.read(output,0,3)); assertArrayEquals(byteArrayOf(91,92,93),output)
        assertEquals(C.RESULT_END_OF_INPUT,data.read(output,0,1)); data.close()
    }
    @Test fun closingBlockedMedia3ReadReturnsIOExceptionAndPreservesSecondReader() {
        val entered=CountDownLatch(1); val cancelled=mutableListOf<Long>()
        val source=object:VerifiedPieceSource {
            override suspend fun readVerifiedPiece(readerId:Long,index:Int):ByteArray {
                if(index==0) { entered.countDown(); awaitCancellation() }
                return byteArrayOf(20,21,22,23)
            }
            override fun prioritize(readerId:Long,firstPiece:Int,lastPiece:Int) {}
            override fun cancelReader(readerId:Long) { synchronized(cancelled){cancelled+=readerId} }
        }
        val layout=TorrentLayout(4,8,listOf(TorrentFile(0,"film.mkv",0,8)))
        val factory=TorrentDataSource.Factory(layout,layout.files.single(),source)
        val a=factory.createDataSource(); val b=factory.createDataSource(); val executor=Executors.newSingleThreadExecutor()
        try {
            a.open(DataSpec.Builder().setUri(uri).build()); val output=ByteArray(2){99}
            val waiting=executor.submit<Boolean> { try { a.read(output,0,2); false } catch (_:InterruptedIOException) { true } }
            assertTrue(entered.await(3,TimeUnit.SECONDS)); a.close()
            assertTrue(waiting.get(3,TimeUnit.SECONDS)); assertArrayEquals(byteArrayOf(99,99),output)
            assertEquals(4L,b.open(DataSpec.Builder().setUri(uri).setPosition(4).build()))
            assertEquals(2,b.read(output,0,2)); assertArrayEquals(byteArrayOf(20,21),output)
            synchronized(cancelled) { assertEquals(1,cancelled.size) }
        } finally { a.close(); b.close(); executor.shutdownNow() }
    }
    @Test fun boundedOpenPastResourceEndReturnsRequestedLengthButReadsOnlyAvailableBytes() {
        val layout = TorrentLayout(4, 10, listOf(TorrentFile(0, "film.mkv", 0, 10)))
        val source = object : VerifiedPieceSource {
            override suspend fun readVerifiedPiece(readerId: Long, index: Int): ByteArray {
                assertEquals(2, index)
                return byteArrayOf(18, 19)
            }
            override fun prioritize(readerId: Long, firstPiece: Int, lastPiece: Int) { }
            override fun cancelReader(readerId: Long) { }
        }
        val data = TorrentDataSource.Factory(layout, layout.files.single(), source).createDataSource()
        try {
            val returnedLength = data.open(DataSpec.Builder().setUri(uri).setPosition(8).setLength(5).build())
            val output = ByteArray(5) { 99 }
            assertEquals(2, data.read(output, 0, output.size))
            assertArrayEquals(byteArrayOf(18, 19, 99, 99, 99), output)
            assertEquals(C.RESULT_END_OF_INPUT, data.read(output, 2, 3))
            assertEquals(5L, returnedLength)
        } finally { data.close() }
    }

    @Test fun boundedOpenExactlyAtEofReturnsRequestedLengthAndImmediateEof() {
        val layout = TorrentLayout(4, 10, listOf(TorrentFile(0, "film.mkv", 0, 10)))
        val source = object : VerifiedPieceSource {
            override suspend fun readVerifiedPiece(readerId: Long, index: Int): ByteArray =
                error("EOF must not request a native piece")
            override fun prioritize(readerId: Long, firstPiece: Int, lastPiece: Int) {
                error("EOF must not prioritize native pieces")
            }
            override fun cancelReader(readerId: Long) { }
        }
        val data = TorrentDataSource.Factory(layout, layout.files.single(), source).createDataSource()
        try {
            val returnedLength = data.open(DataSpec.Builder().setUri(uri).setPosition(10).setLength(5).build())
            val output = byteArrayOf(99)
            assertEquals(0, data.read(output, 0, 0))
            assertEquals(C.RESULT_END_OF_INPUT, data.read(output, 0, 1))
            assertArrayEquals(byteArrayOf(99), output)
            assertEquals(5L, returnedLength)
        } finally { data.close() }
    }

    @Test fun positionPastEofUsesMedia3OutOfRangeAndLeavesSourceClosed() {
        val layout = TorrentLayout(4, 10, listOf(TorrentFile(0, "film.mkv", 0, 10)))
        val source = object : VerifiedPieceSource {
            var reads = 0
            var priorities = 0
            override suspend fun readVerifiedPiece(readerId: Long, index: Int): ByteArray {
                reads++
                error("An invalid open must not request a native piece")
            }
            override fun prioritize(readerId: Long, firstPiece: Int, lastPiece: Int) { priorities++ }
            override fun cancelReader(readerId: Long) { }
        }
        val data = TorrentDataSource.Factory(layout, layout.files.single(), source).createDataSource()
        try {
            val failure = assertThrows(IOException::class.java) {
                data.open(DataSpec.Builder().setUri(uri).setPosition(11).build())
            }
            assertNull(data.uri)
            assertThrows(IOException::class.java) { data.read(ByteArray(1), 0, 1) }
            data.close()
            data.close()
            assertNull(data.uri)
            assertEquals(0, source.reads)
            assertEquals(0, source.priorities)
            // A failed open must not poison a later valid open on the same adapter.
            assertEquals(0L, data.open(DataSpec.Builder().setUri(uri).setPosition(10).build()))
            assertEquals(C.RESULT_END_OF_INPUT, data.read(ByteArray(1), 0, 1))
            assertEquals(0, source.reads)
            assertEquals(0, source.priorities)
            assertTrue(DataSourceException.isCausedByPositionOutOfRange(failure))
        } finally { data.close() }
    }

}
