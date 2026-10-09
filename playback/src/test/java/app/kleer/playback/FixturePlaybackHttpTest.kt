package app.kleer.playback

import java.io.File
import okhttp3.Request
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Real repository fixture transport; this is not evidence of Android decoding. */
class FixturePlaybackHttpTest {
    @Test fun fixtureRecordsGetRedirectRangeOpaqueQueryAndExpiryWithoutHead() {
        val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }.first { File(it, "fixtures/server.py").isFile }
        val process = ProcessBuilder("python3", "-m", "fixtures.server", "--port", "0").directory(root).redirectErrorStream(true).start()
        try {
            val base = process.inputStream.bufferedReader().readLine().substringAfter("Fixture server: ")
            val client = secureClient("$base/playback/direct", mapOf("X-Fixture-Token" to "fixture-request-secret"))
            client.newCall(Request.Builder().url("$base/playback/direct").header("Range", "bytes=0-31").build()).execute().use {
                assertEquals(206, it.code); assertEquals(32, it.body!!.bytes().size)
                assertEquals("token=fixture-playback-secret&opaque=a%2Fb%3D", it.request.url.encodedQuery)
            }
            client.newCall(Request.Builder().url("$base/playback/expired").build()).execute().use { assertEquals(410, it.code) }
            val records = client.newCall(Request.Builder().url("$base/__requests").build()).execute().use { Json.parseToJsonElement(it.body!!.string()) }
            val requests = if (records is JsonArray) records else records.jsonObject["requests"]!!.jsonArray
            assertTrue(requests.any { it.jsonObject["path"]?.jsonPrimitive?.content == "/playback/direct" && it.jsonObject["method"]?.jsonPrimitive?.content == "GET" })
            assertTrue(requests.any { it.jsonObject["range"]?.jsonPrimitive?.contentOrNull == "bytes=0-31" })
            assertFalse(requests.any { it.jsonObject["method"]?.jsonPrimitive?.content == "HEAD" })
        } finally { process.destroy(); process.waitFor() }
    }
}
