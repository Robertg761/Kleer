package app.kleer.playback

import android.content.Context
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import java.util.Locale

/**
 * Process-wide audio output policy. Some receivers/soundbars advertise bitstream formats they then
 * refuse; after one such failure Kleer decodes to PCM for the rest of the process.
 */
internal object AudioOutputPolicy {
    @Volatile var passthroughDisabled = false
}

/** Encoded (bitstream) audio formats a TV may pass through to a receiver instead of decoding. */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun isBitstreamAudio(sampleMimeType: String?): Boolean = sampleMimeType?.lowercase(Locale.ROOT) in setOf(
    MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC, MimeTypes.AUDIO_AC4, MimeTypes.AUDIO_TRUEHD,
    MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS, MimeTypes.AUDIO_DTS_X,
).map { it.lowercase(Locale.ROOT) }

@androidx.annotation.OptIn(UnstableApi::class)
internal class KleerRenderersFactory(context: Context, private val pcmOnly: Boolean,
    private val subtitleDelay: SubtitleDelay = SubtitleDelay()) : DefaultRenderersFactory(context) {
    init {
        // Fall back to another (often software) decoder when the preferred hardware decoder cannot start.
        setEnableDecoderFallback(true)
        // The bundled FFmpeg audio decoder (vendor/media3-decoder-ffmpeg) comes after the platform's decoders and
        // passthrough: it only takes formats the device cannot play itself (DTS, TrueHD, AC-3 on many phones).
        setExtensionRendererMode(EXTENSION_RENDERER_MODE_ON)
    }

    override fun buildTextRenderers(context: Context, output: androidx.media3.exoplayer.text.TextOutput, outputLooper: android.os.Looper,
        extensionRendererMode: Int, out: ArrayList<Renderer>) {
        val defaults = ArrayList<Renderer>()
        super.buildTextRenderers(context, output, outputLooper, extensionRendererMode, defaults)
        defaults.mapTo(out) { DelayedTextRenderer(it, subtitleDelay) }
    }

    override fun buildVideoRenderers(context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean, eventHandler: Handler, eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long, out: ArrayList<Renderer>) {
        val defaults = ArrayList<Renderer>()
        super.buildVideoRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, eventHandler,
            eventListener, allowedVideoJoiningTimeMs, defaults)
        out += DolbyVisionFallbackVideoRenderer(context, codecAdapterFactory, mediaCodecSelector, allowedVideoJoiningTimeMs,
            enableDecoderFallback, eventHandler, eventListener, MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY)
        out += defaults.filterNot { it is MediaCodecVideoRenderer }
    }

    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink? {
        if (!pcmOnly) return super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams)
        // No Context: the sink keeps the stereo PCM capabilities instead of following HDMI/ARC reports.
        @Suppress("DEPRECATION")
        return DefaultAudioSink.Builder().setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
            .setEnableFloatOutput(enableFloatOutput).setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams).build()
    }
}

/**
 * The user's subtitle timing, shared between the engine (main thread) and the text renderer (playback
 * thread). Positive values show subtitles later.
 */
internal class SubtitleDelay {
    @Volatile var delayUs: Long = 0L
}

/**
 * Applies [SubtitleDelay] to embedded subtitles. Media3 1.5.1 has no offset API for them and its
 * TextRenderer is final, so this forwards everything and renders cues for the position minus the delay:
 * cues already read stay queued in the renderer until their shifted time comes (positive delay), and
 * cues ahead are read from the buffered sample queue early (negative delay).
 *
 * ExoPlayer hands the final stream's end position only to a TextRenderer it recognises by type. Without
 * it a delayed renderer could hold cues past the end of the media and never report ended, so it reports
 * ended once its final stream has been read to the end; the player still waits for the period's duration
 * and the other renderers before ending playback.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class DelayedTextRenderer(private val renderer: Renderer, private val delay: SubtitleDelay) :
    androidx.media3.exoplayer.ForwardingRenderer(renderer) {
    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        renderer.render(delayedRenderPositionUs(positionUs, delay.delayUs), elapsedRealtimeUs)
    }

    override fun isEnded(): Boolean = renderer.isEnded || (renderer.isCurrentStreamFinal && renderer.hasReadStreamToEnd())
}

/**
 * Renderer time to render text for. Renderer positions carry Media3's renderer offset (10^12 µs for the
 * first period), so subtracting even the largest allowed delay cannot go negative; the floor is a guard.
 */
