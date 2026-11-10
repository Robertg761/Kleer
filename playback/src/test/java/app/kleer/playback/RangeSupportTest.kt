package app.kleer.playback

import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class RangeSupportTest {
    @Test fun requestedRangeStartParsesSingleRangesOnly() {
        assertEquals(10L, requestedRangeStart("bytes=10-"))
        assertEquals(10L, requestedRangeStart("bytes=10-19"))
        assertEquals(7L, requestedRangeStart(" BYTES = 7 - "))
        assertEquals(0L, requestedRangeStart("bytes=0-"))
        assertEquals(4_000_000_000L, requestedRangeStart("bytes=4000000000-"))
        for (header in listOf("bytes=-500", "bytes=0-1,5-6", "items=5-", "", "bytes=", "bytes=a-", "bytes=99999999999999999999-", null))
            assertNull("$header", requestedRangeStart(header))
    }

    @Test fun ignoresRangeTable() {
        assertTrue(ignoresRange("bytes=4-", 200, null))
        assertFalse(ignoresRange("bytes=4-", 206, "bytes 4-9/10"))
        assertFalse(ignoresRange(null, 200, null))
        assertFalse(ignoresRange("bytes=0-", 200, null)) // the whole file was asked for anyway
        assertFalse(ignoresRange("bytes=4-", 416, "bytes */3"))
        assertFalse(ignoresRange("bytes=4-", 200, "bytes 4-9/10"))
        assertFalse(ignoresRange("bytes=4-", 404, null))
        assertFalse(ignoresRange("bytes=-4", 200, null))
    }

    private fun detected(count: AtomicInteger, url: String) =
        secureClient(url, emptyMap()).newBuilder().addInterceptor(RangeIgnoredDetector { count.incrementAndGet() }).build()

    @Test fun ignoredRangeIsReportedOnceAndBodyIsUnchanged() {
        MockWebServer().use { server ->
            server.start()
            repeat(2) { server.enqueue(MockResponse().setResponseCode(200).setBody("0123456789")) }
            val count = AtomicInteger()
            val client = detected(count, server.url("/file.mkv").toString())
            repeat(2) {
                client.newCall(Request.Builder().url(server.url("/file.mkv")).header("Range", "bytes=4-").build()).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("0123456789", response.body!!.string())
                }
            }
            assertEquals(1, count.get())
            assertEquals("bytes=4-", server.takeRequest().getHeader("Range"))
        }
    }

    @Test fun honouredRangesAreNotReported() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 4-9/10").setBody("456789"))
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */10"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("0123456789"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("0123456789"))
            val count = AtomicInteger()
            val client = detected(count, server.url("/file.mkv").toString())
            fun get(range: String?) = client.newCall(Request.Builder().url(server.url("/file.mkv"))
                .apply { if (range != null) header("Range", range) }.build()).execute().use { it.body!!.string() }
            assertEquals("456789", get("bytes=4-"))
            get("bytes=4-"); get("bytes=40-")
            assertEquals("0123456789", get(null)) // Media3 opens position 0 without a Range header
            get("bytes=0-")
            assertEquals(0, count.get())
        }
    }

    @Test fun reportIsJudgedOnFinalResponseAfterCrossOriginRedirect() {
        MockWebServer().use { first -> MockWebServer().use { other ->
            first.start(); other.start()
            first.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/media.mkv")))
            other.enqueue(MockResponse().setResponseCode(200).setBody("0123456789"))
            val count = AtomicInteger()
            val client = detected(count, first.url("/resolve").toString())
            client.newCall(Request.Builder().url(first.url("/resolve")).header("Range", "bytes=6-").build()).execute()
                .use { assertEquals("0123456789", it.body!!.string()) }
            assertEquals("bytes=6-", other.takeRequest().getHeader("Range"))
            assertEquals(1, count.get())
        } }
    }

    @Test fun resolvedLinkRetryReportsOnce() {
        MockWebServer().use { resolver -> MockWebServer().use { cdn ->
            resolver.start(); cdn.start()
            resolver.enqueue(MockResponse().setResponseCode(302).setHeader("Location", cdn.url("/v1.mkv")))
            cdn.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-3/10").setBody("0123"))
            cdn.enqueue(MockResponse().setResponseCode(403)) // the cached CDN link expired
            resolver.enqueue(MockResponse().setResponseCode(302).setHeader("Location", cdn.url("/v2.mkv")))
            cdn.enqueue(MockResponse().setResponseCode(200).setBody("0123456789")) // and the new one ignores Range
            resolver.enqueue(MockResponse().setResponseCode(302).setHeader("Location", cdn.url("/v2.mkv")))
            cdn.enqueue(MockResponse().setResponseCode(200).setBody("0123456789"))
            val count = AtomicInteger()
            val client = detected(count, resolver.url("/resolve/abc").toString())
            fun get(range: String) = client.newCall(Request.Builder().url(resolver.url("/resolve/abc")).header("Range", range).build())
                .execute().use { it.body!!.string() }
            assertEquals("0123", get("bytes=0-3"))
            assertEquals("0123456789", get("bytes=5-"))
            assertEquals("0123456789", get("bytes=8-"))
            assertEquals(1, count.get())
            assertEquals(3, resolver.requestCount); assertEquals(4, cdn.requestCount)
        } }
    }

    @Test fun callbackFailureNeverFailsTheRequest() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(200).setBody("0123456789"))
            val client = secureClient(server.url("/f").toString(), emptyMap()).newBuilder()
                .addInterceptor(RangeIgnoredDetector { throw IllegalStateException("boom") }).build()
            client.newCall(Request.Builder().url(server.url("/f")).header("Range", "bytes=3-").build()).execute()
                .use { assertEquals("0123456789", it.body!!.string()) }
        }
    }
}
