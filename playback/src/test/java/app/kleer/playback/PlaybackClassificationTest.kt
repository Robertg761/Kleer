package app.kleer.playback

import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import org.junit.Assert.*
import org.junit.Test

class PlaybackClassificationTest {
    @Test fun httpStatusesMapToActionableFailures() {
        for (status in listOf(401, 403, 404, 410)) assertEquals(ErrorDecision(PlaybackFailure.EXPIRED, ErrorRecovery.NONE),
            classifyPlaybackError(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, status))
        for (status in listOf(429, 500, 502, 503, 504, 522)) assertEquals(ErrorRecovery.REPREPARE,
            classifyPlaybackError(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, status).recovery)
        assertEquals(PlaybackFailure.SOURCE, classifyPlaybackError(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 416).failure)
    }

    @Test fun liveSegmentsThatRotatedOutRejoinTheEdge() {
        assertEquals(ErrorDecision(PlaybackFailure.EXPIRED, ErrorRecovery.LIVE_EDGE),
            classifyPlaybackError(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 404, live = true))
        assertEquals(ErrorRecovery.LIVE_EDGE, classifyPlaybackError(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 410, live = true).recovery)
        assertEquals(ErrorRecovery.NONE, classifyPlaybackError(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 403, live = true).recovery)
    }

    @Test fun errorCodesMapToRecoveryAndMessages() {
        assertEquals(ErrorRecovery.LIVE_EDGE, classifyPlaybackError(PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW, null).recovery)
        assertEquals(ErrorDecision(PlaybackFailure.NETWORK, ErrorRecovery.REPREPARE),
            classifyPlaybackError(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, null))
        assertEquals(PlaybackFailure.CLEARTEXT_BLOCKED, classifyPlaybackError(PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED, null).failure)
        assertEquals(PlaybackFailure.FORMAT, classifyPlaybackError(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED, null).failure)
        assertEquals(ErrorDecision(PlaybackFailure.CODEC, ErrorRecovery.REPREPARE),
            classifyPlaybackError(PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED, null))
        assertEquals(ErrorDecision(PlaybackFailure.CODEC, ErrorRecovery.NONE),
            classifyPlaybackError(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED, null))
        assertEquals(PlaybackFailure.AUDIO_OUTPUT, classifyPlaybackError(PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED, null).failure)
        assertEquals(PlaybackFailure.PROTECTED, classifyPlaybackError(PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED, null).failure)
        assertEquals(PlaybackFailure.SOURCE, classifyPlaybackError(PlaybackException.ERROR_CODE_UNSPECIFIED, null).failure)
    }

    @Test fun aFileThatReadsAsDamagedIsReopenedOnlyIfItWasPlaying() {
        for (code in listOf(PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED, PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED)) {
            assertEquals(ErrorDecision(PlaybackFailure.SOURCE, ErrorRecovery.NONE), classifyPlaybackError(code, null))
            assertEquals(ErrorDecision(PlaybackFailure.SOURCE, ErrorRecovery.REPREPARE), classifyPlaybackError(code, null, played = true))
        }
    }

    @Test fun aDeadLinkAnswerGetsItsQuickRetriesWhateverCameBefore() {
        var now = 0L
        var playing = false
        val retries = ExpiredLinkRetries({ playing }, { now })
        // Starting: one quick try (the resolver hands out a fresh link), then the answer stands.
        assertEquals(250L, retries.nextDelayMs())
        assertNull(retries.nextDelayMs())
        // A separate incident later starts again.
        now += 31_000
        assertEquals(250L, retries.nextDelayMs())
        // A source that was playing gets three tries spread over a few seconds.
        now += 31_000; playing = true
        assertEquals(listOf(250L, 2_000L, 4_000L, null), List(4) { retries.nextDelayMs() })
    }

