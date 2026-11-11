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

class HungDownloadTest {
    @Test fun aDownloadThatStopsSendingIsGivenUpSoonButASlowFirstByteIsWaitedFor() {
        MockWebServer().use { server ->
            server.start()
            // Headers after a while (inside the client's own thirty seconds), then half a body and silence.
            server.enqueue(MockResponse().setHeadersDelay(900, java.util.concurrent.TimeUnit.MILLISECONDS)
                .setBody("x".repeat(64 * 1024))
                .throttleBody(16 * 1024, 5, java.util.concurrent.TimeUnit.SECONDS))
            val client = secureClient(server.url("/film.mkv").toString(), emptyMap(), bodyReadTimeoutMs = 400)
            val started = System.nanoTime()
            client.newCall(Request.Builder().url(server.url("/film.mkv")).build()).execute().use { response ->
                assertEquals(200, response.code)
                assertTrue("the first byte was waited for", (System.nanoTime() - started) / 1_000_000 >= 900)
                val reading = System.nanoTime()
                assertThrows(java.io.IOException::class.java) { response.body!!.bytes() }
                assertTrue("silence ended the read well before the body's own pace would have",
                    (System.nanoTime() - reading) / 1_000_000 < 4_000)
            }
        }
    }
}

class RedirectOriginTest {
    private fun url(value: String) = okhttp3.HttpUrl.Builder().also { b ->
        val u = java.net.URI(value); b.scheme(u.scheme).host(u.host); if (u.port > 0) b.port(u.port); b.encodedPath(u.rawPath ?: "/")
    }.build()

    @Test fun upgradesAreAllowedButDowngradesAreNot() {
        assertFalse(isDowngrade(url("http://a.example/x"), url("https://b.example/y")))
        assertTrue(isDowngrade(url("https://a.example/x"), url("http://a.example/y")))
        assertFalse(isDowngrade(url("https://a.example/x"), url("https://cdn.example/y")))
    }

    @Test fun credentialsFollowOnlyTheSameHostIncludingItsHttpsUpgrade() {
        assertTrue(sameOrigin(url("http://a.example/x"), url("https://a.example/y")))
        assertTrue(sameOrigin(url("https://a.example/x"), url("https://a.example/y")))
        assertFalse(sameOrigin(url("http://a.example:8080/x"), url("https://a.example/y")))
        assertFalse(sameOrigin(url("https://a.example/x"), url("https://b.example/y")))
        assertFalse(sameOrigin(url("https://a.example:8443/x"), url("https://a.example/y")))
    }
}

class ResolvedLinkTest {
    @Test fun resolverRedirectIsReusedUntilTheLinkExpires() {
        MockWebServer().use { resolver -> MockWebServer().use { cdn ->
            resolver.start(); cdn.start()
            resolver.enqueue(MockResponse().setResponseCode(302).setHeader("Location", cdn.url("/file-v1.mkv")))
            cdn.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-3/100").setBody("head"))
            cdn.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 96-99/100").setBody("tail"))
            cdn.enqueue(MockResponse().setResponseCode(403))
            resolver.enqueue(MockResponse().setResponseCode(302).setHeader("Location", cdn.url("/file-v2.mkv")))
            cdn.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 50-53/100").setBody("next"))
            val client = secureClient(resolver.url("/resolve/abc").toString(), mapOf("Referer" to "https://addon.example/", "X-Api-Key" to "k"))
            fun get(range: String) = client.newCall(Request.Builder().url(resolver.url("/resolve/abc")).header("Range", range).build())
                .execute().use { it.body!!.string() }
            assertEquals("head", get("bytes=0-3"))
            assertEquals("tail", get("bytes=96-99")) // straight to the CDN: no second resolver round trip
            assertEquals("next", get("bytes=50-53")) // expired link: re-resolved transparently
            assertEquals(2, resolver.requestCount)
            val first = cdn.takeRequest(); val second = cdn.takeRequest(); cdn.takeRequest(); val fresh = cdn.takeRequest()
            assertEquals("/file-v1.mkv", first.path); assertEquals("/file-v1.mkv", second.path); assertEquals("/file-v2.mkv", fresh.path)
            assertEquals("bytes=96-99", second.getHeader("Range"))
            assertEquals("https://addon.example/", second.getHeader("Referer")) // hotlink header follows
            assertNull(second.getHeader("X-Api-Key")) // credential does not
        } }
    }

    @Test fun credentialHeadersAreRecognised() {
        for (name in listOf("Authorization", "Cookie", "X-Api-Key", "x-debrid-token", "Proxy-Authorization", "X-Custom", "session-id", "Jwt", "Ticket"))
            assertTrue(name, isCredentialHeader(name))
        for (name in listOf("User-Agent", "Referer", "Origin", "Accept", "accept-language")) assertFalse(name, isCredentialHeader(name))
    }
}

class HeaderValidationTest {
    @Test fun invalidAndFramingHeadersAreDropped() {
        val kept = validHeaders(mapOf("Referer" to "https://site.example/фильм/", "User Agent" to "x", "Trademark" to "Kleer™",
            "Transfer-Encoding" to "chunked", "Range" to "bytes=0-", "X-Token" to "ok", "Accept" to "*/*"))
        assertEquals(mapOf("X-Token" to "ok", "Accept" to "*/*"), kept)
    }
}
