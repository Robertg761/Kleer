package app.kleer.desktop.mpv

import app.kleer.playback.torrent.TorrentFile
import app.kleer.playback.torrent.TorrentLayout
import app.kleer.playback.torrent.VerifiedPieceSource
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation

class TorrentHttpStreamTest {
    private val pieceSize = 16_384
    private val file = TorrentFile(0, "fixture.mp4", 0, 3L * pieceSize)
    private val layout = TorrentLayout(pieceSize, file.size, listOf(file))

    private fun TorrentHttpStream.get(range: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        setRequestProperty("Range", "bytes=$range")
        readTimeout = 2_000
        connectTimeout = 2_000
    }

    @Test fun seeksReadExactVerifiedRangesAndReusePieces() {
        val fetched = mutableListOf<Int>()
        val source = object : VerifiedPieceSource {
            override fun prioritize(readerId: Long, firstPiece: Int, lastPiece: Int) = Unit
            override fun cancelReader(readerId: Long) = Unit
            override suspend fun readVerifiedPiece(readerId: Long, index: Int): ByteArray {
                fetched.add(index)
                return ByteArray(pieceSize) { index.toByte() }
            }
        }
        TorrentHttpStream(layout, file, source, "mp4").use { stream ->
            fun read(range: String): ByteArray {
                val request = stream.get(range)
                return try {
                    assertEquals(206, request.responseCode)
                    request.inputStream.use { it.readBytes() }
                } finally { request.disconnect() }
            }
            assertContentEquals(byteArrayOf(0, 0, 1, 1), read("16382-16385"))
            assertContentEquals(byteArrayOf(1, 1), read("16384-16385"))
            assertContentEquals(byteArrayOf(2, 2, 2), read("-3"))
            assertEquals(listOf(0, 1, 2), fetched)
            assertEquals(9L, stream.transferred.get())
        }
    }

    @Test fun aSeekDoesNotWaitForAnAbandonedPiece() {
        val waiting = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val source = object : VerifiedPieceSource {
            override fun prioritize(readerId: Long, firstPiece: Int, lastPiece: Int) = Unit
            override fun cancelReader(readerId: Long) = Unit
            override suspend fun readVerifiedPiece(readerId: Long, index: Int): ByteArray {
                if (index == 0) {
                    waiting.countDown()
                    try { awaitCancellation() } finally { cancelled.countDown() }
                }
                return ByteArray(pieceSize) { index.toByte() }
            }
        }
        TorrentHttpStream(layout, file, source, "mp4").use { stream ->
            val initial = stream.get("0-")
            try {
                assertEquals(206, initial.responseCode)
                assertTrue(waiting.await(2, TimeUnit.SECONDS))
                val head = stream.get("1-").apply { requestMethod = "HEAD" }
                try { assertEquals(206, head.responseCode) } finally { head.disconnect() }
                for (range in listOf("23-5", "999999999999999999999-", "50000-")) {
                    val invalid = stream.get(range)
                    try { assertEquals(416, invalid.responseCode) } finally { invalid.disconnect() }
                }
                assertEquals(1L, cancelled.count, "Metadata and failed requests must leave playback alone")
            } finally { initial.disconnect() }
            // mpv has already closed the first socket, but the server cannot discover this
            // with a write until that unverified first piece eventually arrives.
            val seek = stream.get("${pieceSize * 2}-")
            try {
                assertEquals(206, seek.responseCode)
                assertContentEquals(ByteArray(pieceSize) { 2 }, seek.inputStream.use { it.readBytes() })
                assertTrue(cancelled.await(2, TimeUnit.SECONDS))
            } finally { seek.disconnect() }
        }
    }
}
