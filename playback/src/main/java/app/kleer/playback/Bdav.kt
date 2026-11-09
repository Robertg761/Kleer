@file:androidx.annotation.OptIn(UnstableApi::class)

package app.kleer.playback

import android.util.SparseArray
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Ac3Util
import androidx.media3.extractor.DtsUtil
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.Ac3Reader
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.DtsReader
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.PesReader
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader
import java.io.EOFException
import kotlin.math.min

/*
 * Blu-ray (BDAV) and AVCHD .m2ts/.mts files are MPEG-TS with a 4-byte TP_extra_header (copy permission
 * and arrival time stamp) before every 188-byte packet. Media3 1.5.1 reads only 188-byte packets, so
 * BdavInput hides the headers: TsExtractor sees a plain transport stream at "logical" offsets while the
 * loader keeps working with the file's "physical" offsets.
 */
private const val BDAV_PACKET = 192
private const val TS_PACKET = 188
private const val BDAV_HEADER = 4
private const val TS_SYNC = 0x47.toByte()
/** TsExtractor's own sniff depth; BDAV must match at least this many packets, and every one of up to ten. */
private const val BDAV_SNIFF_MIN_PACKETS = 5
internal const val BDAV_SNIFF_BYTES = BDAV_PACKET * 10

/** Logical (188-byte TS) offset of a physical offset; header bytes collapse onto their packet's start. Also maps lengths. */
internal fun bdavLogical(physical: Long): Long =
    if (physical < 0) physical else physical / BDAV_PACKET * TS_PACKET + maxOf(0L, physical % BDAV_PACKET - BDAV_HEADER)

/** Physical offset of a logical one; a packet boundary maps to the header start, so it serves as seek target and range end. */
internal fun bdavPhysical(logical: Long): Long {
    if (logical < 0) return logical
    val rest = logical % TS_PACKET
    return logical / TS_PACKET * BDAV_PACKET + if (rest == 0L) 0 else BDAV_HEADER + rest
}

/**
 * Sync bytes every 192 bytes after a 4-byte header, from offset 0 (BD and AVCHD clips start aligned).
 * AACS-encrypted clips fail (only the first packet of each 32-packet unit is clear), and bytes that also
 * read as a 188-byte stream are left to TsExtractor.
 */
internal fun looksLikeBdav(head: ByteArray, length: Int): Boolean {
    val usable = min(length, head.size)
    val available = if (usable <= BDAV_HEADER) 0 else (usable - BDAV_HEADER - 1) / BDAV_PACKET + 1
    if (available < BDAV_SNIFF_MIN_PACKETS) return false
    if ((0 until min(available, BDAV_SNIFF_BYTES / BDAV_PACKET)).any { head[BDAV_HEADER + it * BDAV_PACKET] != TS_SYNC }) return false
    return (0 until BDAV_SNIFF_MIN_PACKETS).any { head[it * TS_PACKET] != TS_SYNC }
}

/** Copies the packet payload among [count] bytes read from physical offset [start]; returns the bytes copied. */
internal fun stripBdavHeaders(source: ByteArray, count: Int, start: Long, target: ByteArray, offset: Int): Int {
    var done = 0
    var copied = 0
    while (done < count) {
        val phase = ((start + done) % BDAV_PACKET).toInt()
        if (phase < BDAV_HEADER) { done += min(BDAV_HEADER - phase, count - done); continue }
        val run = min(BDAV_PACKET - phase, count - done)
        System.arraycopy(source, done, target, offset + copied, run)
        copied += run
        done += run
    }
    return copied
}

/**
 * An ExtractorInput over the payload of [physical]'s 192-byte packets. Headers are skipped by the
 * absolute physical position, so a load that restarts mid-packet or inside a header (ProgressiveMediaPeriod
 * resumes at the last physical position without seeking the extractor) continues the logical stream.
 * A truncated last packet or header is not part of the logical length, and reads end cleanly there.
 */
internal class BdavInput(val physical: ExtractorInput) : ExtractorInput {
    // One full TsExtractor buffer refill (9400 logical bytes) per upstream call.
    private val scratch = ByteArray(BDAV_PACKET * 50)

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = transfer(buffer, offset, length, peek = false)
    override fun peek(target: ByteArray, offset: Int, length: Int): Int = transfer(target, offset, length, peek = true)

