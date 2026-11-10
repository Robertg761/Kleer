package app.kleer.playback

import androidx.media3.common.C
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class NoRangeCacheTest {
    private val content = ByteArray(1_000_000) { (it * 31 + it / 7).toByte() }
    private lateinit var server: MockWebServer
    private lateinit var directory: File
    private val client = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
    @Volatile private var dropAfter: Long? = null

    @Before fun setUp() {
        directory = Files.createTempDirectory("no-range").toFile()
        server = MockWebServer()
        // A server that always sends the whole file with 200, whatever Range asks for.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val limit = dropAfter
                if (limit != null) {
                    dropAfter = null
                    // Promise the full length, then cut the connection part-way.
                    return MockResponse().setBody(Buffer().write(content, 0, limit.toInt()))
                        .setHeader("Content-Length", content.size).setHeader("Content-Type", "video/x-matroska")
                }
                return MockResponse().setBody(Buffer().write(content)).setHeader("Content-Type", "video/x-matroska")
            }
        }
        server.start()
    }

    @After fun tearDown() {
        server.shutdown()
        directory.deleteRecursively()
    }

    private fun cache(capacity: Long = 4L * 1024 * 1024, ahead: Long = 64 * 1024) =
        NoRangeCache(directory, execute = { client.newCall(it).execute() }, capacityFor = { capacity }, aheadBytes = ahead,
            retryDelayMs = { 1L }, minCapacity = 64 * 1024)

    /** What [RangeIgnoredDetector] does: the ranged request answered with the whole file, handed over. */
    private fun adoptFrom(cache: NoRangeCache, position: Long) {
        val request = Request.Builder().url(server.url("/movie.mkv")).header("Range", "bytes=$position-").build()
        val response = client.newCall(request).execute()
        assertEquals(200, response.code)
        assertTrue(cache.adopt(request, response))
    }

    private fun readAt(cache: NoRangeCache, position: Long, length: Int): ByteArray {
        cache.open(position)
        val out = ByteArray(length)
        var done = 0
        while (done < length) {
            val read = cache.read(position + done, out, done, length - done)
            check(read > 0) { "unexpected end at ${position + done}" }
            done += read
        }
        return out
    }

    private fun expected(position: Long, length: Int) = content.copyOfRange(position.toInt(), position.toInt() + length)

    @Test fun forwardAndBackwardJumpsReuseTheOneDownload() {
        val cache = cache()
        try {
            adoptFrom(cache, 900_000)
            assertEquals(content.size.toLong() - 900_000, cache.open(900_000))
            assertArrayEquals(expected(900_000, 50_000), readAt(cache, 900_000, 50_000))
            // Back to the start (MKV first cluster after reading Cues) and a seek in between: no new request.
            assertArrayEquals(expected(0, 4_096), readAt(cache, 0, 4_096))
            assertArrayEquals(expected(500_000, 10_000), readAt(cache, 500_000, 10_000))
            assertEquals(1, server.requestCount) // The adopted response is the only request.
        } finally { cache.close() }
    }

    @Test fun reportsEndOfInputAtTheEndOfTheFile() {
        val cache = cache()
        try {
            adoptFrom(cache, 10)
            assertArrayEquals(expected(content.size - 100L, 100), readAt(cache, content.size - 100L, 100))
            assertEquals(C.RESULT_END_OF_INPUT, cache.read(content.size.toLong(), ByteArray(10), 0, 10))
        } finally { cache.close() }
    }

    @Test fun aPositionBeforeTheRingRestartsFromTheBeginning() {
        val cache = cache(capacity = 100_000)
        try {
            adoptFrom(cache, 800_000)
            assertEquals(100_000L, cache.capacity)
            assertArrayEquals(expected(800_000, 20_000), readAt(cache, 800_000, 20_000))
            val before = server.requestCount
            // Byte 1000 fell out of the 100 kB window: one new download from 0.
            assertArrayEquals(expected(1_000, 20_000), readAt(cache, 1_000, 20_000))
            assertEquals(before + 1, server.requestCount)
        } finally { cache.close() }
    }

    @Test fun aDroppedConnectionResumesWhereTheDownloadStopped() {
        val cache = cache()
        try {
            dropAfter = 300_000
            adoptFrom(cache, 700_000)
            assertArrayEquals(expected(700_000, 30_000), readAt(cache, 700_000, 30_000))
            assertArrayEquals(expected(299_000, 2_000), readAt(cache, 299_000, 2_000))
            // Reconnects go out without Range and ask for the bytes unencoded.
            // The first request is the adopted one; the second is the reconnect.
            assertEquals("bytes=700000-", server.takeRequest(5, TimeUnit.SECONDS)?.getHeader("Range"))
            val reconnect = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            assertNull(reconnect.getHeader("Range"))
            assertEquals("identity", reconnect.getHeader("Accept-Encoding"))
        } finally { cache.close() }
    }

    @Test fun refusesWithoutRoomAndOnlyOnce() {
        val tight = NoRangeCache(directory, execute = { client.newCall(it).execute() }, capacityFor = { 1024L }, minCapacity = 64 * 1024)
        val request = Request.Builder().url(server.url("/movie.mkv")).header("Range", "bytes=5-").build()
        client.newCall(request).execute().use { assertFalse(tight.adopt(request, it)) }
        val cache = cache()
        try {
            adoptFrom(cache, 5)
            client.newCall(request).execute().use { assertFalse(cache.adopt(request, it)) }
        } finally { cache.close(); tight.close() }
    }

    @Test fun closeDeletesTheFileAndStaleFilesAreCleared() {
        val cache = cache()
        adoptFrom(cache, 5)
        readAt(cache, 5, 100)
        assertEquals(1, directory.listFiles()!!.count { it.name.endsWith(".part") })
        cache.close()
        assertEquals(0, directory.listFiles()!!.count { it.name.endsWith(".part") })
        File(directory, "old.part").writeText("x")
        NoRangeCache.clearStale(directory)
        assertFalse(File(directory, "old.part").exists())
    }

    @Test fun aCancelledReadDoesNotBreakLaterReads() {
        val cache = cache()
        try {
            adoptFrom(cache, 900_000)
            assertArrayEquals(expected(900_000, 10_000), readAt(cache, 900_000, 10_000))
            // Media3 cancels a load (each seek) by interrupting its loading thread, possibly mid-read.
            Thread.currentThread().interrupt()
            runCatching { cache.read(1_000, ByteArray(4_096), 0, 4_096) }
            Thread.interrupted()
            // Several rewinds in a row: every later read is still served from disk.
            assertArrayEquals(expected(500_000, 10_000), readAt(cache, 500_000, 10_000))
            assertArrayEquals(expected(0, 4_096), readAt(cache, 0, 4_096))
            assertEquals(1, server.requestCount)
        } finally { cache.close() }
    }

    private fun shelf(keepMs: Long = 60_000) =
        NoRangeCacheShelf(keepMs, java.util.concurrent.Executors.newSingleThreadScheduledExecutor())

    @Test fun aRestartOfTheSameLinkReusesTheFinishedDownload() {
        val shelf = shelf()
        val first = cache()
        adoptFrom(first, 900_000)
        assertArrayEquals(expected(content.size - 1_000L, 1_000), readAt(first, content.size - 1_000L, 1_000))
        shelf.retain("movie", first) // The finished player is released (Replay, Try again).
        val second = checkNotNull(shelf.take("movie"))
        try {
            assertTrue(second.isActive)
            assertEquals(content.size.toLong(), second.open(0))
            assertArrayEquals(expected(0, 50_000), readAt(second, 0, 50_000))
            assertEquals(1, server.requestCount) // Nothing downloaded again.
            assertNull(shelf.take("movie"))
        } finally { second.close() }
    }

    @Test fun anotherLinkOrTimeDiscardsTheShelvedCache() {
        val shelf = shelf()
        val first = cache()
        adoptFrom(first, 5)
        readAt(first, 5, 100)
        shelf.retain("movie", first)
        assertNull(shelf.take("other"))
        assertEquals(0, directory.listFiles()!!.count { it.name.endsWith(".part") })

        val expiring = shelf(keepMs = 10)
        val second = cache()
        adoptFrom(second, 5)
        readAt(second, 5, 100)
        expiring.retain("movie", second)
        val deadline = System.currentTimeMillis() + 5_000
        while (directory.listFiles()!!.any { it.name.endsWith(".part") } && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(0, directory.listFiles()!!.count { it.name.endsWith(".part") })
        assertNull(expiring.take("movie"))
    }

    @Test fun anUnusedCacheIsNotShelved() {
        val shelf = shelf()
        val unused = cache()
        shelf.retain("movie", unused)
        assertNull(shelf.take("movie"))
    }

    @Test fun capacityKeepsAFloorAndACeiling() {
        val gib = 1024L * 1024 * 1024
        assertEquals(0L, noRangeCapacity(gib / 2))
        assertEquals(gib / 2, noRangeCapacity(2 * gib))
        assertEquals(4 * gib, noRangeCapacity(100 * gib))
    }

    @Test fun detectorHandsOverTheFullFileAndFailsTheRangedRequest() {
        val cache = cache()
        try {
            var warned = 0
            val detecting = client.newBuilder().addInterceptor(RangeIgnoredDetector(handover = cache::adopt) { warned++ }).build()
            val ranged = Request.Builder().url(server.url("/movie.mkv")).header("Range", "bytes=1000-").build()
            val failure = runCatching { detecting.newCall(ranged).execute() }.exceptionOrNull()
            assertTrue(failure?.isRangeHandover() == true)
            assertEquals(1, warned)
            assertTrue(cache.isActive)
            assertArrayEquals(expected(1_000, 1_000), readAt(cache, 1_000, 1_000))
        } finally { cache.close() }
    }

    @Test fun detectorLeavesAWebPageToMedia3() {
        val cache = cache()
        try {
            val detecting = client.newBuilder().addInterceptor(
                RangeIgnoredDetector(handover = cache::adopt, acceptsType = { false }) {}).build()
            val ranged = Request.Builder().url(server.url("/movie.mkv")).header("Range", "bytes=1000-").build()
            detecting.newCall(ranged).execute().use { assertEquals(200, it.code) }
            assertFalse(cache.isActive)
        } finally { cache.close() }
    }

    @Test fun playableTypes() {
        assertTrue(isPlayableProgressiveType("video/x-matroska"))
        assertTrue(isPlayableProgressiveType(null))
        assertFalse(isPlayableProgressiveType("text/html; charset=utf-8"))
        assertFalse(isPlayableProgressiveType("application/json"))
    }
}