    @Test fun aNameThatStopsResolvingIsPassingTroubleButABadCertificateIsNot() {
        assertTrue(isPassingTransportFailure(PlaybackFailure.HOST_NOT_FOUND, java.net.UnknownHostException("cdn")))
        assertTrue(isPassingTransportFailure(PlaybackFailure.SECURE_CONNECTION, javax.net.ssl.SSLHandshakeException("reset")))
        assertFalse(isPassingTransportFailure(PlaybackFailure.SECURE_CONNECTION,
            javax.net.ssl.SSLHandshakeException("bad").apply { initCause(java.security.cert.CertificateException("expired")) }))
        assertFalse(isPassingTransportFailure(PlaybackFailure.NOT_MEDIA, java.io.IOException()))
        assertFalse(isPassingTransportFailure(PlaybackFailure.CLEARTEXT_BLOCKED, java.io.IOException()))
    }

    @Test fun recoveryBudgetBacksOffResetsAndHonoursLimits() {
        val budget = RecoveryBudget(maxAttempts = 3, resetAfterMs = 60_000)
        assertEquals(500L, budget.nextDelayMs(0))
        assertEquals(2_000L, budget.nextDelayMs(1_000))
        assertNull("online server faults get one extra attempt", budget.nextDelayMs(2_000, limit = 1))
        assertEquals(5_000L, budget.nextDelayMs(3_000))
        assertNull(budget.nextDelayMs(4_000))
        assertEquals("a later, unrelated incident starts over", 500L, budget.nextDelayMs(70_000))
    }

