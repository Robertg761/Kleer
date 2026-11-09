package app.kleer.playback

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/** Runs the real MatroskaExtractor (it needs android.util.SparseArray, so not on the JVM) on a generated header. */
@RunWith(AndroidJUnit4::class)
class MatroskaFrameRateTest {
    @Test fun defaultDurationBecomesTheVideoFrameRate() {
        val formats = extract(FrameRateTaggingExtractor(DurationRecordingMatroskaExtractor(DefaultSubtitleParserFactory(), 0)))
        assertEquals(24000f / 1001, formats.getValue(1).frameRate, 0f)
        assertEquals(Format.NO_VALUE.toFloat(), formats.getValue(2).frameRate, 0f) // no DefaultDuration
        assertEquals(MimeTypes.AUDIO_AC3, formats.getValue(3).sampleMimeType)
        assertEquals(Format.NO_VALUE.toFloat(), formats.getValue(3).frameRate, 0f)
    }

    @Test fun plainExtractorStillDeclaresNoRate() {
        // Documents the Media3 1.5.1 gap this works around; if it starts failing, Media3 sets the rate itself.
        val formats = extract(MatroskaExtractor(DefaultSubtitleParserFactory(), 0))
        assertEquals(Format.NO_VALUE.toFloat(), formats.getValue(1).frameRate, 0f)
    }

    private fun extract(extractor: Extractor): Map<Int, Format> {
        val bytes = mkv()
        val formats = mutableMapOf<Int, Format>()
        var ended = false
        val output = object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = object : TrackOutput {
                override fun format(format: Format) { formats[id] = format }
                override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int =
                    input.read(ByteArray(length), 0, length)
                override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) = data.skipBytes(length)
                override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {}
            }
            override fun endTracks() { ended = true }
            override fun seekMap(seekMap: SeekMap) {}
        }
        val input = DefaultExtractorInput(reader(bytes), 0, bytes.size.toLong())
        assertTrue(extractor.sniff(input))
        input.resetPeekPosition()
        extractor.init(output)
        val position = PositionHolder()
        var reads = 0
        while (extractor.read(input, position) == Extractor.RESULT_CONTINUE && reads++ < 1_000) Unit
        extractor.release()
        assertTrue(ended)
        return formats
    }

    private fun reader(bytes: ByteArray) = object : DataReader {
        var position = 0
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position >= bytes.size) return C.RESULT_END_OF_INPUT
            val count = minOf(length, bytes.size - position)
            System.arraycopy(bytes, position, buffer, offset, count)
            position += count
            return count
        }
    }

    // EBML: big-endian IDs, 8-byte sizes, minimal unsigned integers.
    private fun id(value: Long) = (if (value > 0xFFFFFF) 4 else if (value > 0xFFFF) 3 else if (value > 0xFF) 2 else 1)
        .let { n -> ByteArray(n) { ((value shr (8 * (n - 1 - it))) and 0xFF).toByte() } }
    private fun element(id: Long, vararg children: ByteArray): ByteArray {
        val body = ByteArrayOutputStream().apply { children.forEach(::write) }.toByteArray()
        val size = ByteArray(8) { if (it == 0) 0x01 else ((body.size.toLong() shr (8 * (7 - it))) and 0xFF).toByte() }
        return id(id) + size + body
    }
    private fun uint(id: Long, value: Long) = element(id, (0 until 8).map { (value shr (8 * (7 - it))).toByte() }.toByteArray())
    private fun string(id: Long, value: String) = element(id, value.toByteArray(Charsets.US_ASCII))
    private fun float(id: Long, value: Float) = element(id, java.nio.ByteBuffer.allocate(4).putFloat(value).array())

    private fun video(number: Long, durationNs: Long?) = element(0xAE, *listOfNotNull(uint(0xD7, number), uint(0x73C5, number),
        uint(0x83, 1), string(0x86, "V_VP9"), durationNs?.let { uint(0x23E383, it) },
        element(0xE0, uint(0xB0, 16), uint(0xBA, 16))).toTypedArray())

    private fun mkv(): ByteArray = element(0x1A45DFA3, uint(0x4286, 1), uint(0x42F7, 1), uint(0x42F2, 4), uint(0x42F3, 8),
        string(0x4282, "matroska"), uint(0x4287, 4), uint(0x4285, 2)) +
        element(0x18538067,
            element(0x1549A966, uint(0x2AD7B1, 1_000_000), float(0x4489, 1_000f)),
            element(0x1654AE6B, video(1, 41_708_333), video(2, null),
                element(0xAE, uint(0xD7, 3), uint(0x73C5, 3), uint(0x83, 2), string(0x86, "A_AC3"), uint(0x23E383, 32_000_000),
                    element(0xE1, uint(0x9F, 2), float(0xB5, 48_000f)))))
}
