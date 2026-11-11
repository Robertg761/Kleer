package app.kleer.playback

import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import org.junit.Assert.*
import org.junit.Test

class DolbyVisionFallbackTest {
    @Test fun profilesComeFromTheCodecsString() {
        assertEquals(7, dolbyVisionProfile("dvhe.07.06"))
        assertEquals(8, dolbyVisionProfile("dvh1.08.06"))
        assertEquals(10, dolbyVisionProfile("dav1.10.09"))
        assertNull(dolbyVisionProfile("hvc1.2.4.L153.B0"))
        assertNull(dolbyVisionProfile("dvhe"))
        assertNull(dolbyVisionProfile(null))
    }

    @Test fun baseLayersExistOnlyForBackwardCompatibleProfiles() {
        assertEquals(MimeTypes.VIDEO_H265, dolbyVisionBaseLayerMime("dvhe.07.06"))
        assertEquals(MimeTypes.VIDEO_H265, dolbyVisionBaseLayerMime("dvh1.08.06"))
        assertEquals(MimeTypes.VIDEO_H265, dolbyVisionBaseLayerMime("dvhe.04.06"))
        assertEquals(MimeTypes.VIDEO_H264, dolbyVisionBaseLayerMime("dvav.09.05"))
        assertEquals(MimeTypes.VIDEO_AV1, dolbyVisionBaseLayerMime("dav1.10.09"))
        assertNull(dolbyVisionBaseLayerMime("dvhe.05.06"))
        assertNull(dolbyVisionBaseLayerMime("dvav.07.06"))
    }

    @Test fun media3sOwnProfile8And9NamesAreRecognised() {
        // Media3 1.5.1 DolbyVisionConfig: profile 8 is hev1.08.LL and profile 9 avc3.09.LL, not dvhe/dvav.
        assertEquals(8, dolbyVisionProfile("hev1.08.06"))
        assertEquals(MimeTypes.VIDEO_H265, dolbyVisionBaseLayerMime("hev1.08.06"))
        assertEquals(MimeTypes.VIDEO_H265, dolbyVisionBaseLayerMime("hev1.08.10"))
        assertEquals(MimeTypes.VIDEO_H264, dolbyVisionBaseLayerMime("avc3.09.05"))
        assertTrue(canRetryOnDolbyVisionBaseLayer(true, PlaybackException.ERROR_CODE_DECODING_FAILED,
            MimeTypes.VIDEO_DOLBY_VISION, "hev1.08.06"))
        assertNull(dolbyVisionBaseLayerMime("hev1.05.06"))
    }

    @Test fun theBaseLayerIsUsedOnlyWhenNoDecoderDeclaresTheProfileOrOneFailed() {
        assertEquals(MimeTypes.VIDEO_H265, dolbyVisionBaseLayerChoice("dvhe.07.06", deviceDecodesProfile = false, forced = false))
        assertNull(dolbyVisionBaseLayerChoice("dvh1.08.06", deviceDecodesProfile = true, forced = false))
        assertEquals(MimeTypes.VIDEO_H265, dolbyVisionBaseLayerChoice("dvh1.08.06", deviceDecodesProfile = true, forced = true))
        assertNull(dolbyVisionBaseLayerChoice("dvhe.05.06", deviceDecodesProfile = false, forced = true))
    }

    @Test fun rememberedFailuresArePerProfileAndPerFirmware() {
        val stored = DolbyVisionMemory.format("google/kirkwood:14/A", setOf(8, 7))
        assertEquals(setOf(7, 8), DolbyVisionMemory.parse(stored, "google/kirkwood:14/A"))
        // A firmware update gets a fresh try, and nothing (or the old whole-device value) means nothing is known.
        assertEquals(emptySet<Int>(), DolbyVisionMemory.parse(stored, "google/kirkwood:14/B"))
        assertEquals(emptySet<Int>(), DolbyVisionMemory.parse(null, "google/kirkwood:14/A"))
        assertEquals(emptySet<Int>(), DolbyVisionMemory.parse("google/kirkwood:14/A", "google/kirkwood:14/A"))
        assertEquals(emptySet<Int>(), DolbyVisionMemory.parse(DolbyVisionMemory.format("google/kirkwood:14/A", emptySet()), "google/kirkwood:14/A"))
    }

    @Test fun theCodecADolbyVisionStringIsWrittenFor() {
        assertEquals(MimeTypes.VIDEO_H265, dolbyVisionCodecMime("hev1.08.10"))
        assertEquals(MimeTypes.VIDEO_H265, dolbyVisionCodecMime("dvhe.05.06"))
        assertEquals(MimeTypes.VIDEO_H264, dolbyVisionCodecMime("avc3.09.05"))
        assertEquals(MimeTypes.VIDEO_AV1, dolbyVisionCodecMime("dav1.10.09"))
        assertNull(dolbyVisionCodecMime("vp09.00.10.08"))
        assertNull(dolbyVisionCodecMime(null))
    }

    @Test fun onlyDecoderFailuresOfAFallibleDolbyVisionTrackRetry() {
        val decoding = PlaybackException.ERROR_CODE_DECODING_FAILED
        val dv = MimeTypes.VIDEO_DOLBY_VISION
        assertTrue(canRetryOnDolbyVisionBaseLayer(true, decoding, dv, "dvhe.07.06"))
        assertTrue(canRetryOnDolbyVisionBaseLayer(true, PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, dv, "dvh1.08.06"))
        assertFalse(canRetryOnDolbyVisionBaseLayer(true, decoding, dv, "dvhe.05.06"))
        assertFalse(canRetryOnDolbyVisionBaseLayer(true, decoding, MimeTypes.VIDEO_H265, "hvc1.2.4.L153.B0"))
        assertFalse(canRetryOnDolbyVisionBaseLayer(true, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, dv, "dvhe.07.06"))
        assertFalse(canRetryOnDolbyVisionBaseLayer(false, decoding, dv, "dvhe.07.06"))
        assertFalse(canRetryOnDolbyVisionBaseLayer(IllegalStateException("not a player error")))
    }
}
