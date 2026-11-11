package app.kleer.browse

import app.kleer.core.StreamDescriptor
import app.kleer.core.StreamGroup
import app.kleer.playback.PlaybackFailure
import app.kleer.playback.SourceChoice
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Which source stands in for one that could not be played. */
class AlternativeSourcesTest {
    private fun stream(name: String, description: String, file: String? = null, url: Boolean = true, addon: String = "comet") =
        StreamDescriptor(addon, buildJsonObject {
            put("name", name); put("description", description)
            if (url) put("url", "https://resolver.test/$name/${description.hashCode()}") else put("infoHash", "0123456789012345678901234567890123456789")
            if (file != null) putJsonObject("behaviorHints") { put("filename", file); put("videoSize", "1000") }
        })
    private fun group(vararg streams: StreamDescriptor) = listOf(StreamGroup("comet", "tt1", "movie", streams.toList(), false))

    private val remux = stream("[RD⚡] 2160p", "Film 2160p UHD BluRay REMUX HDR HEVC ⚡ 60 GB", "film.remux.mkv")
    private val web4k = stream("[RD⚡] 2160p", "Film 2160p WEB-DL HEVC ⚡ 18 GB", "film.web.2160.mkv")
    private val hd = stream("[RD⚡] 1080p", "Film 1080p WEB-DL ⚡ 6 GB", "film.1080.mkv")
    private val sd = stream("[RD⚡] 720p", "Film 720p WEB-DL ⚡ 2 GB", "film.720.mkv")
    private val download = stream("[RD⬇] 2160p", "Film 2160p BluRay ⬇ 40 GB", "film.other.mkv")
    private val torrent = stream("Torrent 1080p", "Film 1080p 👤 500", url = false)
    private val cam = stream("[RD⚡] 1080p", "Film 1080p HDCAM ⚡ 3 GB", "film.cam.mkv")

    @Test fun theSourcePlayChoseIsFollowedByTheNextBest() {
        val groups = group(sd, hd, web4k, remux, download, torrent, cam)
        assertSame(remux, rankedSources(groups).first().stream)
        val second = alternativeSource(groups, remux, emptyList(), PlaybackFailure.EXPIRED)!!.stream
        assertSame(web4k, second)
        val third = alternativeSource(groups, web4k, listOf(remux), PlaybackFailure.EXPIRED)!!.stream
        assertSame(hd, third)
        assertSame(sd, alternativeSource(groups, hd, listOf(remux, web4k), PlaybackFailure.EXPIRED)!!.stream)
        // Then nothing: a download, a torrent and a cinema recording are never started in a working source's place.
        assertNull(alternativeSource(groups, sd, listOf(remux, web4k, hd), PlaybackFailure.EXPIRED))
    }

    @Test fun aSourceTheViewerPickedIsFollowedByOnesBelowItBeforeLargerOnes() {
        val groups = group(sd, hd, web4k, remux)
        assertSame(sd, alternativeSource(groups, hd, emptyList(), PlaybackFailure.NETWORK)!!.stream)
        // Below it is used up: the ones above come round.
        assertSame(remux, alternativeSource(groups, sd, listOf(hd), PlaybackFailure.NETWORK)!!.stream)
    }

    @Test fun theSameFileListedAgainIsNotTriedAgain() {
        val again = stream("[TB⚡] 2160p", "Film 2160p UHD BluRay REMUX HDR HEVC ⚡ 60 GB", "film.remux.mkv", addon = "other")
        val groups = listOf(StreamGroup("comet", "tt1", "movie", listOf(remux, hd), false),
            StreamGroup("other", "tt1", "movie", listOf(again), false))
        assertSame(hd, alternativeSource(groups, remux, emptyList(), PlaybackFailure.EXPIRED)!!.stream)
    }

    @Test fun afterADolbyVisionFailureASourceWithoutItGoesFirst() {
        val dolby = stream("[RD⚡] 2160p", "Film 2160p WEB-DL DV HEVC ⚡ 20 GB", "film.dv.mkv")
        val dolbyToo = stream("[RD⚡] 2160p", "Film 2160p WEB-DL DoVi HEVC ⚡ 19 GB", "film.dv2.mkv")
        val groups = group(dolby, dolbyToo, hd)
        assertSame(hd, alternativeSource(groups, dolby, emptyList(), PlaybackFailure.DOLBY_VISION)!!.stream)
        assertSame(dolbyToo, alternativeSource(groups, dolby, emptyList(), PlaybackFailure.CODEC)!!.stream)
    }

    @Test fun whatTheDeviceCannotDecodeAndFilesTooSmallForTheFilmAreLeftOut() {
        val sample = stream("[RD⚡] 2160p", "Film 2160p WEB-DL ⚡ 90 MB", "sample.mkv")
        val groups = group(remux, sample, web4k, hd)
        val next = alternativeSource(groups, remux, emptyList(), PlaybackFailure.CODEC, runtimeMs = 120 * 60_000L) { it !== web4k }
        assertSame(hd, next!!.stream)
    }

    @Test fun aTorrentMayFollowATorrentAndARecordingARecording() {
        val other = stream("Torrent 720p", "Film 720p 👤 80", url = false)
        val otherCam = stream("[RD⚡] 720p", "Film 720p TS ⚡ 1 GB", "film.ts.mkv")
        assertSame(other, alternativeSource(group(other, torrent), torrent, emptyList(), PlaybackFailure.TORRENT_NATIVE)!!.stream)
        assertSame(otherCam, alternativeSource(group(cam, otherCam), cam, emptyList(), PlaybackFailure.EXPIRED)!!.stream)
    }

    @Test fun onlyDownloadsAndTorrentsArePickedPatiently() {
        assertEquals(SourceChoice.PICKED, pickedChoice(remux))
        assertEquals(SourceChoice.PICKED_SLOW, pickedChoice(download))
        assertEquals(SourceChoice.PICKED_SLOW, pickedChoice(torrent))
    }
}