    override fun skip(length: Int): Int {
        if (length <= 0) return 0
        while (true) {
            val start = physical.position
            val skipped = physical.skip(span(start, length, Int.MAX_VALUE))
            if (skipped == C.RESULT_END_OF_INPUT) return C.RESULT_END_OF_INPUT
            val payload = (bdavLogical(start + skipped) - bdavLogical(start)).toInt()
            if (payload > 0) return payload
        }
    }

    override fun readFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean =
        fully(length, allowEndOfInput) { done -> read(target, offset + done, length - done) }
    override fun readFully(target: ByteArray, offset: Int, length: Int) { readFully(target, offset, length, false) }
    override fun skipFully(length: Int, allowEndOfInput: Boolean): Boolean = fully(length, allowEndOfInput) { done -> skip(length - done) }
    override fun skipFully(length: Int) { skipFully(length, false) }
    override fun peekFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean =
        fully(length, allowEndOfInput) { done -> peek(target, offset + done, length - done) }
    override fun peekFully(target: ByteArray, offset: Int, length: Int) { peekFully(target, offset, length, false) }
    override fun advancePeekPosition(length: Int, allowEndOfInput: Boolean): Boolean =
        fully(length, allowEndOfInput) { done -> peekSkip(length - done) }
    override fun advancePeekPosition(length: Int) { advancePeekPosition(length, false) }
    override fun resetPeekPosition() = physical.resetPeekPosition()
    override fun getPeekPosition(): Long = bdavLogical(physical.peekPosition)
    override fun getPosition(): Long = bdavLogical(physical.position)
    override fun getLength(): Long = bdavLogical(physical.length)
    override fun <E : Throwable> setRetryPosition(position: Long, e: E) = physical.setRetryPosition(bdavPhysical(position), e)

    /** DefaultExtractorInput's contract: false only at the end before any byte, EOFException after a partial transfer. */
    private inline fun fully(length: Int, allowEndOfInput: Boolean, step: (done: Int) -> Int): Boolean {
        var done = 0
        while (done < length) {
            val moved = step(done)
            if (moved == C.RESULT_END_OF_INPUT) { if (allowEndOfInput && done == 0) return false; throw EOFException() }
            done += moved
        }
        return true
    }

    /** One upstream call's worth of payload; header bytes passed on the way are dropped. */
    private fun transfer(target: ByteArray, offset: Int, length: Int, peek: Boolean): Int {
        if (length <= 0) return 0
        while (true) {
            val start = if (peek) physical.peekPosition else physical.position
            val count = span(start, length, scratch.size)
            val read = if (peek) physical.peek(scratch, 0, count) else physical.read(scratch, 0, count)
            if (read == C.RESULT_END_OF_INPUT) return C.RESULT_END_OF_INPUT
            val copied = stripBdavHeaders(scratch, read, start, target, offset)
            if (copied > 0) return copied
        }
    }

    private fun peekSkip(length: Int): Int {
        if (length <= 0) return 0
        while (true) {
            val start = physical.peekPosition
            val read = physical.peek(scratch, 0, span(start, length, scratch.size))
            if (read == C.RESULT_END_OF_INPUT) return C.RESULT_END_OF_INPUT
            val payload = (bdavLogical(start + read) - bdavLogical(start)).toInt()
            if (payload > 0) return payload
        }
    }

    /** Physical bytes from [start] that hold the next [length] payload bytes (and no header after them), capped at [cap]. */
    private fun span(start: Long, length: Int, cap: Int): Int = min(bdavPhysical(bdavLogical(start) + length) - start, cap.toLong()).toInt()
}

/**
 * Runs a TsExtractor (built lazily by [newInner], so other files never pay for it) over [BdavInput].
 * Offsets crossing the boundary are translated: seek requests and the seek map go out physical, seek()
 * comes in logical. Only claims files with BDAV packet structure; everything else stays with the defaults.
 */
internal class BdavExtractor(private val newInner: (TsPayloadReader.Factory) -> Extractor) : Extractor {
    private val readers = BdavPayloadReaderFactory()
    private val innerSeek = PositionHolder()
    private var inner: Extractor? = null
    private var input: BdavInput? = null

    private fun inner(): Extractor = inner ?: newInner(readers).also { inner = it }

    override fun sniff(input: ExtractorInput): Boolean {
        val head = ByteArray(BDAV_SNIFF_BYTES)
        var length = 0
        while (length < head.size) {
            val read = input.peek(head, length, head.size - length)
            if (read == C.RESULT_END_OF_INPUT) break
            length += read
        }
        return looksLikeBdav(head, length)
    }