    @Test fun loadRetryBackoffAndRetryAfter() {
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 8_000L), (1..5).map(::backoffMs))
        assertEquals(3_000L, retryAfterMs(listOf("3")))
        assertEquals(15_000L, retryAfterMs(listOf("3600")))
        assertNull(retryAfterMs(listOf("Wed, 21 Oct 2015 07:28:00 GMT")))
        assertNull(retryAfterMs(null))
    }

    @Test fun restartThresholdCoversCreditsAndShorterSources() {
        assertFalse(shouldRestartFrom(0, 7_200_000))
        assertFalse(shouldRestartFrom(3_600_000, 7_200_000))
        assertTrue(shouldRestartFrom(7_000_000, 7_200_000)) // last 3.3 minutes of a 2 h film
        assertFalse(shouldRestartFrom(6_800_000, 7_200_000))
        assertTrue(shouldRestartFrom(7_300_000, 7_200_000)) // beyond a shorter source's end
        assertTrue(shouldRestartFrom(1_300_000, 1_320_000)) // last 20 s of a 22 min episode
        assertFalse(shouldRestartFrom(1_250_000, 1_320_000))
        assertTrue(shouldRestartFrom(55_000, 60_000)) // ten-second minimum on short clips
    }

    @Test fun containerHintsAndSniffing() {
        assertEquals(StreamContainer.HLS, containerFromHints("https://cdn.test/live/master.m3u8?token=x", null, null))
        assertEquals(StreamContainer.DASH, containerFromHints("https://cdn.test/a/manifest.mpd", null, null))
        assertEquals(StreamContainer.SMOOTH, containerFromHints("https://cdn.test/v.ism/Manifest", null, null))
        assertEquals(StreamContainer.PROGRESSIVE, containerFromHints("https://cdn.test/d/ABC/Movie.2020.mkv", null, null))
        assertEquals(StreamContainer.HLS, containerFromHints("https://proxy.test/stream/abc", "application/vnd.apple.mpegurl", null))
        assertEquals(StreamContainer.HLS, containerFromHints("https://proxy.test/play?id=1&format=m3u8", null, null))
        assertEquals(StreamContainer.PROGRESSIVE, containerFromHints("https://debrid.test/dl/token", null, "Movie.2020.1080p.mkv"))
        assertNull(containerFromHints("https://debrid.test/dl/token", null, null))
        assertEquals(StreamContainer.HLS, containerFromResponse("application/octet-stream", "#EXTM3U\n#EXT-X-VERSION:3".toByteArray()))
        assertEquals(StreamContainer.HLS, containerFromResponse("audio/x-mpegurl; charset=utf-8", ByteArray(0)))
        assertEquals(StreamContainer.DASH, containerFromResponse("text/xml", "<?xml version=\"1.0\"?>\n<MPD xmlns=\"urn:mpeg:dash\">".toByteArray()))
        assertEquals(StreamContainer.PROGRESSIVE, containerFromResponse("video/x-matroska", byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())))
    }

    @Test fun trackLabelsDescribeLanguageChannelsCodecAndRoles() {
        val english51 = TrackDescription(TrackKind.AUDIO, language = "en", sampleMimeType = "audio/eac3", codecs = "ec+3", channelCount = 6)
        assertEquals("English · 5.1 · Dolby Atmos", trackLabel(english51, java.util.Locale.ENGLISH))
        val commentary = TrackDescription(TrackKind.AUDIO, language = "eng", label = "Director's commentary",
            sampleMimeType = "audio/mp4a-latm", channelCount = 2, commentary = true)
        assertEquals("English · Stereo · AAC · Commentary · Director's commentary", trackLabel(commentary, java.util.Locale.ENGLISH))
        val forced = TrackDescription(TrackKind.TEXT, language = "en", label = "Forced", forced = true, sampleMimeType = "application/x-subrip")
        assertEquals("English · Forced", trackLabel(forced, java.util.Locale.ENGLISH))
        // A container label that repeats the language and the role adds nothing; one that says more is kept.
        fun french(label: String) = trackLabel(TrackDescription(TrackKind.TEXT, language = "fr", label = label, forced = true,
            sampleMimeType = "application/x-subrip"), java.util.Locale.ENGLISH)
        assertEquals("French · Forced", french("French (Forced)"))
        assertEquals("French · Forced", french("French Forced"))
        assertEquals("French · Forced · Signs & songs", french("Signs & songs"))
        // "Full" on the other French track is what tells the two apart, so it is kept.
        assertEquals("French · French Full", trackLabel(TrackDescription(TrackKind.TEXT, language = "fr", label = "French Full",
            sampleMimeType = "application/x-subrip"), java.util.Locale.ENGLISH))
        val pgs = TrackDescription(TrackKind.TEXT, language = "fr", sampleMimeType = "application/pgs")
        assertEquals("French · PGS", trackLabel(pgs, java.util.Locale.ENGLISH))
        assertEquals("Unknown language", trackLabel(TrackDescription(TrackKind.TEXT), java.util.Locale.ENGLISH))
        assertEquals("Closed captions (if broadcast)", trackLabel(TrackDescription(TrackKind.TEXT, sampleMimeType = "application/cea-608"), java.util.Locale.ENGLISH))
        val scope = TrackDescription(TrackKind.VIDEO, width = 1920, height = 800, bitrate = 5_200_000, sampleMimeType = "video/hevc", hdr = "HDR10")
        assertEquals("1080p · HDR10 · HEVC · 5.2 Mbps", trackLabel(scope, java.util.Locale.ENGLISH))
        assertEquals(listOf("English (1)", "French", "English (2)"), disambiguateLabels(listOf("English", "French", "English")))
        assertEquals("DTS-HD", codecDisplayName("audio/vnd.dts.hd"))
        // Blu-ray placeholder tracks name the codec they carry; other unknown tracks stay unnamed.
        assertEquals("PCM", codecDisplayName(BD_PLACEHOLDER_MIME, MimeTypes.AUDIO_RAW))
        assertEquals("VC-1", codecDisplayName(BD_PLACEHOLDER_MIME, MimeTypes.VIDEO_VC1))
        assertEquals("DTS-HD", codecDisplayName(BD_PLACEHOLDER_MIME, MimeTypes.AUDIO_DTS_EXPRESS))
        assertNull(codecDisplayName(BD_PLACEHOLDER_MIME))
        assertNull(codecDisplayName(BD_PLACEHOLDER_MIME, BD_PLACEHOLDER_MIME))
        assertEquals("Dolby TrueHD", codecDisplayName("audio/x-unknown", "audio/true-hd"))
        assertEquals("VC-1", codecDisplayName("video/x-unknown", "video/wvc1"))
        assertEquals("DTS-HD", codecDisplayName("audio/x-unknown", "audio/vnd.dts.hd;profile=lbr"))
        assertNull(codecDisplayName("audio/x-unknown"))
        assertNull(codecDisplayName("audio/x-unknown", "mp4a.40.2"))
        assertNull(codecDisplayName("audio/x-unknown", "audio/x-unknown"))
        // An unsupported video group is reported for a video MIME or a placeholder, not for a group naming no codec.
        assertTrue(warnsAsUnsupportedVideo(MimeTypes.VIDEO_H265)); assertTrue(warnsAsUnsupportedVideo(BD_PLACEHOLDER_MIME))
        assertFalse(warnsAsUnsupportedVideo(null)); assertFalse(warnsAsUnsupportedVideo(MimeTypes.APPLICATION_M3U8))
        assertEquals("4K", resolutionDescription(3840, 1600))
    }

    @Test fun subtitlesParsedDuringExtractionKeepTheirCodecLabel() {
        fun label(codecs: String?, mime: String = MEDIA3_CUES_MIME_TYPE) =
            trackLabel(TrackDescription(TrackKind.TEXT, language = "fr", sampleMimeType = mime, codecs = codecs), java.util.Locale.ENGLISH)
        assertEquals("French · PGS", label("application/pgs"))
        assertEquals("French · VobSub", label("application/vobsub"))
        assertEquals("French · DVB", label("application/dvbsubs"))
        assertEquals("French · PGS", label("application/pgs", mime = "APPLICATION/X-MEDIA3-CUES"))
        // Text formats get no suffix, transcoded or not.
        assertEquals("French", label("application/x-subrip"))
        assertEquals("French", label("text/x-ssa"))
        assertEquals("French", label(null))
        assertEquals("French", label("application/x-subrip", mime = "application/x-subrip"))
        // Outside transcoding, codecs are not a subtitle format and must not be read as one.
        assertEquals("French", label("application/pgs", mime = "text/vtt"))
        assertEquals("Closed captions (if broadcast)", trackLabel(TrackDescription(TrackKind.TEXT, sampleMimeType = "application/cea-708",
            codecs = "application/pgs"), java.util.Locale.ENGLISH))
        assertEquals("English · CC", trackLabel(TrackDescription(TrackKind.TEXT, language = "en", sampleMimeType = "application/cea-608"),
            java.util.Locale.ENGLISH))
    }

    @Test fun certificateProblemsAreRecognisedThroughWrappers() {
        val wrapped = java.io.IOException(javax.net.ssl.SSLHandshakeException("x").apply { initCause(java.security.cert.CertificateException("expired")) })
        assertTrue(isCertificateProblem(wrapped))
        assertFalse(isCertificateProblem(java.io.IOException(javax.net.ssl.SSLHandshakeException("connection reset"))))
        assertEquals(PlaybackFailure.HOST_NOT_FOUND, transportFailure(java.io.IOException(java.net.UnknownHostException("cdn")), online = true))
        assertNull(transportFailure(java.io.IOException(java.net.UnknownHostException("cdn")), online = false))
    }
    @Test fun aDecoderThatFailsAfterPlayingIsReopenedButOneThatNeverPlayedIsNot() {
        for (code in listOf(PlaybackException.ERROR_CODE_DECODING_FAILED, PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)) {
            assertEquals(ErrorDecision(PlaybackFailure.CODEC, ErrorRecovery.NONE), classifyPlaybackError(code, null))
            assertEquals(ErrorDecision(PlaybackFailure.CODEC, ErrorRecovery.REPREPARE), classifyPlaybackError(code, null, played = true))
        }
        assertEquals(ErrorDecision(PlaybackFailure.CODEC, ErrorRecovery.NONE),
            classifyPlaybackError(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED, null, played = true))
    }

    @Test fun passthroughComesBackWhenTheAudioOutputsChange() {
        AudioOutputPolicy.reset()
        try {
            assertFalse(AudioOutputPolicy.passthroughDisabled)
            AudioOutputPolicy.outputsChanged(setOf("9:1"))
            assertFalse(AudioOutputPolicy.passthroughDisabled)
            AudioOutputPolicy.disable(setOf("9:1", "2:3"))
            // The report that follows registration repeats the same outputs.
            AudioOutputPolicy.outputsChanged(setOf("2:3", "9:1"))
            assertTrue(AudioOutputPolicy.passthroughDisabled)
            // The receiver went away (and may come back under a new id).
            AudioOutputPolicy.outputsChanged(setOf("2:3"))
            assertFalse(AudioOutputPolicy.passthroughDisabled)
        } finally { AudioOutputPolicy.reset() }
    }
    @Test fun bufferGrowsOnlyWhereTheHeapAllowsIt() {
        val mb = 1024L * 1024
        assertNull(bufferTargetBytes(256 * mb))
        assertNull(bufferTargetBytes(384 * mb))
        assertEquals((204 * mb).toInt() / 1, bufferTargetBytes(512 * mb)!!.toLong().let { (it / mb * mb).toInt() })
        assertEquals((320 * mb).toInt(), bufferTargetBytes(1024 * mb))
    }
    @Test fun narrationAndCommentaryGiveWayToAnOrdinaryTrackOfTheSameLanguage() {
        fun audio(language: String, label: String?, channels: Int = 6, mime: String = "audio/ac3", described: Boolean = false) =
            TrackDescription(TrackKind.AUDIO, language = language, label = label, sampleMimeType = mime, channelCount = channels, describesVideo = described)
        // A disc rip: the device plays Dolby Digital natively, so Media3 lands on the narrated English track.
        val disc = listOf(audio("ru", "DUB-Blu-ray 4K"), audio("en", "Original + Audiodescription"),
            audio("ru", "DUB DTS-HD MA", mime = "audio/vnd.dts.hd"), audio("en", "Original", mime = "audio/vnd.dts.hd"))
        assertEquals(3, ordinaryAudioInstead(disc, selected = 1))
        assertNull("an ordinary track is left alone", ordinaryAudioInstead(disc, selected = 3))
        assertNull(ordinaryAudioInstead(disc, selected = 0))
        // Flags count as much as names, the fullest ordinary track wins, and another language is never substituted.
        val flagged = listOf(audio("en", null, described = true), audio("en", "Stereo", channels = 2), audio("en", "Surround", channels = 6), audio("fr", "VF", channels = 8))
        assertEquals(2, ordinaryAudioInstead(flagged, selected = 0))
        assertNull(ordinaryAudioInstead(listOf(audio("en", "Director's Commentary"), audio("fr", "VF")), selected = 0))
        assertNull(ordinaryAudioInstead(emptyList(), selected = -1))
        assertTrue(isSecondaryAudio(audio("en", "Commentary with Christopher Nolan")))
        assertFalse(isSecondaryAudio(audio("en", "Original")))
        assertFalse(isSecondaryAudio(audio("en", "AD-free 5.1")))
    }
    @Test fun aCommentaryWithNothingOrdinaryInItsLanguageGivesWayToTheMainTrack() {
        fun audio(language: String, label: String?, default: Boolean = false) =
            TrackDescription(TrackKind.AUDIO, language = language, label = label, sampleMimeType = "audio/ac3", channelCount = 6, default = default)
        // A French film whose only English track is its director talking, on a device set to English.
        assertEquals(1, mainAudioInstead(listOf(audio("en", "Director's Commentary"), audio("fr", "VF")), selected = 0))
        // The track the file marks as its own comes before one that merely comes first.
        assertEquals(2, mainAudioInstead(listOf(audio("en", "Commentary"), audio("it", "Italiano"), audio("fr", "VO", default = true)), selected = 0))
        // The same language still wins, and an ordinary choice is left alone.
        assertEquals(2, mainAudioInstead(listOf(audio("en", "Commentary"), audio("fr", "VF", default = true), audio("en", "English")), selected = 0))
        assertNull(mainAudioInstead(listOf(audio("en", "English"), audio("de", "Deutsch", default = true)), selected = 0))
        assertNull("nothing ordinary to play", mainAudioInstead(listOf(audio("en", "Commentary")), selected = 0))
        assertNull(mainAudioInstead(emptyList(), selected = -1))
    }
    @Test fun aSubtitleShownOnlyBecauseTheFileMarksItIsDroppedWhenTheViewerCannotReadIt() {
        fun text(language: String?, default: Boolean = false, forced: Boolean = false) =
            TrackDescription(TrackKind.TEXT, language = language, sampleMimeType = "application/x-subrip", default = default, forced = forced)
        val device = listOf("en-CA")
        // A Japanese release of an American series: English sound, Japanese subtitles marked as the default.
        assertEquals(-1, readableSubtitleInstead(listOf(text("jpn", default = true)), 0, "eng", device))
        assertEquals(-1, readableSubtitleInstead(listOf(text("ja", default = true), text("en")), 0, "en", device))
        // A default track the viewer does read takes its place when the file has one.
        assertEquals(1, readableSubtitleInstead(listOf(text("ja", default = true), text("eng", default = true)), 0, "en", device))
        // Left alone: a language the viewer reads, picked for subtitles or for audio, or none stated at all.
        assertNull(readableSubtitleInstead(listOf(text("eng", default = true)), 0, "ja", device))
        assertNull(readableSubtitleInstead(listOf(text("ja", default = true)), 0, "en", listOf("ja", "en-CA")))
        assertNull(readableSubtitleInstead(listOf(text(null, default = true)), 0, "en", device))
        assertNull(readableSubtitleInstead(listOf(text("und", default = true)), 0, "en", device))
        // Signs and songs for the language being spoken stay, whatever it is.
        assertNull(readableSubtitleInstead(listOf(text("ja", forced = true)), 0, "jpn", device))
        assertEquals(-1, readableSubtitleInstead(listOf(text("ja", forced = true, default = true)), 0, "en", device))
        // Nothing selected, or nothing known about the viewer: nothing to correct.
        assertNull(readableSubtitleInstead(listOf(text("ja", default = true)), -1, "en", device))
        assertNull(readableSubtitleInstead(listOf(text("ja", default = true)), 0, "en", emptyList()))
    }
    @Test fun theDevicesLanguagesAreAskedForUntilTheViewerChoosesOne() {
        // A German release of an English show marks its dub as the default track; the device's language outranks that mark.
        assertEquals(listOf("en-ca", "fr-ca"), preferredAudioLanguages(null, listOf("en-CA", "fr_CA", "en-ca")))
        assertEquals(listOf("de"), preferredAudioLanguages("de", listOf("en-CA")))
        assertEquals(listOf("en-us"), preferredAudioLanguages("not a language", listOf("en-US")))
        assertEquals(emptyList<String>(), preferredAudioLanguages(null, listOf("und", "")))
    }
    @Test fun aConnectionLeftUnreadTooLongIsNotTrusted() {
        var now = 1_000L
        val guard = StaleConnectionGuard(maxIdleMs = 30_000) { now }
        assertFalse("nothing is open yet", guard.stale())
        guard.touched()
        now += 30_000; assertFalse(guard.stale())
        now += 1; assertTrue("a pause, or a full buffer, outlasted what the server tolerates", guard.stale())
        guard.touched(); assertFalse(guard.stale())
        // Steady reading never trips it, however long the film.
        repeat(1_000) { now += 20_000; assertFalse(guard.stale()); guard.touched() }
    }
}
