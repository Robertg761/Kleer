package app.kleer.playback

import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** A resolver link that redirects to a host ignoring Range: the hand-over must pass the resolved-link cache untouched. */
class RangeHandoverRedirectTest {
    private lateinit var server: MockWebServer
    @Volatile private var fileRequests = 0

    @Before fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path == "/resolve") MockResponse().setResponseCode(302).setHeader("Location", "/file.mkv")
                else { fileRequests++; MockResponse().setBody("x".repeat(4096)).setHeader("Content-Type", "video/x-matroska") }
        }
        server.start()
    }

    @After fun tearDown() { server.shutdown() }

    @Test fun handOverAfterARedirectIsNotRetriedAsAFailedLink() {
        val url = server.url("/resolve").toString()
        var adopted: Response? = null
        val detector = RangeIgnoredDetector(handover = { _, response -> adopted = response; true }) {}
        val client = secureClient(url, emptyMap()).newBuilder().addInterceptor(detector).build()
        // The first, unranged request follows the redirect and remembers the final link.
        client.newCall(Request.Builder().url(url).build()).execute().use { assertEquals(200, it.code) }
        val before = fileRequests
        try {
            client.newCall(Request.Builder().url(url).header("Range", "bytes=100-").build()).execute().close()
            fail("The ranged request should have been handed over")
        } catch (error: Exception) {
            assertTrue("Expected the hand-over marker, got $error", error is RangeHandedOver)
        } finally { adopted?.close() }
        assertEquals("The open hand-over must not be followed by another request", before + 1, fileRequests)
    }
}