    override fun init(output: ExtractorOutput) = inner().init(BdavOutput(output))

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val wrapped = this.input?.takeIf { it.physical === input } ?: BdavInput(input).also { this.input = it }
        readers.onRead()
        val result = inner().read(wrapped, innerSeek)
        when (result) {
            Extractor.RESULT_SEEK -> seekPosition.position = bdavPhysical(innerSeek.position)
            Extractor.RESULT_END_OF_INPUT -> readers.onEndOfInput()
        }
        return result
    }

    override fun seek(position: Long, timeUs: Long) { inner?.seek(bdavLogical(position), timeUs) }
    override fun release() { inner?.release(); input = null }

    companion object {
        /** Mirrors DefaultExtractorsFactory's TsExtractor, with the BD stream-type routing below. */
        fun create(textTranscoding: Boolean, subtitleParserFactory: SubtitleParser.Factory, searchBytes: Int) = BdavExtractor { readers ->
            TsExtractor(TsExtractor.MODE_SINGLE_PMT, if (textTranscoding) 0 else TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
                subtitleParserFactory, TimestampAdjuster(0), readers, searchBytes)
        }
    }
}

/** TsExtractor's seek points are logical offsets; the loader opens the file at physical ones. */
internal class BdavSeekMap(private val inner: SeekMap) : SeekMap {
    override fun isSeekable(): Boolean = inner.isSeekable
    override fun getDurationUs(): Long = inner.durationUs
    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
        val points = inner.getSeekPoints(timeUs)
        val first = SeekPoint(points.first.timeUs, bdavPhysical(points.first.position))
        return if (points.second == points.first) SeekMap.SeekPoints(first)
            else SeekMap.SeekPoints(first, SeekPoint(points.second.timeUs, bdavPhysical(points.second.position)))
    }
}

internal class BdavOutput(private val delegate: ExtractorOutput) : ExtractorOutput {
    override fun track(id: Int, type: Int): TrackOutput = delegate.track(id, type)
    override fun endTracks() = delegate.endTracks()
    override fun seekMap(seekMap: SeekMap) = delegate.seekMap(BdavSeekMap(seekMap))
}

/**
 * How a Blu-ray PMT stream type is read. Media3's defaults misread BD types (0x80 LPCM as MPEG-2 video,
 * 0x86 DTS-HD MA as SCTE-35), and any track that never gets a format blocks preparation forever, so
 * every BD type is routed explicitly. Languages are unknown: BD keeps them in CLPI/MPLS, not the PMT.
 */
internal enum class HdmvRoute {
    /** Media3's reader (0x81 AC-3, 0x82 DTS, and non-BD types). */
    DEFAULT,
    /** MPEG-2, H.264, HEVC: only the first video stream (no Dolby Vision enhancement layer or picture-in-picture as a second "quality"). */
    FIRST_VIDEO,
    /** VC-1: Media3 has no TS reader; a placeholder makes the unsupported-video warning name it. Takes the first-video slot too. */
    PLACEHOLDER_VIDEO,
    /** TrueHD and primary DD+: play the AC-3 frames they carry. */
    AC3_CORE,
    /** DTS-HD HR/MA: play the DTS core frame at the start of each frame pair. */
    DTS_CORE,
    /** LPCM and secondary (commentary/mixing) audio: shown as unsupported. */
    PLACEHOLDER_AUDIO,
    /** MVC dependent view, PGS, interactive graphics, text subtitles. */
    IGNORE,
}

internal fun hdmvRoute(streamType: Int): HdmvRoute = when (streamType) {
    0x02, 0x1B, 0x24 -> HdmvRoute.FIRST_VIDEO
    0xEA -> HdmvRoute.PLACEHOLDER_VIDEO
    0x83, 0x84 -> HdmvRoute.AC3_CORE
    0x85, 0x86 -> HdmvRoute.DTS_CORE
    0x80, 0xA1, 0xA2 -> HdmvRoute.PLACEHOLDER_AUDIO
    0x20, 0x90, 0x91, 0x92 -> HdmvRoute.IGNORE
    else -> HdmvRoute.DEFAULT
}

/** The codec a BD stream really carries; a placeholder keeps it in Format.codecs for track labels and warnings. */
internal fun hdmvCodec(streamType: Int): String? = when (streamType) {
    0x80 -> MimeTypes.AUDIO_RAW
    0x83 -> MimeTypes.AUDIO_TRUEHD
    0x84, 0xA1 -> MimeTypes.AUDIO_E_AC3
    0x85, 0x86 -> MimeTypes.AUDIO_DTS_HD
    0xA2 -> MimeTypes.AUDIO_DTS_EXPRESS
    0xEA -> MimeTypes.VIDEO_VC1
    else -> null
}

