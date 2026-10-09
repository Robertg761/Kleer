package app.kleer.playback

import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class RedirectHeadersTest {
    @Test fun actualGetRedirectRetainsRangeAndSameOriginHeadersButStripsCrossOriginSecrets() {
        MockWebServer().use { first -> MockWebServer().use { other ->
            first.start(); other.start()
            first.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/same?opaque=a%2Fb%3D"))
            first.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/media?token=private")))
            other.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 10-13/100").setBody("data"))
            val client = secureClient(first.url("/resolve").toString(), mapOf("X-Fixture-Token" to "secret", "Authorization" to "Bearer private"))
            client.newCall(Request.Builder().url(first.url("/resolve")).header("Range", "bytes=10-13").build()).execute().use { assertEquals("data", it.body!!.string()) }
            val start = first.takeRequest(); val same = first.takeRequest(); val cross = other.takeRequest()
            assertEquals("GET", start.method); assertEquals("secret", start.getHeader("X-Fixture-Token"))
            assertEquals("/same?opaque=a%2Fb%3D", same.path); assertEquals("secret", same.getHeader("X-Fixture-Token"))
            assertEquals("bytes=10-13", cross.getHeader("Range")); assertNull(cross.getHeader("X-Fixture-Token")); assertNull(cross.getHeader("Authorization"))
            assertNotNull(cross.getHeader("User-Agent"))
        } }
    }
}
