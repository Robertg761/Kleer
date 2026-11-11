package app.kleer.playback

import app.kleer.core.StreamDescriptor
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class StreamCompatibilityTest {
    private fun stream(name: String, title: String = "", binge: String? = null) = StreamDescriptor("a", buildJsonObject {
        put("name", name); put("title", title); put("url", "https://x.test/v.mkv")
        if (binge != null) put("behaviorHints", buildJsonObject { put("bingeGroup", binge) })
    })
    private val phone = DeviceVideoSupport(dolbyVision = false, hevc = true, hevcMain10 = true, av1 = false)

    @Test fun releaseTagsAreParsed() {
        val dvOnly = streamTraitsFromText("Torrentio 4k DV | Movie.2023.2160p.WEB-DL.DV.H.265")
        assertTrue(dvOnly.dolbyVision); assertTrue(dvOnly.dolbyVisionOnly); assertTrue(dvOnly.hevc)
        val hybrid = streamTraitsFromText("Movie 2160p UHD BluRay REMUX DV HDR10 HEVC TrueHD Atmos")
        assertTrue(hybrid.dolbyVision); assertFalse(hybrid.dolbyVisionOnly); assertTrue(hybrid.tenBit)
        assertTrue(streamTraitsFromText("Show S01E01 1080p AV1 Opus").av1)
        assertFalse(streamTraitsFromText("Movie 1080p DVDRip x264").dolbyVision)
        assertTrue(streamTraitsFromText("Movie 1080p 10bit x265").let { it.hevc && it.tenBit })
    }

    @Test fun notesWarnOnlyAboutWhatThisDeviceLacks() {
        assertNotNull(compatibilityNote(streamTraitsFromText("2160p DV WEB-DL"), phone))
        assertNull(compatibilityNote(streamTraitsFromText("2160p DV HDR10 REMUX"), phone))
        assertNotNull(compatibilityNote(streamTraitsFromText("1080p AV1"), phone))
        assertNull(compatibilityNote(streamTraitsFromText("1080p AV1"), DeviceVideoSupport.Permissive))
        assertNotNull(compatibilityNote(streamTraitsFromText("1080p 10bit x265"), phone.copy(hevcMain10 = false)))
        assertNull(compatibilityNote(streamTraitsFromText("1080p x264"), phone))
    }

    @Test fun fullDiscReleasesAreFlaggedAndQuickResumePrefersARemux() {
        val note = "Blu-ray disc folder · audio and languages may be limited"
        assertEquals(note, compatibilityNote(streamTraitsFromText("Movie 2160p COMPLETE UHD BLURAY"), DeviceVideoSupport.Permissive))
        assertEquals(note, compatibilityNote(streamTraitsFromText("Movie.2010.COMPLETE.BLURAY-GRP"), DeviceVideoSupport.Permissive))
        assertEquals(note, compatibilityNote(streamTraitsFromText("Movie 1080p BDMV BD50"), DeviceVideoSupport.Permissive))
        assertEquals(note, compatibilityNote(streamTraitsFromText("Movie Complete Blu-ray AVC DTS-HD"), DeviceVideoSupport.Permissive))
        assertNull(compatibilityNote(streamTraitsFromText("Movie BluRay REMUX 2160p"), DeviceVideoSupport.Permissive))
        assertNull(compatibilityNote(streamTraitsFromText("Movie 1080p BluRay x264 complete series"), DeviceVideoSupport.Permissive))
        // A device limit is the more useful note when both apply.
        assertEquals("AV1 video · not supported by this device", compatibilityNote(streamTraitsFromText("BDMV AV1"), phone))
        val disc = stream("Movie 2160p COMPLETE UHD BLURAY")
        val remux = stream("Movie 2160p BluRay REMUX HDR10")
        val compatible = { s: StreamDescriptor -> compatibilityNote(streamTraits(s), DeviceVideoSupport.Permissive) == null }
        assertSame(remux, chooseStream(listOf(disc, remux), { it }, null, compatible))
    }

    @Test fun chooseKeepsBingeGroupThenCompatibilityThenProviderOrder() {
        val dv = stream("4k DV", binge = "torrentio|4k|DV")
        val hdr = stream("4k HDR", binge = "torrentio|4k|HDR")
        val fullHd = stream("1080p", binge = "torrentio|1080p")
        val compatible = { s: StreamDescriptor -> compatibilityNote(streamTraits(s), phone) == null }
        assertSame(hdr, chooseStream(listOf(dv, hdr, fullHd), { it }, null, compatible))
        assertSame(fullHd, chooseStream(listOf(dv, hdr, fullHd), { it }, "torrentio|1080p", compatible))
        assertSame(hdr, chooseStream(listOf(dv, hdr, fullHd), { it }, "torrentio|4k|DV", compatible)) // same group undecodable
        assertSame(dv, chooseStream(listOf(dv), { it }, null, compatible)) // nothing better: keep provider's first
        assertNull(chooseStream(emptyList<StreamDescriptor>(), { it }, null, compatible))
        assertEquals("torrentio|4k|DV", streamBingeGroup(dv))
    }
    @Test fun oneVideoFileNamedAfterItsDiscIsNotADiscFolder() {
        fun named(filename: String) = streamTraits(StreamDescriptor("a", buildJsonObject {
            put("name", "[RD⚡] Comet 2160p"); put("url", "https://x.test/v")
            put("description", "📄 $filename"); put("behaviorHints", buildJsonObject { put("filename", filename) })
        }))
        assertFalse(named("Film_2014_COMPLETE_BLURAY_2160p_HDR_DTS-HD MA 5_1 Retail.mkv").discRelease)
        assertTrue(named("Film.2014.COMPLETE.UHD.BLURAY-GRP").discRelease)
        assertTrue(named("BDMV/STREAM/00800.m2ts").discRelease)
        assertTrue(isSingleVideoFile("a.MKV")); assertFalse(isSingleVideoFile("a.m2ts")); assertFalse(isSingleVideoFile("folder"))
    }
}
