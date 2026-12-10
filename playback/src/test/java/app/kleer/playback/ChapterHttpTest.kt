package app.kleer.playback

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

/** Chapters over HTTP: small Range requests only, and nothing from a server that ignores Range. */
class ChapterHttpTest {
    private val file = requireNotNull(javaClass.getResourceAsStream("/chapters/head.mkv")).readBytes()

    private fun server(honourRange: Boolean) = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = Regex("bytes=(\\d+)-(\\d+)").find(request.getHeader("Range") ?: "")
                if (!honourRange || range == null) return MockResponse().setBody(Buffer().write(file))
                val start = range.groupValues[1].toInt()
                val end = minOf(range.groupValues[2].toInt(), file.size - 1)
                return MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $start-$end/${file.size}")
                    .setBody(Buffer().write(file.copyOfRange(start, end + 1)))
            }
        }
        start()
    }

    @Test fun readsTheHeadWithOneRangeRequest() = runBlocking {
        val server = server(honourRange = true)
        try {
            val found = httpChapters(OkHttpClient(), server.url("/film.mkv").toString(), 10_000, listOf("en"))
            assertEquals(listOf(Chapter(0, "Opening"), Chapter(4_000, "The Heist"), Chapter(7_000, null)), found)
            assertEquals(1, server.requestCount)
            assertEquals("bytes=0-${ChapterBudget().headBytes - 1}", server.takeRequest().getHeader("Range"))
        } finally { server.shutdown() }
    }

    @Test fun aServerThatIgnoresRangeGivesNothing() = runBlocking {
        val server = server(honourRange = false)
        try {
            assertEquals(emptyList<Chapter>(), httpChapters(OkHttpClient(), server.url("/film.mkv").toString(), 10_000, listOf("en")))
            assertEquals(1, server.requestCount)
        } finally { server.shutdown() }
    }

    /**
     * A resolver URL (`/resolve`) that redirects to a CDN link. The CDN answers the background reads in [cdnTrouble] ways
     * while the player's own reads keep working.
     */
    private class Resolver : Dispatcher() {
        @Volatile var cdnTrouble: String? = null
        val file = requireNotNull(ChapterHttpTest::class.java.getResourceAsStream("/chapters/head.mkv")).readBytes()
        override fun dispatch(request: RecordedRequest): MockResponse {
            if (request.path == "/resolve") return MockResponse().setResponseCode(302).setHeader("Location", "/cdn/file.mkv")
            when (cdnTrouble) {
                "slow" -> return MockResponse().setHeadersDelay(3, TimeUnit.SECONDS).setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-0/${file.size}").setBody("x")
                "refused" -> return MockResponse().setResponseCode(403)
            }
            val range = Regex("bytes=(\\d+)-(\\d+)").find(request.getHeader("Range") ?: "")!!
            val start = range.groupValues[1].toInt()
            val end = minOf(range.groupValues[2].toInt(), file.size - 1)
            return MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $start-$end/${file.size}")
                .setBody(Buffer().write(file.copyOfRange(start, end + 1)))
        }
    }

    private fun playerRead(client: OkHttpClient, url: String) {
        client.newCall(Request.Builder().url(url).header("Range", "bytes=0-99").build()).execute().use { assertEquals(206, it.code) }
    }

    private var taken = 0
    /** Paths of the requests since the last call. */
    private fun paths(server: MockWebServer): List<String?> {
        val count = server.requestCount
        return List(count - taken) { server.takeRequest(1, TimeUnit.SECONDS)?.path }.also { taken = count }
    }

    private fun backgroundReadKeepsTheLink(trouble: String, read: suspend (OkHttpClient, String) -> Unit) = runBlocking {
        val resolver = Resolver()
        val server = MockWebServer().apply { dispatcher = resolver; start() }
        try {
            val url = server.url("/resolve").toString()
            val client = secureClient(url, emptyMap())
            playerRead(client, url); playerRead(client, url)
            assertEquals("the player's link is cached", listOf("/resolve", "/cdn/file.mkv", "/cdn/file.mkv"), paths(server))
            resolver.cdnTrouble = trouble
            read(client, url)
            val background = paths(server)
            assertTrue("the background read used the cached link only: $background",
                background.isNotEmpty() && background.all { it == "/cdn/file.mkv" })
            resolver.cdnTrouble = null
            playerRead(client, url)
            assertEquals("the player's next read does not go through the resolver again", listOf("/cdn/file.mkv"), paths(server))
        } finally { server.shutdown() }
    }

    @Test fun aSlowChapterReadNeverMakesThePlayerForgetItsResolvedLink() = backgroundReadKeepsTheLink("slow") { client, url ->
        assertNull("a timed-out read is not a completed one", httpChapters(client, url, 10_000, listOf("en"), requestTimeoutMs = 300))
    }

    @Test fun aRefusedChapterReadNeverMakesThePlayerForgetItsResolvedLink() = backgroundReadKeepsTheLink("refused") { client, url ->
        assertEquals(emptyList<Chapter>(), httpChapters(client, url, 10_000, listOf("en")))
    }

    @Test fun aSlowVideoHashReadNeverMakesThePlayerForgetItsResolvedLink() = backgroundReadKeepsTheLink("slow") { client, url ->
        assertNull(httpVideoIdentity(client, url, 10_000_000, null, timeoutMs = 300))
    }

    @Test fun aRefusedVideoHashReadNeverMakesThePlayerForgetItsResolvedLink() = backgroundReadKeepsTheLink("refused") { client, url ->
        assertNull(httpVideoIdentity(client, url, 10_000_000, null))
    }

    @Test fun stoppingCancelsTheRequestInFlight() = runBlocking {
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setHeadersDelay(5, TimeUnit.SECONDS).setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-0/10").setBody("x")
            }
            start()
        }
        try {
            val read = async(Dispatchers.Default) {
                httpChapters(OkHttpClient(), server.url("/film.mkv").toString(), 10_000, listOf("en"), requestTimeoutMs = 20_000)
            }
            delay(300)
            val before = System.nanoTime()
            read.cancelAndJoin()
            val tookMs = (System.nanoTime() - before) / 1_000_000
            assertTrue("cancelling ends the read at once, not when the server answers ($tookMs ms)", tookMs < 2_000)
        } finally { server.shutdown() }
    }
}
