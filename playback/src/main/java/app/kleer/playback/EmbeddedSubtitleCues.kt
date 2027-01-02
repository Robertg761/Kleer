@file:androidx.annotation.OptIn(UnstableApi::class)

package app.kleer.playback

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.extractor.TrackOutput
import java.nio.ByteBuffer

/** Both the extractor and the renderer see the transcoded MIME type. Never retain picture or protected data. */
internal val Format.canReplayText: Boolean
    get() = sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES && codecs !in PICTURE_SUBTITLE_TYPES && drmInitData == null

// Leave room for overlapping lines and the first fresh sample in one renderer pass.
private const val PRECEDING_CUES = 8

internal class CueSample(val timeUs: Long, val bytes: ByteArray)

/**
 * A Matroska seek starts at a cluster. A line still visible at the new position may have begun
 * in the previous one, especially with a positive delay. Remember recently extracted text even
 * while subtitles are Off, so a rewind needn't fetch or decode any extra video. One per player.
 */
internal class MatroskaCueHistory {
    private class Entry(val trackId: String, val sample: CueSample)
    private val entries = ArrayDeque<Entry>()
    private var byteCount = 0

    // The extractor and renderer run on different threads.
    @Synchronized private fun add(trackId: String, sample: CueSample) {
        while (byteCount + sample.bytes.size > MAX_BYTES || entries.size >= MAX_SAMPLES)
            byteCount -= entries.removeFirst().sample.bytes.size
        entries.addLast(Entry(trackId, sample))
        byteCount += sample.bytes.size
    }

    // The next line can be minutes away. Limit the lookback from the viewer's position.
    @Synchronized fun before(trackId: String, firstUs: Long, positionUs: Long): List<CueSample> =
        entries.asSequence().filter { it.trackId == trackId }.map { it.sample }
            .filter { it.timeUs < firstUs && it.timeUs >= positionUs - LOOKBACK_US }
            .distinctBy { it.timeUs to ByteBuffer.wrap(it.bytes) }
            .sortedBy { it.timeUs }.toList().takeLast(PRECEDING_CUES)

    fun track(output: TrackOutput): TrackOutput = object : TrackOutput by output {
        private var trackId: String? = null
        private var pending: ByteArray? = null

        override fun format(format: Format) {
            trackId = format.id?.takeIf { format.canReplayText }
            output.format(format)
        }

        // SubtitleTranscodingTrackOutput emits one complete cue packet before its metadata.
        override fun sampleData(data: ParsableByteArray, length: Int) {
            pending = if (trackId != null && length in 1..MAX_PACKET_BYTES)
                data.data.copyOfRange(data.position, data.position + length) else null
            output.sampleData(data, length)
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            val bytes = pending
            pending = null
            val id = trackId
            if (id != null && bytes != null && bytes.size == size && offset == 0 && cryptoData == null)
                add(id, CueSample(timeUs, bytes))
            output.sampleMetadata(timeUs, flags, size, offset, cryptoData)
        }
    }

    private companion object {
        const val LOOKBACK_US = 10_000_000L
        const val MAX_PACKET_BYTES = 16 * 1024
        const val MAX_BYTES = 512 * 1024
        const val MAX_SAMPLES = 2048
    }
}

/**
 * Media3's TextRenderer discards cues as it passes them. Moving subtitle timing back across a line
 * needs those cues again, even when the video stays paused. Retain a bounded window of the already
 * transcoded samples (including any read ahead) for this stream only. Media3 still decodes, merges
 * and displays them. A real seek starts a fresh window.
 */
internal class RecentCueStream(val source: SampleStream, private val offsetUs: Long, private val trackId: String?,
    private val history: MatroskaCueHistory) : SampleStream by source {
    private val samples = ArrayDeque<CueSample>()
    private var byteCount = 0
    private var next = 0
    private var sourceEnded = false
    private var lastPositionUs = C.TIME_UNSET
    private var lastDelayUs = 0L

    fun clear() {
        samples.clear()
        next = 0
        sourceEnded = false
        byteCount = 0
        lastPositionUs = C.TIME_UNSET
        lastDelayUs = 0
    }

    fun replayIfEarlier(positionUs: Long, delayUs: Long): Boolean {
        val earlier = delayUs > lastDelayUs && positionUs < lastPositionUs
        lastDelayUs = delayUs
        lastPositionUs = positionUs
        if (!earlier || samples.isEmpty()) return false
        // Include nearby overlapping lines while keeping the first render pass bounded.
        val at = samples.indexOfLast { it.timeUs + offsetUs <= positionUs }
        next = (at - PRECEDING_CUES).coerceAtLeast(0)
        return true
    }

    override fun isReady() = next < samples.size || sourceEnded || source.isReady

    private fun replay(buffer: DecoderInputBuffer): Int {
        val sample = samples[next++]
        buffer.clear()
        buffer.timeUs = sample.timeUs
        buffer.ensureSpaceForWrite(sample.bytes.size)
        buffer.data!!.put(sample.bytes)
        return C.RESULT_BUFFER_READ
    }

    override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
        // TextRenderer reads transcoded cues with a normal, consuming read.
        if (readFlags != 0) return source.readData(holder, buffer, readFlags)
        if (next < samples.size) return replay(buffer)
        if (sourceEnded) {
            buffer.clear()
            buffer.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
            return C.RESULT_BUFFER_READ
        }
        val result = source.readData(holder, buffer, readFlags)
        if (result != C.RESULT_BUFFER_READ) return result
        // The first sample tells us exactly where Media3 resumed. Prepend only earlier packets,
        // otherwise overlapping lines can be displayed twice. There may be no next line at all.
        if (samples.isEmpty() && trackId != null && lastPositionUs != C.TIME_UNSET && !buffer.isEncrypted) {
            val positionUs = lastPositionUs - offsetUs
            val firstUs = if (buffer.isEndOfStream) positionUs + 1 else buffer.timeUs
            samples.addAll(history.before(trackId, firstUs, positionUs))
            byteCount = samples.sumOf { it.bytes.size }
        }
        if (buffer.isEndOfStream) {
            sourceEnded = true
            return if (next < samples.size) replay(buffer) else result
        }
        val data = buffer.data ?: return result
        val size = data.position()
        if (size > MAX_BYTES || buffer.isEncrypted) {
            clear()
            return result
        }
        while (byteCount + size > MAX_BYTES || samples.size >= MAX_SAMPLES) byteCount -= samples.removeFirst().bytes.size
        val bytes = ByteArray(size)
        data.duplicate().apply { flip() }.get(bytes)
        samples.addLast(CueSample(buffer.timeUs, bytes))
        byteCount += size
        if (next == 0 && samples.size > 1) return replay(buffer)
        next = samples.size
        return result
    }

    private companion object {
        const val MAX_SAMPLES = 256
        const val MAX_BYTES = 256 * 1024
    }
}