/**
 * Sample MIME of a placeholder track. It must read as neither audio nor video: ProgressiveMediaPeriod
 * rejects a seek inside the buffer when any audio/video queue cannot seek, and a placeholder queue never
 * holds a sample, so every skip would reload through the binary search. Every renderer reports this
 * type unsupported, so the track is never selected.
 */
internal const val BD_PLACEHOLDER_MIME = "application/x-kleer-bd-unsupported"

/** The container MIME keeps the group's audio/video type for the warnings: TrackGroup falls back to it for an untyped sample MIME. */
internal fun placeholderFormat(id: String?, trackType: Int, codec: String?, language: String?, roleFlags: Int): Format =
    Format.Builder().setId(id).setSampleMimeType(BD_PLACEHOLDER_MIME)
        .setContainerMimeType(if (trackType == C.TRACK_TYPE_VIDEO) MimeTypes.VIDEO_UNKNOWN else MimeTypes.AUDIO_UNKNOWN)
        .setCodecs(codec).setLanguage(language).setRoleFlags(roleFlags).build()

/** A track with a format but no samples; its packets are dropped unparsed. */
internal class PlaceholderPayloadReader(private val trackType: Int, private val codec: String?, private val language: String?,
    private val roleFlags: Int) : TsPayloadReader {
    override fun init(timestampAdjuster: TimestampAdjuster, output: ExtractorOutput, ids: TsPayloadReader.TrackIdGenerator) {
        ids.generateNewId()
        output.track(ids.trackId, trackType).format(placeholderFormat(ids.formatId, trackType, codec, language, roleFlags))
    }
    override fun seek() {}
    override fun consume(data: ParsableByteArray, flags: Int) = data.skipBytes(data.bytesLeft())
}

/** Bytes a [CoreAudioReader] needs to decide on a frame; every accepted or skipped frame is at least this long. */
internal const val AC3_CORE_HEAD = 8
internal const val DTS_CORE_HEAD = 16
/** PES packets a core track may go without a format before it becomes a placeholder (TrueHD sends ~1200 access units/s). */
internal const val CORE_MAX_PES_WITHOUT_FORMAT = 300
/**
 * TS packets (about 7 MiB) after which every core track still without a format becomes a placeholder,
 * even one whose PID carries no data. Kept well under DefaultLoadControl's 13 MiB pre-preparation
 * buffer, past which loading would stop and preparation would never finish.
 */
internal const val CORE_FORMAT_READ_LIMIT = 40_000

/**
 * Frame decision for TrueHD/DD+ PIDs: an AC-3 syncframe is forwarded (>0), an E-AC-3 one skipped (<0),
 * anything else (MLP access units) ends the PES (0). BD multiplexes TrueHD's AC-3 frames and MLP units
 * in separate PES packets of one PID.
 */
internal fun ac3CoreFrame(head: ByteArray): Int {
    if (head.size < AC3_CORE_HEAD || head[0] != 0x0B.toByte() || head[1] != 0x77.toByte()) return 0
    val size = try { Ac3Util.parseAc3SyncframeSize(head) } catch (_: RuntimeException) { -1 }
    if (size < AC3_CORE_HEAD) return 0
    return when ((head[5].toInt() and 0xFF) ushr 3) { in 0..8 -> size; in 11..16 -> -size; else -> 0 }
}

/**
 * Frame decision for DTS-HD PIDs: a core frame (sync 7FFE8001) is forwarded, an extension substream
 * (sync 64582025, which Media3's DtsReader would parse as DTS Express or reject) is skipped, anything
 * else ends the PES.
 */
internal fun dtsCoreFrame(head: ByteArray): Int {
    if (head.size < DTS_CORE_HEAD) return 0
    return when (head.int32(0)) {
        0x7FFE8001 -> (try { DtsUtil.getDtsFrameSize(head) } catch (_: RuntimeException) { -1 }).takeIf { it in 96..16384 } ?: 0
        0x64582025 -> dtsExtensionSize(head)?.let { -it } ?: 0
        else -> 0
    }
}

