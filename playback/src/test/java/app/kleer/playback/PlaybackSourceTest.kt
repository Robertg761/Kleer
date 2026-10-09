package app.kleer.playback

import app.kleer.core.StreamDescriptor
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class PlaybackSourceTest {
    private fun classify(json: String) = classifyStream(StreamDescriptor("addon", Json.parseToJsonElement(json).jsonObject))
    @Test fun nativeUrlPrecedenceDoesNotSniffMetainfoNamesOrOverrideWithHash() {
        assertEquals(PlaybackSourceKind.DIRECT, classify("""{"url":"https://example.test/movie.torrent?file=movie.torrent","infoHash":"hash","nzbUrl":"https://example.test/nzb"}"""))
        assertEquals(PlaybackSourceKind.TORRENT, classify("""{"url":"magnet:?xt=urn:btih:hash","infoHash":"other"}"""))
        assertEquals(PlaybackSourceKind.EXTERNAL, classify("""{"url":"ftp://example.test/movie.mp4","infoHash":"hash"}"""))
    }
    @Test fun typedAndOpaqueTorrentsRemainTorrentSources() {
        assertEquals(PlaybackSourceKind.TORRENT, classify("""{"infoHash":"opaque","fileIdx":7,"announce":["udp://example.test:80"]}"""))
        assertEquals(PlaybackSourceKind.TORRENT, classify("""{"infoHash":"opaque","sources":["tracker:udp://example.test:80"]}"""))
    }
    @Test fun invalidOptionalUrlDoesNotHideTorrentFallback() {
        for (url in listOf("", "relative/movie.mp4", "https://", "http://[invalid")) {
            val payload = buildJsonObject { put("url", url); put("infoHash", "0123456789012345678901234567890123456789") }
            assertEquals(PlaybackSourceKind.TORRENT, classifyStream(StreamDescriptor("addon", payload)))
        }
    }
    @Test fun paddedUnsupportedAbsoluteUrlRetainsNativePrecedence() {
        for (url in listOf(" ftp://example.test/movie.mp4 ", "\u0001custom:opaque\u001f", "f\ttp://example.test/movie.mp4", "h\tttp://example.test/movie.mp4")) {
            val payload = buildJsonObject { put("url", url); put("infoHash", "0123456789012345678901234567890123456789") }
            assertEquals(PlaybackSourceKind.EXTERNAL, classifyStream(StreamDescriptor("addon", payload)))
        }
    }
    @Test fun unsupportedAndNoticeSourcesRemainDistinct() {
        assertEquals(PlaybackSourceKind.USENET, classify("""{"nzbUrls":["https://example.test/movie.nzb"]}"""))
        assertEquals(PlaybackSourceKind.NOTICE, classify("""{"name":"Configure this addon","infoHash":null}"""))
        assertEquals(PlaybackSourceKind.EXTERNAL, classify("""{"externalUrl":"https://example.test/player"}"""))
    }
}