internal fun delayedRenderPositionUs(positionUs: Long, delayUs: Long): Long =
    if (delayUs == 0L) positionUs else (positionUs - delayUs).coerceAtLeast(0L)

/** Container extensions worth passing to the extractor ordering as a hint. */
private val hintableExtensions = setOf("mkv", "mk3d", "webm", "mp4", "m4v", "mov", "qt", "f4v", "3gp", "3g2", "avi", "divx",
    "ts", "m2t", "trp", "tsv", "m2ts", "mts", "mpg", "mpeg", "vob", "flv", "mp3", "aac", "ac3", "ec3", "flac", "ogg", "opus", "wav", "m4a")
/** Names Blu-ray and AVCHD clips use; Media3 does not know them, so the BDAV extractor is tried first for them. */
private val bdavExtensions = setOf("m2ts", "mts")

/** Media3 1.5.1's TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES (600 packets of 188 bytes), which is unstable API. */
private const val MEDIA3_TS_TIMESTAMP_SEARCH_BYTES = 600 * 188
/** High-bitrate transport streams need a wider search window to find their duration. */
private const val TS_TIMESTAMP_SEARCH_BYTES = MEDIA3_TS_TIMESTAMP_SEARCH_BYTES * 4
/**
 * Blu-ray transport streams reach 48 Mbps (UHD discs 128 Mbps) with PCRs up to 100 ms apart, about 1.6 MB
 * at worst; a window without a PCR leaves the file without a duration and unseekable. Only the start-up
 * duration read and each binary-search seek step read this much.
 */
internal const val BDAV_TIMESTAMP_SEARCH_BYTES = MEDIA3_TS_TIMESTAMP_SEARCH_BYTES * 16

internal fun extensionHint(name: String?): String? = name?.substringAfterLast('/')?.substringAfterLast('.', "")
    ?.lowercase(Locale.ROOT)?.takeIf { it in hintableExtensions }

/**
 * Extractors are tried in an order derived from the URL and Content-Type. Torrent URIs and opaque
 * debrid/proxy URLs carry neither, so an MP3-headed AVI could be sniffed as audio only. When the URL
 * itself has no usable extension, order the extractors by the file name the source declared.
 * [matroskaFrameRate] exposes each MKV video track's declared frame rate (see DeclaredFrameRate.kt).
 * Blu-ray/AVCHD (192-byte packet) transport streams get their own extractor (see Bdav.kt).
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun kleerExtractors(hintExtension: String?, matroskaFrameRate: Boolean = false): ExtractorsFactory {
    val defaults = DefaultExtractorsFactory()
        // Seek in MP3/ADTS/AMR files that have no seek table instead of reporting them unseekable.
        .setConstantBitrateSeekingEnabled(true)
        .setTsExtractorTimestampSearchBytes(TS_TIMESTAMP_SEARCH_BYTES)
    return KleerExtractorsFactory(defaults, hintExtension, matroskaFrameRate)
}

/**
 * BDAV goes first when the name says .m2ts/.mts and last otherwise: it only claims files whose packets
 * are 192 bytes apart, so a plain TS named .m2ts still reaches TsExtractor, and an extensionless debrid
 * link is tried with every default extractor before it.
 */
internal fun <T> orderWithBdav(base: List<T>, bdav: T, first: Boolean): List<T> = if (first) listOf(bdav) + base else base + bdav