/** nuExtSSFsize of a DTS extension substream header (after sync: 8 user bits, 2 index bits, the size-type bit). */
internal fun dtsExtensionSize(head: ByteArray): Int? {
    if (head.size < 10) return null
    fun bits(from: Int, count: Int): Int {
        var value = 0
        for (bit in from until from + count) value = (value shl 1) or ((head[bit / 8].toInt() ushr (7 - bit % 8)) and 1)
        return value
    }
    val wide = bits(42, 1) == 1
    val headerSize = bits(43, if (wide) 12 else 8) + 1
    val frameSize = bits(if (wide) 55 else 51, if (wide) 20 else 16) + 1
    return frameSize.takeIf { it >= headerSize && it >= DTS_CORE_HEAD }
}

private fun ByteArray.int32(at: Int): Int =
    (this[at].toInt() and 0xFF shl 24) or (this[at + 1].toInt() and 0xFF shl 16) or (this[at + 2].toInt() and 0xFF shl 8) or (this[at + 3].toInt() and 0xFF)

/**
 * Feeds [inner] (Media3's Ac3Reader or DtsReader) only the frames [frame] accepts, walking each PES
 * frame by frame from its start; a frame it cannot size ends the PES. The PES time stamps only a PES's
 * first frame; later ones (or a PES without time) continue the inner reader's running clock, and with no
 * clock yet they are dropped, since Media3's readers fail playback on a sample without time.
 * A frame cut short by the PES end resets [inner] instead of being completed with unrelated bytes.
 * If no format appears (a stream without a core, an empty PID), [giveUp] turns the track into a
 * placeholder so preparation can finish; it is called after [CORE_MAX_PES_WITHOUT_FORMAT] PES packets,
 * at the end of input, or by [BdavPayloadReaderFactory] after [CORE_FORMAT_READ_LIMIT] TS packets.
 */
internal class CoreAudioReader(private val inner: ElementaryStreamReader, headBytes: Int, private val frame: (ByteArray) -> Int,
    private val codec: String?, private val language: String?, private val roleFlags: Int) : ElementaryStreamReader {
    private enum class State { HEAD, FORWARD, SKIP, DROP }
    private val head = ByteArray(headBytes)
    private val view = ParsableByteArray()
    private var state = State.DROP
    private var headLength = 0
    private var remaining = 0
    private var pesTimeUs = C.TIME_UNSET
    private var pesFlags = 0
    private var firstFrame = true
    private var forwarding = false
    private var innerTimed = false
    private var pesWithoutFormat = 0
    private var track: WatchedTrackOutput? = null
    private var formatId: String? = null
    var gaveUp = false
        private set

    private val needsFormat get() = !gaveUp && track?.formatSeen != true

    override fun createTracks(output: ExtractorOutput, ids: TsPayloadReader.TrackIdGenerator) {
        inner.createTracks(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = WatchedTrackOutput(output.track(id, type)).also { track = it }
            override fun endTracks() = output.endTracks()
            override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
        }, ids)
        formatId = ids.formatId
    }

    override fun seek() {
        inner.seek()
        innerTimed = false
        forwarding = false
        state = State.DROP
        headLength = 0
        remaining = 0
    }

    override fun packetStarted(timeUs: Long, flags: Int) {
        pesTimeUs = timeUs
        pesFlags = flags
        firstFrame = true
        forwarding = false
        headLength = 0
        remaining = 0
        state = if (gaveUp) State.DROP else State.HEAD
    }

    override fun consume(data: ParsableByteArray) {
        while (data.bytesLeft() > 0) {
            when (state) {
                State.HEAD -> {
                    val count = min(head.size - headLength, data.bytesLeft())
                    data.readBytes(head, headLength, count)
                    headLength += count
                    if (headLength == head.size) decide()
                }
                State.FORWARD -> {
                    val count = min(remaining, data.bytesLeft())
                    view.reset(data.data, data.position + count)
                    view.position = data.position
                    inner.consume(view)
                    data.skipBytes(count)
                    remaining -= count
                    if (remaining == 0) state = State.HEAD
                }
                State.SKIP -> {
                    val count = min(remaining, data.bytesLeft())
                    data.skipBytes(count)
                    remaining -= count
                    if (remaining == 0) state = State.HEAD
                }
                State.DROP -> data.skipBytes(data.bytesLeft())
            }
        }
    }

    private fun decide() {
        val size = frame(head)
        val first = firstFrame
        firstFrame = false
        headLength = 0
        when {
            size >= head.size && startInner(first) -> {
                view.reset(head, head.size)
                inner.consume(view)
                remaining = size - head.size
                state = if (remaining == 0) State.HEAD else State.FORWARD
            }
            size <= -head.size -> {
                remaining = -size - head.size
                state = if (remaining == 0) State.HEAD else State.SKIP
            }
            else -> state = State.DROP
        }
    }

    private fun startInner(first: Boolean): Boolean {
        if (forwarding) return true
        if (first && pesTimeUs != C.TIME_UNSET) {
            inner.packetStarted(pesTimeUs, pesFlags)
            innerTimed = true
        } else if (!innerTimed) return false
        forwarding = true
        return true
    }

    override fun packetFinished(isEndOfInput: Boolean) {
        if (state == State.FORWARD && remaining > 0) {
            inner.seek()
            innerTimed = false
        } else if (forwarding) inner.packetFinished(isEndOfInput)
        forwarding = false
        state = State.DROP
        headLength = 0
        if (needsFormat && (isEndOfInput || ++pesWithoutFormat >= CORE_MAX_PES_WITHOUT_FORMAT)) giveUp()
    }

    /** No core seen: show the track as its real, unsupported codec and stop feeding [inner]. */
    fun giveUp() {
        if (!needsFormat) return
        val output = track ?: return
        gaveUp = true
        state = State.DROP
        output.format(placeholderFormat(formatId, C.TRACK_TYPE_AUDIO, codec, language, roleFlags))
    }
}

