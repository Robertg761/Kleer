@file:androidx.annotation.OptIn(UnstableApi::class)

package app.kleer.playback

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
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
 * Remembers it per TrackNumber as each TrackEntry ends, before the track's Format is output, along with the
 * track's CodecID (see [matroskaCodecFormat]). Only the loading thread touches the maps.
 */
internal class DurationRecordingMatroskaExtractor(subtitleParserFactory: SubtitleParser.Factory, val flags: Int) :
    MatroskaExtractor(subtitleParserFactory, flags) {
    val declaredDurationsNs = HashMap<Int, Long>()
    val codecIds = HashMap<Int, String>()

    override fun endMasterElement(id: Int) {
        if (id == ID_TRACK_ENTRY) {
            // Read before super: it outputs the Format and then forgets the current track. A TrackEntry
            // end outside a track is left for super to reject as before.
            val track = try { getCurrentTrack(id) } catch (_: ParserException) { null }
            if (track != null && track.defaultSampleDurationNs > 0) declaredDurationsNs[track.number] = track.defaultSampleDurationNs.toLong()
            track?.codecId?.let { codecIds[track.number] = it }
        }
        super.endMasterElement(id)
    }

    private companion object { const val ID_TRACK_ENTRY = 0xAE }
}

/** The codec a Matroska CodecID decodes as, for the codecs a Dolby Vision record can sit on. */
internal fun matroskaVideoMime(codecId: String?): String? = when (codecId) {
    "V_AV1" -> MimeTypes.VIDEO_AV1
    "V_MPEGH/ISO/HEVC" -> MimeTypes.VIDEO_H265
    "V_MPEG4/ISO/AVC" -> MimeTypes.VIDEO_H264
    else -> null
}

/**
 * Media3 1.5.1 names a Matroska Dolby Vision track from the profile number in its Dolby Vision record alone
 * (profile 8 becomes "hev1", 9 "avc3"), whatever the track's codec is. An AV1 encode that kept a profile 8 record is
 * then announced as HEVC Dolby Vision, its AV1 data goes to an HEVC decoder, and the decoder rejects the first frame.
 * When the record's codec and the track's own CodecID disagree, the CodecID is right: the track plays as that codec.
 * For AV1 that is its HDR10 picture, which is also how this Media3 plays AV1 Dolby Vision that is labelled correctly.
 */
internal fun matroskaCodecFormat(format: Format, codecId: String?): Format {
    if (format.sampleMimeType != MimeTypes.VIDEO_DOLBY_VISION) return format
    val actual = matroskaVideoMime(codecId) ?: return format
    val claimed = dolbyVisionCodecMime(format.codecs)
    return if (claimed == null || claimed == actual) format else format.buildUpon().setSampleMimeType(actual).setCodecs(null).build()
}

/**
 * MatroskaExtractor.init is final, so the declared rate is added, and a mislabelled codec put right, by wrapping
 * the output it writes to. [tagFrameRate] is off where nothing matches the display to the video (phones).
 * Every Extractor method is forwarded; Media3 identifies extractors through getUnderlyingImplementation.
 */
internal class FrameRateTaggingExtractor(private val inner: DurationRecordingMatroskaExtractor,
    private val tagFrameRate: Boolean = true, private val cueHistory: MatroskaCueHistory? = null) : Extractor {
    override fun sniff(input: ExtractorInput): Boolean = inner.sniff(input)
    override fun getSniffFailureDetails(): List<SniffFailure> = inner.sniffFailureDetails
    override fun init(output: ExtractorOutput) = inner.init(TaggingOutput(output, { id -> inner.codecIds[id] }, cueHistory) { id ->
        if (tagFrameRate) inner.declaredDurationsNs[id] else null
    })
    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = inner.read(input, seekPosition)
    override fun seek(position: Long, timeUs: Long) = inner.seek(position, timeUs)
    override fun release() = inner.release()
    override fun getUnderlyingImplementation(): Extractor = inner.underlyingImplementation
}

internal class TaggingOutput(private val delegate: ExtractorOutput, private val codecId: (Int) -> String? = { null },
    private val cueHistory: MatroskaCueHistory? = null, private val durationNs: (Int) -> Long?) : ExtractorOutput {
    override fun track(id: Int, type: Int): TrackOutput {
        val output = delegate.track(id, type)
        if (type == C.TRACK_TYPE_TEXT && cueHistory != null) return cueHistory.track(output)
        return if (type == C.TRACK_TYPE_VIDEO) FrameRateTrackOutput(output, { codecId(id) }) { durationNs(id) } else output
    }
    override fun endTracks() = delegate.endTracks()
    override fun seekMap(seekMap: SeekMap) = delegate.seekMap(seekMap)
}

/**
 * Adds the declared rate to a video Format that has none; a rate the container set is never replaced. A Dolby Vision
 * Format whose codec contradicts the track's CodecID is put right first (see [matroskaCodecFormat]).
 * Every sampleData overload is forwarded as called: leaving a Java default in place would route
 * supplemental or encryption data through the PART_MAIN overload.
 */
internal class FrameRateTrackOutput(private val delegate: TrackOutput, private val codecId: () -> String? = { null },
    private val durationNs: () -> Long?) : TrackOutput {
    override fun format(format: Format) {
        val actual = matroskaCodecFormat(format, codecId())
        val rate = if (actual.frameRate == Format.NO_VALUE.toFloat()) durationNs()?.let(::frameRateFromDurationNs) else null
        delegate.format(if (rate == null) actual else actual.buildUpon().setFrameRate(snapFrameRate(rate)).build())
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