/**
 * The media source factory configures subtitle transcoding through these setters; a wrapper must
 * forward them, or embedded text tracks would reach the renderer untranscoded and fail playback.
 * They are also kept here because a substituted MatroskaExtractor and the BDAV extractor must be built the same way.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class KleerExtractorsFactory(private val delegate: ExtractorsFactory, private val hintExtension: String?,
    private val matroskaFrameRate: Boolean,
    private val bdav: (textTranscoding: Boolean, SubtitleParser.Factory) -> Extractor = { transcoding, parsers ->
        BdavExtractor.create(transcoding, parsers, BDAV_TIMESTAMP_SEARCH_BYTES)
    }) : ExtractorsFactory {
    // DefaultExtractorsFactory's own defaults; the setters run on the main thread, createExtractors on loaders.
    @Volatile private var textTranscoding = true
    @Volatile private var subtitleParserFactory: SubtitleParser.Factory = DefaultSubtitleParserFactory()

    override fun experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled: Boolean): ExtractorsFactory {
        delegate.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled)
        textTranscoding = textTrackTranscodingEnabled
        return this
    }
    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory {
        delegate.setSubtitleParserFactory(subtitleParserFactory)
        this.subtitleParserFactory = subtitleParserFactory
        return this
    }
    override fun createExtractors(): Array<Extractor> =
        orderWithBdav(substitute(delegate.createExtractors()).asList(), bdav(textTranscoding, subtitleParserFactory),
            first = hintExtension in bdavExtensions).toTypedArray()
    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> {
        val named = extensionHint(uri.lastPathSegment)
        val hinted = if (hintExtension == null || named != null) uri else Uri.parse("hint:///media.$hintExtension")
        return orderWithBdav(substitute(delegate.createExtractors(hinted, responseHeaders)).asList(),
            bdav(textTranscoding, subtitleParserFactory), first = (named ?: hintExtension) in bdavExtensions).toTypedArray()
    }

    /**
     * Mirrors DefaultExtractorsFactory's `MatroskaExtractor(subtitleParserFactory, matroskaFlags |
     * (textTrackTranscodingEnabled ? 0 : FLAG_EMIT_RAW_SUBTITLE_DATA))`. Kleer never sets matroskaFlags;
     * if it starts to, pass them here too. Subclasses (none today) are left alone.
     */
    private fun substitute(extractors: Array<Extractor>): Array<Extractor> {
        if (!matroskaFrameRate) return extractors
        return Array(extractors.size) { index ->
            val extractor = extractors[index]
            if (extractor.javaClass != MatroskaExtractor::class.java) extractor else FrameRateTaggingExtractor(
                DurationRecordingMatroskaExtractor(subtitleParserFactory, if (textTranscoding) 0 else MatroskaExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA))
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun isDolbyVisionProfile7(format: Format): Boolean =
    format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION &&
        try { MediaCodecUtil.getCodecProfileAndLevel(format)?.first == CodecProfileLevel.DolbyVisionProfileDvheDtb }
        catch (_: Exception) { false }

/**
 * Dolby Vision profile 7 (dual-layer UHD Blu-ray remuxes) carries a standard HDR10 HEVC base layer;
 * its enhancement layer and RPU travel in NAL unit types plain HEVC decoders skip. Media3 1.5.1 maps
 * profiles 4 and 8 to HEVC but not 7, so without a Dolby Vision decoder the picture would stay black.
 * Only when no DV decoder exists, decode the base layer with HEVC. Profile 5 is left alone: its
 * IPT colour space would show wrong colours on a plain decoder.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class DolbyVisionFallbackVideoRenderer(context: Context, adapterFactory: androidx.media3.exoplayer.mediacodec.MediaCodecAdapter.Factory,
    selector: MediaCodecSelector, allowedJoiningTimeMs: Long, enableDecoderFallback: Boolean, handler: Handler,
    listener: VideoRendererEventListener, maxDroppedFrames: Int) :
    MediaCodecVideoRenderer(context, adapterFactory, selector, allowedJoiningTimeMs, enableDecoderFallback, handler, listener, maxDroppedFrames) {

    private fun baseLayer(format: Format): Format = format.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H265).setCodecs(null).build()

    override fun supportsFormat(mediaCodecSelector: MediaCodecSelector, format: Format): Int {
        val support = super.supportsFormat(mediaCodecSelector, format)
        if (!isDolbyVisionProfile7(format) || RendererCapabilities.getFormatSupport(support) == androidx.media3.common.C.FORMAT_HANDLED) return support
        return super.supportsFormat(mediaCodecSelector, baseLayer(format))
    }

    override fun getDecoderInfos(mediaCodecSelector: MediaCodecSelector, format: Format, requiresSecureDecoder: Boolean): List<MediaCodecInfo> {
        val infos = super.getDecoderInfos(mediaCodecSelector, format, requiresSecureDecoder)
        if (infos.isNotEmpty() || !isDolbyVisionProfile7(format)) return infos
        val hevc = mediaCodecSelector.getDecoderInfos(MimeTypes.VIDEO_H265, requiresSecureDecoder, false)
        return MediaCodecUtil.getDecoderInfosSortedByFormatSupport(hevc, baseLayer(format))
    }

    override fun getMediaFormat(format: Format, codecMimeType: String, codecMaxValues: CodecMaxValues, codecOperatingRate: Float,
        deviceNeedsNoPostProcessWorkaround: Boolean, tunnelingAudioSessionId: Int): MediaFormat {
        val mediaFormat = super.getMediaFormat(format, codecMimeType, codecMaxValues, codecOperatingRate,
            deviceNeedsNoPostProcessWorkaround, tunnelingAudioSessionId)
        // Media3 copies the Dolby Vision profile into KEY_PROFILE; an HEVC decoder needs an HEVC profile.
        if (format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION && codecMimeType == MimeTypes.VIDEO_H265) {
            mediaFormat.setInteger(MediaFormat.KEY_PROFILE, CodecProfileLevel.HEVCProfileMain10)
        }
        return mediaFormat
    }
}

/**
 * On Android 12+ TVs, ask the display to switch to the content's frame rate even when the switch is
 * not seamless; the system then follows the user's "Match content frame rate" setting (Never /
 * Seamless only / Always). Media3's default only requests seamless switches, so 24p films judder on
 * 60 Hz output for users who chose "Always". Phones keep Media3's default behaviour.
 * The rate comes from the container (MP4, MKV DefaultDuration, HLS/DASH manifests) or, when it
 * declares none, from the timestamps of rendered frames (TS, AVI, MPG).
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class FrameRateMatcher(context: Context) {
    private val television = context.getSystemService(android.app.UiModeManager::class.java)?.currentModeType ==
        android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
    internal val enabled = television && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S
    private val main = Handler(android.os.Looper.getMainLooper())
    private var view: androidx.media3.ui.PlayerView? = null
    private var frameListener: RenderedFrameRateListener? = null
    // Its source is the current player; the bookkeeping lives apart from Android (see FrameRateVote).
    private val votes = FrameRateVote<androidx.media3.exoplayer.ExoPlayer>(enabled, ::vote)

    /** Media3 keeps its seamless-only estimate until the content frame rate is actually known. */
    fun configure(next: androidx.media3.exoplayer.ExoPlayer) {
        removeFrameListener()
        votes.begin(next)
        if (!enabled) return
        // The listener reports at most once, on the playback thread; a report for a replaced or cleared player is dropped.
        val listener = RenderedFrameRateListener { rate -> main.post { votes.report(next, rate) } }
        try { next.setVideoFrameMetadataListener(listener); frameListener = listener } catch (_: RuntimeException) {}
    }

    private fun removeFrameListener() {
        val listener = frameListener ?: return
        frameListener = null
        try { votes.source?.clearVideoFrameMetadataListener(listener) } catch (_: RuntimeException) {}
    }

    private var holder: android.view.SurfaceHolder? = null
    // A recreated surface (screensaver, Home and back) has no frame-rate vote: request it again.
    private val surfaceCallback = object : android.view.SurfaceHolder.Callback {
        override fun surfaceCreated(h: android.view.SurfaceHolder) { votes.surfaceLost(); votes.renew() }
        override fun surfaceChanged(h: android.view.SurfaceHolder, format: Int, width: Int, height: Int) {}
        override fun surfaceDestroyed(h: android.view.SurfaceHolder) { votes.surfaceLost() }
    }

    fun attach(next: androidx.media3.ui.PlayerView) {
        if (view === next) return
        votes.withdraw()
        holder?.removeCallback(surfaceCallback)
        view = next
        holder = if (enabled) (next.videoSurfaceView as? android.view.SurfaceView)?.holder?.also { it.addCallback(surfaceCallback) } else null
        // A replacement view keeps the source's rate: its surface callback requests it, or now if the surface exists.
        if (holder?.surface?.isValid == true) votes.renew()
    }

    fun apply(frameRate: Float?) = votes.apply(frameRate)

    /**
     * The source ended: withdraw the vote, forget its rate and let go of its player. A rate report the
     * player posted just before (or during) its release then finds no source and cannot vote again.
     */
    fun clear() {
        removeFrameListener()
        votes.end()
    }

    /** The view went away: stop listening to its surface so the long-lived holder does not keep us. */
    fun detach() {
        votes.withdraw()
        holder?.removeCallback(surfaceCallback)
        holder = null
        view = null
    }

    /** Engine released: also drop the player. */
    fun release() {
        detach()
        clear()
    }

    private fun vote(rate: Float): Boolean {
        if (rate != 0f) votes.source?.setVideoChangeFrameRateStrategy(androidx.media3.common.C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
        return set(rate)
    }

    @android.annotation.SuppressLint("NewApi")
    private fun set(rate: Float): Boolean {
        val surface = (view?.videoSurfaceView as? android.view.SurfaceView)?.holder?.surface ?: return false
        if (!surface.isValid) return false
        return try {
            surface.setFrameRate(rate, android.view.Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                android.view.Surface.CHANGE_FRAME_RATE_ALWAYS)
            true
        } catch (_: RuntimeException) { false }
    }
}

/**
 * The display-mode vote of [FrameRateMatcher], kept apart from Android so source switches are
 * unit-testable. Only reports from [source] (the current player) count; [vote] asks the surface for a
 * rate (0 withdraws it) and says whether the surface took it.
 */
internal class FrameRateVote<P : Any>(private val enabled: Boolean, private val vote: (Float) -> Boolean) {
    var source: P? = null
        private set
    // The rate this source's display mode was chosen for; kept across view and surface changes.
    private var lastRate: Float? = null
    private var rateChanges = 0
    private var requested = 0f

    /** A new player. A vote still standing is withdrawn first: a source that never reports a rate must not keep the last mode. */
    fun begin(next: P) {
        withdraw()
        forget()
        source = next
    }

    /** The source ended: withdraw its vote and forget it, so reports its player still has queued are dropped. */
    fun end() {
        withdraw()
        forget()
        source = null
    }

    /** A rate measured on [from]'s rendered frames, posted from the playback thread. */
    fun report(from: P, rate: Float) { if (from === source) apply(rate) }

    fun apply(frameRate: Float?) {
        if (!enabled || source == null || frameRate == null || !frameRate.isFinite() || frameRate < 10f || frameRate > 240f) return
        val target = frameRateTarget(lastRate, rateChanges, snapFrameRate(frameRate))
        if (target != lastRate) rateChanges++
        lastRate = target
        if (target != requested && vote(target)) requested = target
    }

    /** The surface was destroyed or recreated, and its vote with it. */
    fun surfaceLost() { requested = 0f }

    /** Ask again for the source's rate: a recreated surface or a new view. */
    fun renew() { lastRate?.let(::apply) }

    fun withdraw() {
        if (enabled && requested != 0f) vote(0f)
        requested = 0f
    }

    private fun forget() {
        lastRate = null
        rateChanges = 0
    }
}

/**
 * The rate a source's display mode should follow when [next] arrives. Each non-seamless switch blanks
 * a TV for seconds, so a mode that already shows [next] evenly is kept (adaptive renditions such as
 * 1080p50 / 540p25), and after [MAX_FRAME_RATE_CHANGES] different rates a source keeps its mode.
 */
internal fun frameRateTarget(held: Float?, changes: Int, next: Float): Float = when {
    held == null -> next
    showsFrameRateEvenly(held, next) || changes >= MAX_FRAME_RATE_CHANGES -> held
    else -> next
}

/** The first rate, plus one correction (30 then 60, or a mixed-rate ladder); never an oscillation. */
internal const val MAX_FRAME_RATE_CHANGES = 2

/**
 * True when a display mode chosen for [held] fps already shows [next] fps evenly: the same rate or an
 * exact divisor (30 on 60, 25 on 50, 23.976 on 47.952). 24 on 60 or 23.976 on 24 are not even.
 */
internal fun showsFrameRateEvenly(held: Float, next: Float): Boolean {
    if (!(held > 0f) || !(next > 0f) || !held.isFinite() || !next.isFinite()) return false
    val ratio = held / next
    val multiple = kotlin.math.round(ratio)
    return multiple >= 1f && kotlin.math.abs(ratio - multiple) <= multiple * 0.0002f
}
