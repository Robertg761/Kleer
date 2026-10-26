package app.kleer.browse

import app.kleer.core.StreamDescriptor
import app.kleer.core.StreamGroup
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class StreamDisplayTest {
    @Test fun invalidOptionalUrlLeavesTorrentPickerActionEnabled() {
        for (url in listOf("", "relative/movie.mp4", "https://", "http://[invalid")) {
            val payload = buildJsonObject { put("url", url); put("infoHash", "0123456789012345678901234567890123456789") }
            val display = describeStream(StreamDescriptor("addon", payload))
            assertTrue(display.playable)
            assertEquals("Torrent", display.kind)
        }
    }
    @Test fun torrentAndMagnetHaveSelectableNativePlayback() {
        for (payload in listOf("""{"infoHash":"0123456789012345678901234567890123456789","fileIdx":2}""",
            """{"url":"magnet:?xt=urn:btih:0123456789012345678901234567890123456789"}""")) {
            val display = describeStream(StreamDescriptor("a", Json.parseToJsonElement(payload).jsonObject))
            assertTrue(display.playable)
            assertEquals("Torrent", display.kind)
        }
    }
    @Test fun directUrlTakesPrecedenceOverOptionalHashAndDoesNotSniffTorrentSuffix() {
        val display = describeStream(StreamDescriptor("a", Json.parseToJsonElement(
            """{"url":"https://example.test/stream.torrent?token=private","infoHash":"0123456789012345678901234567890123456789"}""").jsonObject))
        assertTrue(display.playable)
        assertEquals("Direct video", display.kind)
    }
    @Test fun multipleNzbUrlsRemainRecognizableAndUnavailable() {
        val display = describeStream(StreamDescriptor("a", Json.parseToJsonElement("""{"nzbUrls":["https://example.test/file.nzb"]}""").jsonObject))
        assertFalse(display.playable)
        assertTrue(display.kind.contains("Usenet"))
    }
    @Test fun descriptiveCacheStatusDoesNotHidePlayableSource() {
        val stream = StreamDescriptor("a", buildJsonObject { put("name", "Provider A"); put("description", "Cache status: ready"); put("url", "https://example.test/video") })
        assertTrue(describeStream(stream).playable)
    }
    @Test fun explicitlyLabeledStatusVideoRemainsVisibleWithoutPlayAction() {
        val stream = StreamDescriptor("a", buildJsonObject { put("name", "Fixture Status"); put("url", "https://example.test/status") })
        assertFalse(describeStream(stream).playable)
        assertTrue(describeStream(stream).kind.contains("status", ignoreCase = true))
    }
    @Test fun nullOptionalTorrentFieldDoesNotHideDirectVideo() {
        val stream = StreamDescriptor("a", buildJsonObject { put("infoHash", JsonNull); put("url", "https://example.test/video") })
        assertTrue(describeStream(stream).playable)
    }
    @Test fun noticeAndNzbRemainDistinctFromPlayableSources() {
        val notice = StreamDescriptor("a", buildJsonObject { put("name", "Configuration needed") })
        val nzb = StreamDescriptor("a", buildJsonObject { put("nzbUrl", "https://example.test/file.nzb") })
        assertEquals("Addon notice", describeStream(notice).kind)
        assertTrue(describeStream(nzb).kind.contains("Usenet"))
        assertFalse(describeStream(nzb).playable)
    }
    @Test fun playableProviderGroupsPrecedeUnavailableGroupsWithoutLosingTheirOrder() {
        val notice = StreamGroup("notice", "film", "movie", listOf(StreamDescriptor("notice", buildJsonObject { put("name", "Notice") })), false)
        val directA = StreamGroup("first", "film", "movie", listOf(StreamDescriptor("first", buildJsonObject { put("url", "https://example.test/a") })), false)
        val directB = StreamGroup("second", "film", "movie", listOf(StreamDescriptor("second", buildJsonObject { put("url", "https://example.test/b") })), false)
        assertEquals(listOf(directA, directB, notice), prioritizeStreamGroups(listOf(notice, directA, directB)))
    }
}
