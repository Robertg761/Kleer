package app.kleer.browse

import app.kleer.core.StreamDescriptor
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class StreamDisplayTest {
    @Test fun descriptiveCacheStatusDoesNotHidePlayableSource() {
        val stream = StreamDescriptor("a", buildJsonObject { put("name", "Provider A"); put("description", "Cache status: ready"); put("url", "https://example.test/video") })
        assertTrue(describeStream(stream).playable)
    }
    @Test fun explicitlyLabeledStatusVideoRemainsVisibleWithoutPlayAction() {
        val stream = StreamDescriptor("a", buildJsonObject { put("name", "Fixture Status"); put("url", "https://example.test/status") })
        assertFalse(describeStream(stream).playable)
        assertTrue(describeStream(stream).kind.contains("status"))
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
}
