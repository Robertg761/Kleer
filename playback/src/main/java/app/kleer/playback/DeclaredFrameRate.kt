@file:androidx.annotation.OptIn(UnstableApi::class)

package app.kleer.playback

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.ParserException
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SniffFailure
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.SubtitleParser
import kotlin.math.abs

/** Frame rates TVs offer display modes for; a measured or declared rate this close to one is that rate. */
internal val STANDARD_FRAME_RATES = floatArrayOf(24000f / 1001, 24f, 25f, 30000f / 1001, 30f, 50f, 60000f / 1001, 60f)

/**
 * Snaps to a standard rate within 0.04%: under half the 0.1% gap between 23.976 and 24 (or 59.94 and
 * 60), so those stay apart, while averages such as MP4's 23.9758 become the canonical 24000/1001.
 * Anything further away (VFR averages, 12.5, 48) is returned unchanged.
 */
internal fun snapFrameRate(rate: Float): Float = standardFrameRate(rate) ?: rate

/** The standard rate [rate] stands for, or null when it is not within 0.04% of one. */
internal fun standardFrameRate(rate: Float): Float? {
    if (!rate.isFinite() || rate <= 0f) return null
    return STANDARD_FRAME_RATES.firstOrNull { abs(rate - it) <= it * 0.0004f }
}

/** Matroska DefaultDuration (ns per frame) as a frame rate; implausible values (1 ms, 5 s) are dropped. */
internal fun frameRateFromDurationNs(ns: Long): Float? {
    if (ns <= 0) return null
    return (1e9f / ns).takeIf { it in 10f..240f }
}

/**
 * Media3 1.5.1 parses each Matroska video track's DefaultDuration but never exposes it as
 * Format.frameRate, so MKV (most torrent and debrid files) reaches frame-rate matching with no rate.
 * Remembers it per TrackNumber as each TrackEntry ends, before the track's Format is output.
 * Only the loading thread touches the map.
 */
internal class DurationRecordingMatroskaExtractor(subtitleParserFactory: SubtitleParser.Factory, val flags: Int) :
    MatroskaExtractor(subtitleParserFactory, flags) {
    val declaredDurationsNs = HashMap<Int, Long>()

    override fun endMasterElement(id: Int) {
        if (id == ID_TRACK_ENTRY) {
            // Read before super: it outputs the Format and then forgets the current track. A TrackEntry
            // end outside a track is left for super to reject as before.
            val track = try { getCurrentTrack(id) } catch (_: ParserException) { null }
            if (track != null && track.defaultSampleDurationNs > 0) declaredDurationsNs[track.number] = track.defaultSampleDurationNs.toLong()
        }
        super.endMasterElement(id)
    }

    private companion object { const val ID_TRACK_ENTRY = 0xAE }
}

/**
 * MatroskaExtractor.init is final, so the declared rate is added by wrapping the output it writes to.
 * Every Extractor method is forwarded; Media3 identifies extractors through getUnderlyingImplementation.
 */
internal class FrameRateTaggingExtractor(private val inner: DurationRecordingMatroskaExtractor) : Extractor {
    override fun sniff(input: ExtractorInput): Boolean = inner.sniff(input)
    override fun getSniffFailureDetails(): List<SniffFailure> = inner.sniffFailureDetails
    override fun init(output: ExtractorOutput) = inner.init(TaggingOutput(output) { id -> inner.declaredDurationsNs[id] })
    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = inner.read(input, seekPosition)
    override fun seek(position: Long, timeUs: Long) = inner.seek(position, timeUs)
    override fun release() = inner.release()
    override fun getUnderlyingImplementation(): Extractor = inner.underlyingImplementation
}

internal class TaggingOutput(private val delegate: ExtractorOutput, private val durationNs: (Int) -> Long?) : ExtractorOutput {
    override fun track(id: Int, type: Int): TrackOutput {
        val output = delegate.track(id, type)
        return if (type == C.TRACK_TYPE_VIDEO) FrameRateTrackOutput(output) { durationNs(id) } else output
    }
    override fun endTracks() = delegate.endTracks()
    override fun seekMap(seekMap: SeekMap) = delegate.seekMap(seekMap)
}

/**
 * Adds the declared rate to a video Format that has none; a rate the container set is never replaced.
 * Every sampleData overload is forwarded as called: leaving a Java default in place would route
 * supplemental or encryption data through the PART_MAIN overload.
 */
internal class FrameRateTrackOutput(private val delegate: TrackOutput, private val durationNs: () -> Long?) : TrackOutput {
    override fun format(format: Format) {
        val rate = if (format.frameRate == Format.NO_VALUE.toFloat()) durationNs()?.let(::frameRateFromDurationNs) else null
        delegate.format(if (rate == null) format else format.buildUpon().setFrameRate(snapFrameRate(rate)).build())
    }
    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean): Int =
        delegate.sampleData(input, length, allowEndOfInput)
    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int =
        delegate.sampleData(input, length, allowEndOfInput, sampleDataPart)
    override fun sampleData(data: ParsableByteArray, length: Int) = delegate.sampleData(data, length)
    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) = delegate.sampleData(data, length, sampleDataPart)
    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) =
        delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData)
}
