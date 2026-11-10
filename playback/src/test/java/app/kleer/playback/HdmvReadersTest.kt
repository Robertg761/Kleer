package app.kleer.playback

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.Ac3Reader
import androidx.media3.extractor.ts.DtsReader
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.PesReader
import androidx.media3.extractor.ts.TsPayloadReader
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class HdmvReadersTest {
    @Test fun blurayStreamTypesAreRoutedExplicitly() {
        val expected = mapOf(0x02 to HdmvRoute.FIRST_VIDEO, 0x1B to HdmvRoute.FIRST_VIDEO, 0x24 to HdmvRoute.FIRST_VIDEO,
            0xEA to HdmvRoute.PLACEHOLDER_VIDEO, 0x81 to HdmvRoute.DEFAULT, 0x82 to HdmvRoute.DEFAULT, 0x83 to HdmvRoute.AC3_CORE,
            0x84 to HdmvRoute.AC3_CORE, 0x85 to HdmvRoute.DTS_CORE, 0x86 to HdmvRoute.DTS_CORE, 0x80 to HdmvRoute.PLACEHOLDER_AUDIO,
            0xA1 to HdmvRoute.PLACEHOLDER_AUDIO, 0xA2 to HdmvRoute.PLACEHOLDER_AUDIO, 0x20 to HdmvRoute.IGNORE, 0x90 to HdmvRoute.IGNORE,
            0x91 to HdmvRoute.IGNORE, 0x92 to HdmvRoute.IGNORE, 0x0F to HdmvRoute.DEFAULT, 0x06 to HdmvRoute.DEFAULT, 0x15 to HdmvRoute.DEFAULT)
        for ((type, route) in expected) assertEquals("0x%02X".format(type), route, hdmvRoute(type))
        assertEquals(MimeTypes.AUDIO_RAW, hdmvCodec(0x80)); assertEquals(MimeTypes.VIDEO_VC1, hdmvCodec(0xEA))
        assertEquals(MimeTypes.AUDIO_DTS_EXPRESS, hdmvCodec(0xA2)); assertNull(hdmvCodec(0x1B))
    }

    @Test fun factoryKeepsOneVideoAndNeverHandsBlurayAudioToMedia3Defaults() {
        val delegate = RecordingFactory()
        val factory = BdavPayloadReaderFactory(delegate)
        // 0x80 (LPCM) would be MPEG-2 video and 0x86 (DTS-HD MA) SCTE-35 in the default factory.
        val lpcm = factory.createPayloadReader(0x80, es(0x80))!!
        assertTrue(lpcm is PlaceholderPayloadReader)
        val output = RecordingOutput()
        lpcm.init(TimestampAdjuster(0), output, TsPayloadReader.TrackIdGenerator(0x1100, 1))
        val placeholder = output.tracks.single()
        assertEquals(C.TRACK_TYPE_AUDIO, placeholder.type)
        assertEquals(BD_PLACEHOLDER_MIME, placeholder.formats.single().sampleMimeType)
        assertEquals(MimeTypes.AUDIO_UNKNOWN, placeholder.formats.single().containerMimeType) // keeps the group an audio group
        assertEquals(MimeTypes.AUDIO_RAW, placeholder.formats.single().codecs)
        assertEquals("PCM", codecDisplayName(placeholder.formats.single().sampleMimeType, placeholder.formats.single().codecs))
        lpcm.consume(ParsableByteArray(ByteArray(184)), 0)

        val master = factory.createPayloadReader(0x86, es(0x86))!!
        assertTrue(master is PesReader)
        master.init(TimestampAdjuster(0), output, TsPayloadReader.TrackIdGenerator(0x1101, 1))
        assertTrue(output.tracks.last().formats.isEmpty()) // the DTS core reader decides later

        assertNotNull(factory.createPayloadReader(0x24, es(0x24)))
        assertNull(factory.createPayloadReader(0x24, es(0x24))) // Dolby Vision enhancement layer
        assertNull(factory.createPayloadReader(0x1B, es(0x1B))) // picture-in-picture
        assertNull(factory.createPayloadReader(0xEA, es(0xEA)))
        assertNull(factory.createPayloadReader(0x90, es(0x90)))
        assertNull(factory.createPayloadReader(0x20, es(0x20)))
        assertNotNull(factory.createPayloadReader(0x81, es(0x81)))
        assertEquals(listOf(0x24, 0x81), delegate.types)

        val vc1First = BdavPayloadReaderFactory(delegate)
        val vc1 = vc1First.createPayloadReader(0xEA, es(0xEA))!!
        val videoOutput = RecordingOutput()
        vc1.init(TimestampAdjuster(0), videoOutput, TsPayloadReader.TrackIdGenerator(0x1011, 1))
        assertEquals(C.TRACK_TYPE_VIDEO, videoOutput.tracks.single().type)
        val vc1Format = videoOutput.tracks.single().formats.single()
        assertEquals(BD_PLACEHOLDER_MIME, vc1Format.sampleMimeType)
        assertEquals(MimeTypes.VIDEO_UNKNOWN, vc1Format.containerMimeType)
        assertEquals("VC-1", codecDisplayName(vc1Format.sampleMimeType, vc1Format.codecs))
        assertTrue(warnsAsUnsupportedVideo(vc1Format.sampleMimeType))
        assertNull(vc1First.createPayloadReader(0x1B, es(0x1B)))
    }

    @Test fun frameDecisions() {
        assertEquals(768, ac3CoreFrame(ac3Frame()))
        assertEquals(-512, ac3CoreFrame(eac3Frame()))
        assertEquals(0, ac3CoreFrame(ac3Frame().also { it[5] = (20 shl 3).toByte() })) // reserved bsid
        assertEquals(0, ac3CoreFrame(ac3Frame().also { it[4] = 0x3F })) // invalid frmsizecod
        assertEquals(0, ac3CoreFrame(mlp()))
        assertEquals(0, ac3CoreFrame(ByteArray(4)))
        assertEquals(1006, dtsCoreFrame(dtsCore(1006)))
        assertEquals(-600, dtsCoreFrame(dtsExtension(600)))
        assertEquals(-40_000, dtsCoreFrame(dtsExtension(40_000, wide = true)))
        assertEquals(0, dtsCoreFrame(dtsCore(50))) // implausible core size
        assertEquals(0, dtsCoreFrame(mlp()))
        assertEquals(0, dtsCoreFrame(ByteArray(10)))
    }

    @Test fun ac3FramesAreForwardedWithTheirTimeAndMlpUnitsDropped() {
        val (reader, inner) = core()
        val one = ac3Frame(fill = 1); val two = ac3Frame(fill = 2)
        pes(reader, 1_000, one + two)
        assertEquals(listOf("start 1000", "finish"), inner.events)
        assertArrayEquals(one + two, inner.bytes())
        // MLP access units, even with an AC-3 sync word inside, and a frame starting 0B77 with E-AC-3's bsid.
        pes(reader, 2_000, mlp() + ac3Frame())
        pes(reader, 3_000, eac3Frame())
        assertEquals(listOf("start 1000", "finish"), inner.events)
        assertArrayEquals(one + two, inner.bytes())
    }

    @Test fun dependentFramesAreSkippedAndLaterCoresContinueTheClock() {
        val (reader, inner) = core()
        val first = ac3Frame(fill = 1); val second = ac3Frame(fill = 2)
        pes(reader, 1_000, first + eac3Frame() + second + eac3Frame())
        assertArrayEquals(first + second, inner.bytes())
        assertEquals(listOf("start 1000", "finish"), inner.events)
        // A PES that starts with a skipped frame: its time is not the next core's, so the clock runs on.
        pes(reader, 9_000, eac3Frame() + first)
        assertEquals(listOf("start 1000", "finish", "finish"), inner.events)
        assertArrayEquals(first + second + first, inner.bytes())
    }

    @Test fun dtsCoresAreForwardedAndExtensionSubstreamsSkipped() {
        val (reader, inner) = core(dts = true)
        val core = dtsCore(1006)
        pes(reader, 5_000, core + dtsExtension(600))
        pes(reader, 6_000, core + dtsExtension(600, wide = true) + core + dtsExtension(600))
        assertArrayEquals(core + core + core, inner.bytes())
        assertEquals(listOf("start 5000", "finish", "start 6000", "finish"), inner.events)
    }

    @Test fun headSplitAcrossTsPacketsIsDecidedByteExactly() {
        val (reader, inner) = core()
        val frame = ac3Frame(fill = 7)
        reader.packetStarted(1_000, 0)
        for (chunk in listOf(frame.copyOfRange(0, 2), frame.copyOfRange(2, 5), frame.copyOfRange(5, 300), frame.copyOfRange(300, 768)))
            reader.consume(ParsableByteArray(chunk))
        reader.packetFinished(false)
        assertArrayEquals(frame, inner.bytes())
        // A head cut by the PES end is dropped, not forwarded.
        pes(reader, 2_000, frame.copyOf(5))
        assertArrayEquals(frame, inner.bytes())
    }

    @Test fun framesWithoutATimeAreNeverHandedToMedia3() {
        val (reader, inner) = core()
        pes(reader, C.TIME_UNSET, ac3Frame())
        assertTrue(inner.events.isEmpty())
        pes(reader, 1_000, ac3Frame())
        pes(reader, C.TIME_UNSET, ac3Frame())
        assertEquals(listOf("start 1000", "finish", "finish"), inner.events)
        assertEquals(2 * 768, inner.bytes().size)
        reader.seek() // the inner clock is gone after a seek
        pes(reader, C.TIME_UNSET, ac3Frame())
        assertEquals(2 * 768, inner.bytes().size)
    }

    @Test fun aFrameCutByThePesEndResetsTheInnerReader() {
        val (reader, inner) = core()
        pes(reader, 1_000, ac3Frame().copyOf(400))
        assertEquals(listOf("start 1000", "seek"), inner.events)
        pes(reader, 2_000, ac3Frame())
        assertEquals(listOf("start 1000", "seek", "start 2000", "finish"), inner.events)
    }

    @Test fun seekMidFrameDropsTheRestOfThePes() {
        val (reader, inner) = core()
        val frame = ac3Frame(fill = 3)
        reader.packetStarted(1_000, 0)
        reader.consume(ParsableByteArray(frame.copyOf(300)))
        reader.seek()
        reader.consume(ParsableByteArray(frame.copyOfRange(300, 768)))
        reader.packetFinished(false)
        assertEquals(listOf("start 1000", "seek"), inner.events)
        assertEquals(300, inner.bytes().size)
    }

    @Test fun aTrackWithoutCoreBecomesAPlaceholderSoPreparationEnds() {
        val (reader, inner, output) = core(formats = false)
        repeat(CORE_MAX_PES_WITHOUT_FORMAT - 1) { pes(reader, 1_000L * it, mlp()) }
        assertTrue(output.tracks.single().formats.isEmpty())
        pes(reader, 0, mlp())
        val placeholder = output.tracks.single().formats.single()
        assertEquals(BD_PLACEHOLDER_MIME, placeholder.sampleMimeType)
        assertEquals(MimeTypes.AUDIO_UNKNOWN, placeholder.containerMimeType)
        assertEquals(MimeTypes.AUDIO_TRUEHD, placeholder.codecs)
        assertEquals("4352", placeholder.id) // PID 0x1100: the id the inner reader took
        assertEquals("Dolby TrueHD", codecDisplayName(placeholder.sampleMimeType, placeholder.codecs))
        assertTrue(reader.gaveUp)
        pes(reader, 0, ac3Frame()) // too late: the track is already declared unsupported
        assertTrue(inner.events.isEmpty())
        assertEquals(1, output.tracks.single().formats.size)
    }

    @Test fun endOfInputAndTheReadLimitAlsoEndTheWait() {
        val (reader, _, output) = core(formats = false)
        reader.packetStarted(0, 0); reader.packetFinished(true)
        assertEquals(BD_PLACEHOLDER_MIME, output.tracks.single().formats.single().sampleMimeType)

        val factory = BdavPayloadReaderFactory(RecordingFactory())
        val tracks = RecordingOutput()
        factory.createPayloadReader(0x83, es(0x83))!!.init(TimestampAdjuster(0), tracks, TsPayloadReader.TrackIdGenerator(0x1100, 1))
        factory.createPayloadReader(0x86, es(0x86))!!.init(TimestampAdjuster(0), tracks, TsPayloadReader.TrackIdGenerator(0x1101, 1))
        repeat(CORE_FORMAT_READ_LIMIT - 1) { factory.onRead() }
        assertTrue(tracks.tracks.all { it.formats.isEmpty() })
        factory.onRead()
        assertEquals(listOf(MimeTypes.AUDIO_TRUEHD, MimeTypes.AUDIO_DTS_HD), tracks.tracks.map { it.formats.single().codecs })
        repeat(10) { factory.onRead() }
        factory.onEndOfInput()
        assertTrue(tracks.tracks.all { it.formats.size == 1 })
    }

    @Test fun realMedia3ReadersDecodeTheForwardedCores() {
        val ac3Output = RecordingOutput()
        val ac3 = CoreAudioReader(Ac3Reader(null, 0), AC3_CORE_HEAD, ::ac3CoreFrame, MimeTypes.AUDIO_TRUEHD, null, 0)
        ac3.createTracks(ac3Output, TsPayloadReader.TrackIdGenerator(0x1100, 1))
        pes(ac3, 1_000, ac3Frame() + mlp())
        pes(ac3, 33_000, mlp())
        pes(ac3, 33_000, ac3Frame())
        val ac3Track = ac3Output.tracks.single()
        assertEquals(MimeTypes.AUDIO_AC3, ac3Track.formats.single().sampleMimeType)
        assertEquals(48_000, ac3Track.formats.single().sampleRate)
        assertEquals(listOf("meta 1000 768", "meta 33000 768"), ac3Track.samples.take(2))

        val dtsOutput = RecordingOutput()
        val dts = CoreAudioReader(DtsReader(null, 0, 4096), DTS_CORE_HEAD, ::dtsCoreFrame, MimeTypes.AUDIO_DTS_HD, null, 0)
        dts.createTracks(dtsOutput, TsPayloadReader.TrackIdGenerator(0x1101, 1))
        pes(dts, 5_000, dtsCore(1006) + dtsExtension(600))
        pes(dts, 15_666, dtsCore(1006) + dtsExtension(600))
        val dtsTrack = dtsOutput.tracks.single()
        assertEquals(MimeTypes.AUDIO_DTS, dtsTrack.formats.single().sampleMimeType)
        assertEquals(6, dtsTrack.formats.single().channelCount)
        assertEquals(listOf("meta 5000 1006", "meta 15666 1006"), dtsTrack.samples)
    }

    @Test fun placeholderQueuesDoNotBlockSeeksInsideTheBuffer() {
        // Neither audio nor video for ProgressiveMediaPeriod, nor text or image for a renderer; the container MIME keeps the kind.
        for (type in listOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_VIDEO)) {
            val format = placeholderFormat("1", type, null, null, 0)
            val mime = format.sampleMimeType
            assertFalse(MimeTypes.isAudio(mime) || MimeTypes.isVideo(mime) || MimeTypes.isText(mime) || MimeTypes.isImage(mime))
            assertTrue(if (type == C.TRACK_TYPE_AUDIO) MimeTypes.isAudio(format.containerMimeType) else MimeTypes.isVideo(format.containerMimeType))
        }
        // What ProgressiveMediaPeriod's sample queues receive: an AC-3 core with 6.4 s buffered, an LPCM placeholder and a given-up TrueHD core.
        val output = RecordingOutput()
        val ac3 = CoreAudioReader(Ac3Reader(null, 0), AC3_CORE_HEAD, ::ac3CoreFrame, MimeTypes.AUDIO_TRUEHD, null, 0)
        ac3.createTracks(output, TsPayloadReader.TrackIdGenerator(0x1100, 1))
        PlaceholderPayloadReader(C.TRACK_TYPE_AUDIO, MimeTypes.AUDIO_RAW, null, 0)
            .init(TimestampAdjuster(0), output, TsPayloadReader.TrackIdGenerator(0x1101, 1))
        val coreless = CoreAudioReader(Ac3Reader(null, 0), AC3_CORE_HEAD, ::ac3CoreFrame, MimeTypes.AUDIO_TRUEHD, null, 0)
        coreless.createTracks(output, TsPayloadReader.TrackIdGenerator(0x1102, 1))
        coreless.giveUp()
        repeat(200) { pes(ac3, it * 32_000L, ac3Frame()) }
        val queues = output.tracks
        assertEquals(listOf(MimeTypes.AUDIO_AC3, BD_PLACEHOLDER_MIME, BD_PLACEHOLDER_MIME), queues.map { it.formats.last().sampleMimeType })
        assertEquals(listOf(200, 0, 0), queues.map { it.times.size })
        assertTrue(seeksInsideBuffer(queues, 3_000_000))
        assertTrue(seeksInsideBuffer(queues, 6_000_000))
        assertFalse(seeksInsideBuffer(queues, 9_000_000)) // past the buffer: reloading is right
        // The former audio/x-unknown placeholder made every such seek reload.
        val unknown = RecordingTrack(C.TRACK_TYPE_AUDIO).also { it.format(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_UNKNOWN).build()) }
        assertFalse(seeksInsideBuffer(queues + unknown, 3_000_000))
    }

    /**
     * Media3 1.5.1's ProgressiveMediaPeriod.seekInsideBufferUs for a new position: every sample queue must
     * seek to it (SampleQueue.seekTo fails on an empty queue), except one whose format is neither audio nor
     * video while another queue's is.
     */
    private fun seeksInsideBuffer(queues: List<RecordingTrack>, positionUs: Long): Boolean {
        val audioVideo = queues.map { queue -> queue.formats.last().sampleMimeType.let { MimeTypes.isAudio(it) || MimeTypes.isVideo(it) } }
        return queues.indices.all { i ->
            queues[i].times.let { it.isNotEmpty() && positionUs in it.first()..it.last() } || !(audioVideo[i] || audioVideo.none { it })
        }
    }

    private fun es(type: Int) = TsPayloadReader.EsInfo(type, null, 0, null, ByteArray(0))

    private data class Core(val reader: CoreAudioReader, val inner: FakeInner, val output: RecordingOutput)

    private fun core(dts: Boolean = false, formats: Boolean = true): Core {
        val inner = FakeInner(formats)
        val output = RecordingOutput()
        val reader = if (dts) CoreAudioReader(inner, DTS_CORE_HEAD, ::dtsCoreFrame, MimeTypes.AUDIO_DTS_HD, null, 0)
            else CoreAudioReader(inner, AC3_CORE_HEAD, ::ac3CoreFrame, MimeTypes.AUDIO_TRUEHD, null, 0)
        reader.createTracks(output, TsPayloadReader.TrackIdGenerator(0x1100, 1))
        return Core(reader, inner, output)
    }

    private fun pes(reader: ElementaryStreamReader, timeUs: Long, payload: ByteArray) {
        reader.packetStarted(timeUs, TsPayloadReader.FLAG_DATA_ALIGNMENT_INDICATOR)
        // TS packets carry at most 184 payload bytes.
        for (start in payload.indices step 184) reader.consume(ParsableByteArray(payload.copyOfRange(start, minOf(payload.size, start + 184))))
        reader.packetFinished(false)
    }

    /** A 48 kHz 192 kbps AC-3 syncframe (768 bytes), bsid 8. */
    private fun ac3Frame(fill: Int = 0x55): ByteArray = ByteArray(768) { fill.toByte() }.also {
        it[0] = 0x0B; it[1] = 0x77; it[2] = 0; it[3] = 0; it[4] = 20; it[5] = (8 shl 3).toByte(); it[6] = 0; it[7] = 0
    }

    /** A 512-byte E-AC-3 (bsid 16) dependent-substream frame. */
    private fun eac3Frame(): ByteArray = ByteArray(512) { 0x66 }.also {
        it[0] = 0x0B; it[1] = 0x77; it[2] = 0x40; it[3] = 0xFF.toByte(); it[4] = 0; it[5] = (16 shl 3).toByte()
    }

    /** An MLP access unit (TrueHD) with an AC-3 sync word inside. */
    private fun mlp(): ByteArray = ByteArray(300) { 0x33 }.also { it[0] = 0x51; it[1] = 0x2C; it[4] = 0xF8.toByte(); it[5] = 0x72; it[100] = 0x0B; it[101] = 0x77 }

    /** A DTS core frame: 512 samples, 48 kHz, 5.1. */
    private fun dtsCore(size: Int): ByteArray = bits(0x7FFE8001 to 32, 1 to 1, 31 to 5, 0 to 1, 15 to 7, size - 1 to 14, 9 to 6, 13 to 4,
        24 to 5, 0 to 10, 1 to 2).copyOf(maxOf(size, 16))

    private fun dtsExtension(size: Int, wide: Boolean = false): ByteArray =
        (if (wide) bits(0x64582025 to 32, 0 to 8, 0 to 2, 1 to 1, 31 to 12, size - 1 to 20) else bits(0x64582025 to 32, 0 to 8, 0 to 2, 0 to 1, 31 to 8, size - 1 to 16))
            .copyOf(size)

    private fun bits(vararg fields: Pair<Int, Int>): ByteArray {
        val out = ByteArray((fields.sumOf { it.second } + 7) / 8)
        var at = 0
        for ((value, width) in fields) for (bit in width - 1 downTo 0) {
            if ((value ushr bit) and 1 == 1) out[at / 8] = (out[at / 8].toInt() or (0x80 ushr (at % 8))).toByte()
            at++
        }
        return out
    }

    /** Records what CoreAudioReader hands on; outputs a format with its first bytes when [formats]. */
    private class FakeInner(private val formats: Boolean) : ElementaryStreamReader {
        val events = mutableListOf<String>()
        private val data = ByteArrayOutputStream()
        private var track: TrackOutput? = null
        fun bytes(): ByteArray = data.toByteArray()
        override fun seek() { events += "seek" }
        override fun createTracks(output: ExtractorOutput, ids: TsPayloadReader.TrackIdGenerator) {
            ids.generateNewId(); track = output.track(ids.trackId, C.TRACK_TYPE_AUDIO)
        }
        override fun packetStarted(timeUs: Long, flags: Int) { events += "start $timeUs" }
        override fun consume(data: ParsableByteArray) {
            this.data.write(data.data, data.position, data.bytesLeft())
            data.skipBytes(data.bytesLeft())
            if (formats) track!!.format(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AC3).build())
        }
        override fun packetFinished(isEndOfInput: Boolean) { events += "finish" }
    }

    private class RecordingFactory : TsPayloadReader.Factory {
        val types = mutableListOf<Int>()
        override fun createInitialPayloadReaders() = error("not used on the JVM (SparseArray)")
        override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader {
            types += streamType
            return PlaceholderPayloadReader(C.TRACK_TYPE_AUDIO, null, null, 0)
        }
    }

    class RecordingTrack(val type: Int) : TrackOutput {
        val formats = mutableListOf<Format>()
        val samples = mutableListOf<String>()
        val times = mutableListOf<Long>()
        override fun format(format: Format) { formats += format }
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int =
            input.read(ByteArray(length), 0, length)
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) = data.skipBytes(length)
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            samples += "meta $timeUs $size"
            times += timeUs
        }
    }

    class RecordingOutput : ExtractorOutput {
        val tracks = mutableListOf<RecordingTrack>()
        override fun track(id: Int, type: Int): TrackOutput = RecordingTrack(type).also { tracks += it }
        override fun endTracks() {}
        override fun seekMap(seekMap: SeekMap) {}
    }
}
