package app.kleer.playback

import app.kleer.playback.torrent.TorrentFile
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.Request
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class VideoHashTest {
    private val chunk = OPEN_SUBTITLES_CHUNK
    private fun hashOf(data: ByteArray) = openSubtitlesHash(data.size.toLong(), data.copyOfRange(0, chunk), data.copyOfRange(data.size - chunk, data.size))
    private val pattern = ByteArray(300_000) { (it and 255).toByte() }

    // Vectors from an independent implementation of the reference algorithm (struct.unpack('<Q') sums).
    @Test fun hashMatchesTheReferenceAlgorithm() {
        assertEquals("00000000000f4240", hashOf(ByteArray(1_000_000)))
        assertEquals("000000000001c000", hashOf(ByteArray(131_072) { -1 })) // Sum wraps modulo 2^64.
        assertEquals("a0601fdf9f6393e0", hashOf(pattern))
        assertEquals("003f7fc000436d43", hashOf(ByteArray(200_003) { ((it * 31 + 7) and 255).toByte() })) // Tail not 8-aligned.
    }

    // By hand: 131072 + 1 (first head word) + 0x0102030405060708 (last tail word, little-endian bytes 08 07 .. 01).
    @Test fun handComputedVector() {
        val data = ByteArray(131_072)
        data[0] = 1
        byteArrayOf(8, 7, 6, 5, 4, 3, 2, 1).copyInto(data, data.size - 8)
        assertEquals("0102030405080709", hashOf(data))
    }

    @Test fun smallFilesAndWrongChunksHaveNoHash() {
        assertNull(openSubtitlesHash(131_071, ByteArray(chunk), ByteArray(chunk)))
        assertNull(openSubtitlesHash(200_000, ByteArray(chunk - 1), ByteArray(chunk)))
        assertNull(openSubtitlesHash(200_000, ByteArray(chunk), ByteArray(chunk + 1)))
    }

    @Test fun contentRangeParsing() {
        assertEquals(ContentRange(0, 65_535, 1_234_567), parseContentRange("bytes 0-65535/1234567"))
        assertEquals(ContentRange(0, 65_535, null), parseContentRange("bytes 0-65535/*"))
        for (bad in listOf(null, "", "bytes */1234", "bytes 10-5/100", "bytes -1-5/100", "items 0-1/2", "bytes 0-65535/1234", "bytes 0-1/2/3")) {
            assertNull(bad, parseContentRange(bad))
        }
    }

    @Test fun torrentHashReadsTheHeadAndTailOfTheSelectedFile() = runBlocking {
        val file = TorrentFile(0, "Show/Show.S01E01.mkv", 4096, pattern.size.toLong())
        val reads = mutableListOf<Pair<Long, Int>>()
        val identity = torrentVideoIdentity({ _, start, length -> reads += start to length; pattern.copyOfRange(start.toInt(), start.toInt() + length) }, file)!!
        assertEquals(listOf(0L to chunk, 234_464L to chunk), reads)
        assertEquals("a0601fdf9f6393e0", identity.hash)
        assertEquals(300_000L, identity.size)
        assertEquals("Show.S01E01.mkv", identity.filename)
        assertEquals("VideoIdentity([private])", identity.toString())
        assertNull(torrentVideoIdentity({ _, _, _ -> error("not read") }, file.copy(size = 131_071)))
    }

    /** Serves true byte ranges of [data]; [change] may rewrite each response. */
    private fun ranges(data: ByteArray = pattern, change: (MockResponse, Int) -> MockResponse = { response, _ -> response }) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val match = Regex("bytes=(\\d+)-(\\d+)").matchEntire(request.getHeader("Range") ?: "")
                ?: return MockResponse().setResponseCode(200).setBody(Buffer().write(data))
            val first = match.groupValues[1].toInt()
            val last = minOf(match.groupValues[2].toInt(), data.size - 1)
            val response = MockResponse().setResponseCode(206).setHeader("Content-Type", "video/x-matroska")
                .setHeader("Content-Range", "bytes $first-$last/${data.size}").setBody(Buffer().write(data, first, last - first + 1))
            return change(response, first)
        }
    }
    private fun identity(server: MockWebServer, sizeHint: Long? = null, filename: String? = null, path: String = "/media/movie.mkv",
        headers: Map<String, String> = emptyMap()) = runBlocking {
        val url = server.url(path).toString()
        httpVideoIdentity(secureClient(url, headers), url, sizeHint, filename)
    }

    @Test fun twoRangeRequestsLikeMedia3WithTheAddonHeaders() {
        MockWebServer().use { server ->
            server.dispatcher = ranges()
            val result = identity(server, headers = mapOf("X-Token" to "s", "Referer" to "r"))!!
            assertEquals("a0601fdf9f6393e0", result.hash)
            assertEquals(300_000L, result.size)
            assertEquals("movie.mkv", result.filename) // From the URL when the addon gave no file name.
            assertEquals(2, server.requestCount)
            val head = server.takeRequest(); val tail = server.takeRequest()
            assertEquals("bytes=0-65535", head.getHeader("Range"))
            assertEquals("bytes=234464-299999", tail.getHeader("Range"))
            for (request in listOf(head, tail)) {
                assertEquals("identity", request.getHeader("Accept-Encoding"))
                assertEquals("s", request.getHeader("X-Token"))
                assertEquals("r", request.getHeader("Referer"))
                assertEquals("Kleer/0.1", request.getHeader("User-Agent"))
            }
        }
    }

    @Test fun aServerIgnoringRangeIsNeverDownloaded() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(ByteArray(10 shl 20)))
                .throttleBody(16 * 1024, 1, TimeUnit.SECONDS))
            val result = runBlocking { withTimeout(2_000) {
                val url = server.url("/movie.mkv").toString()
                httpVideoIdentity(secureClient(url, emptyMap()), url, 10L shl 20, null)
            } }
            assertNull(result)
            assertEquals("no tail request", 1, server.requestCount)
        }
    }

    @Test fun unknownTotalNeedsTheSizeHintAndTheServerTotalWins() {
        val starTotal = ranges { response, _ -> response.setHeader("Content-Range", response.headers["Content-Range"]!!.substringBefore('/') + "/*") }
        MockWebServer().use { server ->
            server.dispatcher = starTotal
            assertNull(identity(server))
            assertEquals(1, server.requestCount)
        }
        MockWebServer().use { server ->
            server.dispatcher = starTotal
            assertEquals("a0601fdf9f6393e0", identity(server, sizeHint = 300_000)!!.hash)
            server.takeRequest()
            assertEquals("bytes=234464-299999", server.takeRequest().getHeader("Range"))
        }
        MockWebServer().use { server ->
            server.dispatcher = ranges()
            val result = identity(server, sizeHint = 123_456_789, filename = "Hinted.mkv")!!
            assertEquals(300_000L, result.size)
            assertEquals("Hinted.mkv", result.filename)
        }
    }

    @Test fun anyInconsistentOrFailedResponseSkips() {
        val tail = pattern.size - chunk
        val broken: List<(MockResponse, Int) -> MockResponse> = listOf(
            { r, first -> if (first == tail) r.setHeader("Content-Range", "bytes ${first + 1}-299999/300000") else r },
            { r, first -> if (first == tail) r.setHeader("Content-Range", "bytes $first-299999/300001") else r },
            { r, first -> if (first == tail) MockResponse().setResponseCode(403) else r },
            { r, first -> if (first == tail) MockResponse().setResponseCode(404) else r },
            { r, first -> if (first == tail) MockResponse().setResponseCode(416) else r },
            { r, _ -> r.setHeader("Content-Encoding", "gzip") },
            { r, _ -> r.setHeader("Content-Type", "text/html; charset=utf-8") },
            { r, _ -> r.setBody(Buffer().write(ByteArray(1_000))) }, // Content-Range promises more than arrives.
        )
        for ((index, change) in broken.withIndex()) MockWebServer().use { server ->
            server.dispatcher = ranges(change = change)
            assertNull("case $index", identity(server))
        }
    }

    @Test fun hashRequestsReuseTheLinkTheResolverAlreadyGave() {
        MockWebServer().use { resolver -> MockWebServer().use { cdn ->
            cdn.dispatcher = ranges()
            resolver.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(302).setHeader("Location", cdn.url("/cdn/file"))
            }
            val url = resolver.url("/resolve").toString()
            val client = secureClient(url, emptyMap())
            // Media3's own first read through the same client resolves and caches the CDN link.
            client.newCall(Request.Builder().url(url).header("Range", "bytes=0-1").build()).execute().use { assertEquals(206, it.code) }
            val result = runBlocking { httpVideoIdentity(client, url, null, null) }!!
            assertEquals("a0601fdf9f6393e0", result.hash)
            assertEquals(1, resolver.requestCount)
            assertEquals(3, cdn.requestCount)
        } }
    }

    @Test fun cancellationAbortsTheTransferAndPropagates() {
        MockWebServer().use { server ->
            server.dispatcher = ranges { response, _ -> response.throttleBody(4 * 1024, 1, TimeUnit.SECONDS) }
            runBlocking {
                val url = server.url("/movie.mkv").toString()
                val job = async(Dispatchers.Default) { httpVideoIdentity(secureClient(url, emptyMap()), url, null, null) }
                delay(500)
                job.cancel()
                withTimeout(2_000) { job.join() }
                assertTrue(job.isCancelled)
                assertTrue(runCatching { job.await() }.exceptionOrNull() is CancellationException)
            }
        }
    }
}
