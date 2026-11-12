package app.kleer.playback

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import java.lang.reflect.Modifier
import org.junit.Assert.*
import org.junit.Test

class DeclaredFrameRateTest {
    private val ntsc24 = 24000f / 1001
    // No language: Format.Builder would need TextUtils, which the JVM android.jar does not implement.
    private val video = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).setWidth(1920).setHeight(1080).build()

    @Test fun durationToRate() {
        assertEquals(ntsc24, frameRateFromDurationNs(41_708_333)!!, 1e-4f)
        assertEquals(24f, frameRateFromDurationNs(41_666_667)!!, 1e-4f)
        assertEquals(25f, frameRateFromDurationNs(40_000_000)!!, 1e-4f)
        assertEquals(30000f / 1001, frameRateFromDurationNs(33_366_667)!!, 1e-4f)
        assertEquals(50f, frameRateFromDurationNs(20_000_000)!!, 1e-4f) // field-based interlaced duration
        assertEquals(60000f / 1001, frameRateFromDurationNs(16_683_333)!!, 1e-4f)
        for (bogus in listOf(0L, -1L, 1_000_000L, 200_000_000L, Long.MAX_VALUE)) assertNull("$bogus", frameRateFromDurationNs(bogus))
    }

    @Test fun snapping() {
        assertEquals(ntsc24, snapFrameRate(23.9758f), 0f) // MP4's sampleCount / duration average
        assertEquals(23.99f, snapFrameRate(23.99f), 0f)
        assertEquals(30000f / 1001, snapFrameRate(29.97003f), 0f)
        assertEquals(25f, snapFrameRate(25.0004f), 0f)
        assertEquals(29.83f, snapFrameRate(29.83f), 0f) // VFR average
        assertEquals(59.9f, snapFrameRate(59.9f), 0f)
        assertEquals(24f, snapFrameRate(24.005f), 0f)
        assertEquals(ntsc24, snapFrameRate(23.98f), 0f)
        assertEquals(12.5f, snapFrameRate(12.5f), 0f)
        for (rate in STANDARD_FRAME_RATES) assertEquals(rate, snapFrameRate(rate), 0f)
        assertNull(standardFrameRate(Float.NaN)); assertNull(standardFrameRate(-24f)); assertNull(standardFrameRate(48f))
    }

    @Test fun displayModeIsKeptOnlyForEvenDivisors() {
        assertTrue(showsFrameRateEvenly(60f, 30f))
        assertTrue(showsFrameRateEvenly(50f, 25f))
        assertTrue(showsFrameRateEvenly(60000f / 1001, 30000f / 1001))
        assertTrue(showsFrameRateEvenly(ntsc24, ntsc24))
        assertFalse(showsFrameRateEvenly(30f, 60f)) // the held mode cannot show every frame
        assertFalse(showsFrameRateEvenly(60f, 24f))
        assertFalse(showsFrameRateEvenly(24f, ntsc24))
        assertFalse(showsFrameRateEvenly(ntsc24, 24f))
        assertFalse(showsFrameRateEvenly(60f, 60000f / 1001))
        assertFalse(showsFrameRateEvenly(Float.NaN, 24f)); assertFalse(showsFrameRateEvenly(24f, 0f))
    }

    @Test fun aSourceSwitchesModeAtMostTwice() {
        // Replays FrameRateMatcher.apply's bookkeeping over a sequence of reported rates.
        fun modes(vararg rates: Float): List<Float> {
            var held: Float? = null; var changes = 0
            return rates.map { rate -> frameRateTarget(held, changes, snapFrameRate(rate)).also { if (it != held) changes++; held = it } }
                .fold(listOf()) { modes, mode -> if (modes.lastOrNull() == mode) modes else modes + mode }
        }
        assertEquals(listOf(ntsc24), modes(23.9758f, ntsc24, 23.976f)) // MP4 average, then declared/estimated
        assertEquals(listOf(50f), modes(50f, 25f, 50f, 25f)) // adaptive ladder within one family
        assertEquals(listOf(30f, 60f), modes(30f, 60f, 30f, 60f)) // one upgrade, then the mode stays
        assertEquals(listOf(25f, 60000f / 1001), modes(25f, 59.94006f, 25f, 59.94006f, 24f)) // mixed families: no oscillation
        assertEquals(listOf(24f), modes(24f, 12f, 24f))
    }

    /** A FrameRateVote whose surface records every request (0 withdraws) and takes them while [valid]. */
    private class VotingSurface(var valid: Boolean = true) {
        val requests = mutableListOf<Float>()
        val votes = FrameRateVote<Any>(enabled = true) { rate -> if (valid) requests += rate; valid }
    }

    @Test fun aReportFromAClearedOrReplacedPlayerCannotVote() {
        val surface = VotingSurface()
        val old = Any(); val next = Any()
        surface.votes.begin(old)
        surface.votes.end() // the source switched; the old player's single report was still queued
        surface.votes.report(old, 24f)
        assertEquals(emptyList<Float>(), surface.requests)
        surface.votes.begin(next)
        surface.votes.report(old, 24f)
        assertEquals(emptyList<Float>(), surface.requests)
        surface.votes.report(next, 25f)
        assertEquals(listOf(25f), surface.requests)
        surface.votes.apply(25f) // the same rate again: no new request
        assertEquals(listOf(25f), surface.requests)
        surface.votes.end()
        surface.votes.apply(30f) // nothing plays: no vote, and the mode it left stands for the source that follows
        assertEquals(listOf(25f), surface.requests)
        assertEquals(25f, surface.votes.standing, 0f)
        surface.votes.withdraw() // nothing followed
        assertEquals(listOf(25f, 0f), surface.requests)
    }

    @Test fun theNextSourceKeepsTheModeTheLastOneLeft() {
        // An episode, then the next at the same rate: the TV is asked for the same mode again and never for its default.
        val surface = VotingSurface()
        val first = Any(); val second = Any()
        surface.votes.begin(first)
        surface.votes.apply(ntsc24)
        surface.votes.end()
        surface.votes.begin(second)
        assertEquals(listOf(ntsc24), surface.requests) // nothing withdrawn in between
        surface.votes.apply(ntsc24)
        // Asked once more: that is what stops the new player's Media3 from replacing the vote with its own.
        assertEquals(listOf(ntsc24, ntsc24), surface.requests)
        surface.votes.apply(ntsc24)
        assertEquals(listOf(ntsc24, ntsc24), surface.requests)

        // A mode that shows the next source evenly is kept (50 Hz for 25 fps); one that does not is replaced directly.
        val evenly = VotingSurface()
        evenly.votes.begin(first); evenly.votes.apply(50f); evenly.votes.end()
        evenly.votes.begin(second); evenly.votes.apply(25f)
        assertEquals(listOf(50f, 50f), evenly.requests)
        val changed = VotingSurface()
        changed.votes.begin(first); changed.votes.apply(ntsc24); changed.votes.end()
        changed.votes.begin(second); changed.votes.apply(25f)
        assertEquals(listOf(ntsc24, 25f), changed.requests) // one change of mode, not two
        // The kept mode is not one of the new source's two changes: it may still correct itself once.
        changed.votes.apply(60f)
        assertEquals(listOf(ntsc24, 25f, 60f), changed.requests)
        changed.votes.apply(ntsc24)
        assertEquals(listOf(ntsc24, 25f, 60f), changed.requests)
    }

    @Test fun aSourceWithoutADeclaredRateGivesUpTheModeItInherited() {
        val surface = VotingSurface()
        val first = Any(); val second = Any()
        surface.votes.begin(first)
        surface.votes.apply(ntsc24)
        surface.votes.undeclared() // its own rate is known: a later rate-less format (an adaptive rendition) changes nothing
        assertEquals(listOf(ntsc24), surface.requests)
        surface.votes.end()
        surface.votes.begin(second)
        surface.votes.undeclared() // audio only, or a video whose rate has to be measured first
        assertEquals(listOf(ntsc24, 0f), surface.requests)
        surface.votes.undeclared()
        assertEquals(listOf(ntsc24, 0f), surface.requests)
        surface.votes.report(second, 25f) // measured a few seconds in
        assertEquals(listOf(ntsc24, 0f, 25f), surface.requests)
        // Between sources there is nothing to give up on anyone's behalf.
        surface.votes.end()
        surface.votes.undeclared()
        assertEquals(listOf(ntsc24, 0f, 25f), surface.requests)
    }

    @Test fun anInheritedModeOnALostSurfaceIsNotAskedForAgain() {
        val surface = VotingSurface()
        val first = Any(); val second = Any()
        surface.votes.begin(first); surface.votes.apply(ntsc24); surface.votes.end()
        surface.votes.surfaceLost(); surface.votes.renew() // Home and back between two sources
        surface.votes.begin(second)
        surface.votes.renew() // the new source's rate is not known yet
        assertEquals(listOf(ntsc24), surface.requests)
        surface.votes.apply(25f)
        assertEquals(listOf(ntsc24, 25f), surface.requests)
    }

    @Test fun aLostSurfaceIsAskedAgainAndAFailedRequestIsRetried() {
        val surface = VotingSurface(valid = false)
        val player = Any()
        surface.votes.begin(player)
        surface.votes.apply(ntsc24) // no valid surface yet: nothing taken, nothing to withdraw
        surface.votes.withdraw()
        assertEquals(emptyList<Float>(), surface.requests)
        surface.valid = true
        surface.votes.renew() // the surface (or a new view) appears: the source's rate is asked for
        assertEquals(listOf(ntsc24), surface.requests)
        surface.votes.surfaceLost(); surface.votes.renew() // recreated after the screensaver
        assertEquals(listOf(ntsc24, ntsc24), surface.requests)
        surface.votes.withdraw()
        assertEquals(listOf(ntsc24, ntsc24, 0f), surface.requests)
        // Phones never vote.
        val phone = FrameRateVote<Any>(enabled = false) { error("a phone must not vote") }
        phone.begin(player); phone.apply(24f); phone.renew(); phone.end()
    }

    @Test fun aBlankingChangeOfModeIsExpectedOnlyWhenTheDisplayHasToMove() {
        val tv = floatArrayOf(ntsc24, 24f, 25f, 30000f / 1001, 30f, 50f, 60000f / 1001, 60f)
        val none = floatArrayOf()
        assertTrue(expectsModeSwitch(60f, none, tv, ntsc24)) // a film on the TV's default mode
        assertTrue(expectsModeSwitch(60000f / 1001, none, tv, 25f))
        assertTrue(expectsModeSwitch(60f, none, tv, 60000f / 1001)) // 59.94 on 60 is not even either
        assertTrue(expectsModeSwitch(24f, none, tv, ntsc24))
        assertFalse(expectsModeSwitch(ntsc24, none, tv, ntsc24)) // the mode the last episode left
        assertFalse(expectsModeSwitch(50f, none, tv, 25f))
        assertFalse(expectsModeSwitch(60f, none, tv, 30f))
        assertFalse(expectsModeSwitch(60f, floatArrayOf(ntsc24), tv, ntsc24)) // reachable without blanking: nothing to wait for
        assertFalse(expectsModeSwitch(60f, none, floatArrayOf(60f, 50f), ntsc24)) // the TV has no mode for it
        assertTrue(expectsModeSwitch(60f, none, floatArrayOf(60f, 24f), ntsc24)) // no exact mode: the system takes 24
        assertTrue(expectsModeSwitch(60f, none, floatArrayOf(60f, 120f), 24f)) // a multiple will do
        assertFalse(expectsModeSwitch(60f, none, tv, 48f))
        assertTrue(nearlyShowsFrameRate(24f, ntsc24)); assertTrue(nearlyShowsFrameRate(60f, 30000f / 1001))
        assertFalse(nearlyShowsFrameRate(25f, 24f)); assertFalse(nearlyShowsFrameRate(60f, 24f)); assertFalse(nearlyShowsFrameRate(24f, 60f))
        assertFalse(nearlyShowsFrameRate(0f, 24f)); assertFalse(nearlyShowsFrameRate(24f, Float.NaN))
    }

    @Test fun theWindowIsAskedForTheModeThatShowsTheVideoEvenly() {
        val tv = floatArrayOf(ntsc24, 24f, 25f, 30000f / 1001, 30f, 50f, 60000f / 1001, 60f)
        val none = floatArrayOf()
        fun asked(current: Float, offered: FloatArray, content: Float, seamless: FloatArray = none): Float? =
            modeFor(current, seamless, offered, content).takeIf { it >= 0 }?.let { offered[it] }
        assertEquals(ntsc24, asked(60000f / 1001, tv, ntsc24)) // not 24: the two are 0.1% apart
        assertEquals(24f, asked(60000f / 1001, tv, 24f))
        assertEquals(25f, asked(60000f / 1001, tv, 25f)) // the rate itself before its double
        assertEquals(50f, asked(60000f / 1001, floatArrayOf(60000f / 1001, 50f), 25f))
        assertEquals(60000f / 1001, asked(ntsc24, tv, 60000f / 1001)) // back from the film mode the last source left
        assertEquals(30000f / 1001, asked(ntsc24, tv, 30000f / 1001))
        assertEquals(24f, asked(60f, floatArrayOf(60f, 24f), ntsc24)) // no exact mode: the close one
        assertEquals(24f, asked(60f, floatArrayOf(60f, 48f, 24f), ntsc24))
        assertEquals(120f, asked(60f, floatArrayOf(60f, 120f), 24f))
        // Nothing to ask: the mode already shows it, a seamless change will, or the TV has no mode for it.
        assertNull(asked(ntsc24, tv, ntsc24))
        assertNull(asked(60000f / 1001, tv, 30000f / 1001))
        assertNull(asked(50f, tv, 25f))
        assertNull(asked(60f, tv, ntsc24, seamless = floatArrayOf(ntsc24)))
        assertNull(asked(60f, floatArrayOf(60f, 50f), ntsc24))
        assertNull(asked(60f, none, ntsc24))
    }

    /** A [StartHold] on a virtual clock: [advance] runs the timers that come due. */
    private class HeldStart(maxWaitMs: Long = 3_000, settleMs: Long = 2_000) {
        private class Timer(val at: Long, val action: () -> Unit)
        private val timers = mutableListOf<Timer>()
        private var now = 0L
        var starts = 0
        val hold = StartHold({ delayMs, action ->
            val timer = Timer(now + delayMs, action)
            timers += timer
            val cancel = { timers.remove(timer); Unit }
            cancel
        }, maxWaitMs, settleMs)
        fun arm() = hold.arm { starts++ }
        fun advance(ms: Long) {
            val until = now + ms
            while (true) {
                val due = timers.filter { it.at <= until }.minByOrNull { it.at } ?: break
                timers.remove(due); now = due.at; due.action()
            }
            now = until
        }
        val pending: Int get() = timers.size
    }

    @Test fun aStartWaitsForTheDisplayToChangeAndSettle() {
        val start = HeldStart()
        start.arm()
        assertTrue(start.hold.holding); assertFalse(start.hold.decided)
        start.hold.await(60f) // the window has been asked for another mode
        assertTrue(start.hold.decided)
        start.advance(400)
        assertEquals(0, start.starts)
        assertFalse(start.hold.displayChanged(60f)) // another property of the display changed (HDR), not its rate
        assertTrue(start.hold.displayChanged(ntsc24))
        assertFalse(start.hold.displayChanged(ntsc24))
        start.advance(1_999)
        assertEquals(0, start.starts)
        start.advance(1)
        assertEquals(1, start.starts)
        assertFalse(start.hold.holding); assertFalse(start.hold.declined)
        assertEquals(0, start.pending)
        start.hold.release(); start.hold.await(60f); start.hold.displayChanged(60f); start.advance(10_000)
        assertEquals(1, start.starts) // started once
    }

    @Test fun aStartWithNothingToWaitForIsNotHeld() {
        val start = HeldStart()
        start.arm()
        start.hold.release() // the display already suits the video, or it declares no rate
        assertEquals(1, start.starts)
        start.advance(10_000)
        assertEquals(1, start.starts)
        // The display may change just inside the wait: the settling time then runs in full.
        start.arm()
        start.hold.await(60f)
        start.advance(2_999)
        assertEquals(1, start.starts)
        assertTrue(start.hold.displayChanged(25f))
        start.advance(1_999)
        assertEquals(1, start.starts)
        start.advance(1)
        assertEquals(2, start.starts)
        assertFalse(start.hold.declined)
    }

    @Test fun aDisplayThatDoesNotChangeCostsOneWait() {
        val start = HeldStart()
        start.arm()
        start.hold.await(60f)
        start.advance(2_999)
        assertEquals(0, start.starts)
        start.advance(1)
        assertEquals(1, start.starts)
        assertTrue(start.hold.declined) // the caller holds no later start
        assertFalse(start.hold.holding)
    }

    @Test fun aSourceThatEndsWhileHeldIsNeverStarted() {
        val start = HeldStart()
        start.arm()
        start.hold.await(60f)
        start.hold.cancel()
        start.advance(10_000)
        assertEquals(0, start.starts)
        assertFalse(start.hold.declined) // it was not the display that failed
        assertEquals(0, start.pending)
        // Settling, then gone.
        start.arm(); start.hold.await(60f); start.hold.displayChanged(24f)
        start.hold.cancel()
        start.advance(10_000)
        assertEquals(0, start.starts)
        // Armed again for the next source, the old one's state is gone.
        start.arm()
        assertFalse(start.hold.decided)
        start.hold.release()
        assertEquals(1, start.starts)
    }

    @Test fun trackOutputTagsOnlyUnknownRates() {
        fun tagged(format: Format, durationNs: Long?): Format {
            val sink = RecordingTrackOutput()
            FrameRateTrackOutput(sink) { durationNs }.format(format)
            return sink.formats.single()
        }
        assertEquals(ntsc24, tagged(video, 41_708_333).frameRate, 0f)
        assertEquals(25f, tagged(video.buildUpon().setFrameRate(25f).build(), 41_708_333).frameRate, 0f)
        assertEquals(Format.NO_VALUE.toFloat(), tagged(video, null).frameRate, 0f)
        assertEquals(Format.NO_VALUE.toFloat(), tagged(video, 1_000).frameRate, 0f)
        val unchanged = video.buildUpon().setFrameRate(30f).build()
        val sink = RecordingTrackOutput()
        FrameRateTrackOutput(sink) { 41_708_333 }.format(unchanged)
        assertSame(unchanged, sink.formats.single())
    }

    @Test fun dolbyVisionRecordThatContradictsTheTrackCodecIsDropped() {
        // An AV1 encode that kept the HEVC source's profile 8 record: Media3 calls it "hev1.08.10".
        val mislabelled = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).setCodecs("hev1.08.10")
            .setWidth(3840).setHeight(1606).build()
        val av1 = matroskaCodecFormat(mislabelled, "V_AV1")
        assertEquals(MimeTypes.VIDEO_AV1, av1.sampleMimeType)
        assertEquals(null, av1.codecs)
        assertEquals(3840, av1.width)
        // The same record on the HEVC track it was written for is left alone, as is anything that is not Dolby Vision.
        assertSame(mislabelled, matroskaCodecFormat(mislabelled, "V_MPEGH/ISO/HEVC"))
        assertSame(mislabelled, matroskaCodecFormat(mislabelled, null))
        assertSame(mislabelled, matroskaCodecFormat(mislabelled, "V_SOMETHING_NEW"))
        assertSame(video, matroskaCodecFormat(video, "V_AV1"))
        val profile7 = mislabelled.buildUpon().setCodecs("dvhe.07.06").build()
        assertSame(profile7, matroskaCodecFormat(profile7, "V_MPEGH/ISO/HEVC"))
        assertEquals(MimeTypes.VIDEO_H264, matroskaCodecFormat(profile7, "V_MPEG4/ISO/AVC").sampleMimeType)
        // Through the track output, with the frame rate still added afterwards.
        val sink = RecordingTrackOutput()
        FrameRateTrackOutput(sink, { "V_AV1" }) { 41_708_333 }.format(mislabelled)
        assertEquals(MimeTypes.VIDEO_AV1, sink.formats.single().sampleMimeType)
        assertEquals(ntsc24, sink.formats.single().frameRate, 0f)
    }

    @Test fun trackOutputForwardsEverySampleCallVerbatim() {
        val sink = RecordingTrackOutput()
        val output = FrameRateTrackOutput(sink) { null }
        val reader = DataReader { _, _, length -> length }
        val bytes = ParsableByteArray(8)
        val crypto = TrackOutput.CryptoData(C.CRYPTO_MODE_AES_CTR, ByteArray(16), 0, 0)
        assertEquals(5, output.sampleData(reader, 5, true, TrackOutput.SAMPLE_DATA_PART_SUPPLEMENTAL))
        assertEquals(6, output.sampleData(reader, 6, false))
        output.sampleData(bytes, 3, TrackOutput.SAMPLE_DATA_PART_ENCRYPTION)
        output.sampleData(bytes, 4)
        output.sampleMetadata(1_234, C.BUFFER_FLAG_KEY_FRAME, 9, 2, null)
        output.sampleMetadata(5_678, 0, 1, 0, crypto)
        assertEquals(listOf("reader 5 true 2", "reader3 6 false", "bytes 3 1", "bytes2 4", "meta 1234 1 9 2 null", "meta 5678 0 1 0 crypto"),
            sink.calls)
    }

    @Test fun wrappersDeclareEveryInterfaceMethod() {
        for ((wrapper, contract) in listOf(FrameRateTrackOutput::class.java to TrackOutput::class.java,
            TaggingOutput::class.java to ExtractorOutput::class.java, FrameRateTaggingExtractor::class.java to Extractor::class.java)) {
            for (method in contract.methods.filterNot { Modifier.isStatic(it.modifiers) }) {
                try { wrapper.getDeclaredMethod(method.name, *method.parameterTypes) }
                catch (_: NoSuchMethodException) { fail("${wrapper.simpleName} does not forward ${method.name}(${method.parameterTypes.joinToString { it.simpleName }})") }
            }
        }
    }

    @Test fun taggingOutputWrapsVideoOnly() {
        val audio = RecordingTrackOutput(); val video = RecordingTrackOutput()
        var ended = false; var map: SeekMap? = null
        val delegate = object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = if (type == C.TRACK_TYPE_VIDEO) video else audio
            override fun endTracks() { ended = true }
            override fun seekMap(seekMap: SeekMap) { map = seekMap }
        }
        val durations = mapOf(2 to 40_000_000L)
        val output = TaggingOutput(delegate) { durations[it] }
        assertSame(audio, output.track(1, C.TRACK_TYPE_AUDIO))
        val wrapped = output.track(2, C.TRACK_TYPE_VIDEO)
        assertTrue(wrapped is FrameRateTrackOutput)
        wrapped.format(this.video)
        assertEquals(25f, video.formats.single().frameRate, 0f)
        output.track(3, C.TRACK_TYPE_VIDEO).format(this.video) // no duration for track 3
        assertEquals(Format.NO_VALUE.toFloat(), video.formats.last().frameRate, 0f)
        output.endTracks(); val unseekable = SeekMap.Unseekable(1_000); output.seekMap(unseekable)
        assertTrue(ended); assertSame(unseekable, map)
    }

    @Test fun factorySubstitutesPlainMatroskaOnly() {
        val other = FakeExtractor()
        val delegate = RecordingFactory { arrayOf(MatroskaExtractor(DefaultSubtitleParserFactory(), 0), other) }
        val factory = KleerExtractorsFactory(delegate, null, matroskaFrameRate = true)
        val extractors = factory.createExtractors()
        val substitute = extractors[0] as FrameRateTaggingExtractor
        val inner = substitute.underlyingImplementation as DurationRecordingMatroskaExtractor
        assertEquals(0, inner.flags)
        assertSame(other, extractors[1])
        val parsers = DefaultSubtitleParserFactory()
        assertSame(factory, factory.experimentalSetTextTrackTranscodingEnabled(false))
        assertSame(factory, factory.setSubtitleParserFactory(parsers))
        assertEquals(listOf(false), delegate.transcoding); assertEquals(listOf<SubtitleParser.Factory>(parsers), delegate.parsers)
        val raw = (factory.createExtractors()[0].underlyingImplementation as DurationRecordingMatroskaExtractor)
        assertEquals(MatroskaExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA, raw.flags)

        // Without frame-rate matching the substitute is still used: it also corrects a mislabelled Dolby Vision codec.
        val untagged = KleerExtractorsFactory(delegate, "mkv", matroskaFrameRate = false).createExtractors()
        assertTrue(untagged[0] is FrameRateTaggingExtractor)
        assertSame(other, untagged[1])
        assertTrue(untagged[2] is BdavExtractor) // Blu-ray clips are always sniffed, last unless named .m2ts/.mts
        assertEquals(3, untagged.size)
        // Always wrapped now: the BDAV extractor must be offered even without a name hint (extensionless debrid links).
        assertTrue(kleerExtractors(null) is KleerExtractorsFactory)
        assertTrue(kleerExtractors(null, matroskaFrameRate = false) is KleerExtractorsFactory)
        assertTrue(kleerExtractors(null, matroskaFrameRate = true) is KleerExtractorsFactory)
        assertTrue(kleerExtractors("avi") is KleerExtractorsFactory)
    }

    @Test fun taggingExtractorForwardsLifecycle() {
        val inner = DurationRecordingMatroskaExtractor(DefaultSubtitleParserFactory(), 0)
        val extractor = FrameRateTaggingExtractor(inner)
        assertSame(inner, extractor.underlyingImplementation)
        assertTrue(extractor.sniffFailureDetails.isEmpty())
        extractor.release() // seek, sniff and read need android.util.SparseArray: device test only
    }

    private class RecordingTrackOutput : TrackOutput {
        val formats = mutableListOf<Format>()
        val calls = mutableListOf<String>()
        override fun format(format: Format) { formats += format }
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean): Int { calls += "reader3 $length $allowEndOfInput"; return length }
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            calls += "reader $length $allowEndOfInput $sampleDataPart"; return length
        }
        override fun sampleData(data: ParsableByteArray, length: Int) { calls += "bytes2 $length" }
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) { calls += "bytes $length $sampleDataPart" }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            calls += "meta $timeUs $flags $size $offset ${if (cryptoData == null) "null" else "crypto"}"
        }
    }

    private class FakeExtractor : Extractor {
        override fun sniff(input: ExtractorInput) = false
        override fun init(output: ExtractorOutput) {}
        override fun read(input: ExtractorInput, seekPosition: PositionHolder) = Extractor.RESULT_END_OF_INPUT
        override fun seek(position: Long, timeUs: Long) {}
        override fun release() {}
    }

    private class RecordingFactory(private val create: () -> Array<Extractor>) : ExtractorsFactory {
        val transcoding = mutableListOf<Boolean>()
        val parsers = mutableListOf<SubtitleParser.Factory>()
        override fun experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled: Boolean): ExtractorsFactory {
            transcoding += textTrackTranscodingEnabled; return this
        }
        override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory {
            parsers += subtitleParserFactory; return this
        }
        override fun createExtractors(): Array<Extractor> = create()
    }
}
