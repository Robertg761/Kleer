package app.kleer.playback

import kotlinx.coroutines.runBlocking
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
}