/** Notes whether the wrapped reader ever output a format; forwards every call as made. */
internal class WatchedTrackOutput(private val delegate: TrackOutput) : TrackOutput {
    var formatSeen = false
        private set
    override fun format(format: Format) { formatSeen = true; delegate.format(format) }
    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean): Int = delegate.sampleData(input, length, allowEndOfInput)
    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int =
        delegate.sampleData(input, length, allowEndOfInput, sampleDataPart)
    override fun sampleData(data: ParsableByteArray, length: Int) = delegate.sampleData(data, length)
    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) = delegate.sampleData(data, length, sampleDataPart)
    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) =
        delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData)
}

/**
 * Payload readers for one BDAV extractor (one program). Non-IDR keyframes are allowed because BD H.264
 * uses open GOPs with sparse IDRs; without it a seek waits for the next IDR. No caption formats are
 * declared, as in DefaultExtractorsFactory, so no phantom CC track appears.
 */
internal class BdavPayloadReaderFactory(private val delegate: TsPayloadReader.Factory = DefaultTsPayloadReaderFactory(
    DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS,
    emptyList())) : TsPayloadReader.Factory {
    private var videoClaimed = false
    private var reads = 0
    private val cores = ArrayList<CoreAudioReader>()

    override fun createInitialPayloadReaders(): SparseArray<TsPayloadReader> {
        videoClaimed = false
        reads = 0
        cores.clear()
        return delegate.createInitialPayloadReaders()
    }

    override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? {
        val language = esInfo.language
        val roles = esInfo.roleFlags
        return when (hdmvRoute(streamType)) {
            HdmvRoute.DEFAULT -> delegate.createPayloadReader(streamType, esInfo)
            HdmvRoute.FIRST_VIDEO -> if (claimVideo()) delegate.createPayloadReader(streamType, esInfo) else null
            HdmvRoute.PLACEHOLDER_VIDEO ->
                if (claimVideo()) PlaceholderPayloadReader(C.TRACK_TYPE_VIDEO, hdmvCodec(streamType), language, roles) else null
            HdmvRoute.PLACEHOLDER_AUDIO -> PlaceholderPayloadReader(C.TRACK_TYPE_AUDIO, hdmvCodec(streamType), language, roles)
            HdmvRoute.AC3_CORE -> PesReader(CoreAudioReader(Ac3Reader(language, roles), AC3_CORE_HEAD, ::ac3CoreFrame,
                hdmvCodec(streamType), language, roles).also { cores += it })
            HdmvRoute.DTS_CORE -> PesReader(CoreAudioReader(DtsReader(language, roles, 4096), DTS_CORE_HEAD, ::dtsCoreFrame,
                hdmvCodec(streamType), language, roles).also { cores += it })
            HdmvRoute.IGNORE -> null
        }
    }

    private fun claimVideo(): Boolean {
        if (videoClaimed) return false
        videoClaimed = true
        return true
    }

    /** Called before each TsExtractor.read (one TS packet); a core still without a format at the limit becomes a placeholder. */
    fun onRead() {
        if (reads < CORE_FORMAT_READ_LIMIT && ++reads == CORE_FORMAT_READ_LIMIT) cores.forEach(CoreAudioReader::giveUp)
    }

    /** The whole file went by without a core: preparation must not wait for one. */
    fun onEndOfInput() = cores.forEach(CoreAudioReader::giveUp)
}
