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
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.TsExtractor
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
internal class KleerRenderersFactory(context: Context, private val pcmOnly: Boolean) : DefaultRenderersFactory(context) {
    init {
        // Fall back to another (often software) decoder when the preferred hardware decoder cannot start.
        setEnableDecoderFallback(true)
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

/** Container extensions worth passing to the extractor ordering as a hint. */
private val hintableExtensions = setOf("mkv", "mk3d", "webm", "mp4", "m4v", "mov", "qt", "f4v", "3gp", "3g2", "avi", "divx",
    "ts", "m2t", "trp", "tsv", "mpg", "mpeg", "vob", "flv", "mp3", "aac", "ac3", "ec3", "flac", "ogg", "opus", "wav", "m4a")

internal fun extensionHint(name: String?): String? = name?.substringAfterLast('/')?.substringAfterLast('.', "")
    ?.lowercase(Locale.ROOT)?.takeIf { it in hintableExtensions }

/**
 * Extractors are tried in an order derived from the URL and Content-Type. Torrent URIs and opaque
 * debrid/proxy URLs carry neither, so an MP3-headed AVI could be sniffed as audio only. When the URL
 * itself has no usable extension, order the extractors by the file name the source declared.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun kleerExtractors(hintExtension: String?): ExtractorsFactory {
    val defaults = DefaultExtractorsFactory()
        // Seek in MP3/ADTS/AMR files that have no seek table instead of reporting them unseekable.
        .setConstantBitrateSeekingEnabled(true)
        // High-bitrate transport streams need a wider search window to find their duration.
        .setTsExtractorTimestampSearchBytes(TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES * 4)
    if (hintExtension == null) return defaults
    return HintedExtractorsFactory(defaults, hintExtension)
}

/**
 * The media source factory configures subtitle transcoding through these setters; a wrapper must
 * forward them, or embedded text tracks would reach the renderer untranscoded and fail playback.
 */
@androidx.annotation.OptIn(UnstableApi::class)
private class HintedExtractorsFactory(private val delegate: DefaultExtractorsFactory, private val hintExtension: String) : ExtractorsFactory {
    override fun experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled: Boolean): ExtractorsFactory {
        delegate.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled)
        return this
    }
    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory {
        delegate.setSubtitleParserFactory(subtitleParserFactory)
        return this
    }
    override fun createExtractors(): Array<Extractor> = delegate.createExtractors()
    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> {
        val own = extensionHint(uri.lastPathSegment)
        return delegate.createExtractors(if (own != null) uri else Uri.parse("hint:///media.$hintExtension"), responseHeaders)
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
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class FrameRateMatcher(context: Context) {
    private val television = context.getSystemService(android.app.UiModeManager::class.java)?.currentModeType ==
        android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
    private val enabled = television && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S
    private var view: androidx.media3.ui.PlayerView? = null
    private var player: androidx.media3.exoplayer.ExoPlayer? = null
    private var requested = 0f

    /** Media3 keeps its seamless-only estimate until the content frame rate is actually known. */
    fun configure(next: androidx.media3.exoplayer.ExoPlayer) {
        requested = 0f
        player = next
    }

    private var lastRate: Float? = null
    private var holder: android.view.SurfaceHolder? = null
    // A recreated surface (screensaver, Home and back) has no frame-rate vote: request it again.
    private val surfaceCallback = object : android.view.SurfaceHolder.Callback {
        override fun surfaceCreated(h: android.view.SurfaceHolder) { requested = 0f; lastRate?.let(::apply) }
        override fun surfaceChanged(h: android.view.SurfaceHolder, format: Int, width: Int, height: Int) {}
        override fun surfaceDestroyed(h: android.view.SurfaceHolder) { requested = 0f }
    }

    fun attach(next: androidx.media3.ui.PlayerView) {
        if (view === next) return
        clear()
        holder?.removeCallback(surfaceCallback)
        view = next
        holder = if (enabled) (next.videoSurfaceView as? android.view.SurfaceView)?.holder?.also { it.addCallback(surfaceCallback) } else null
    }

    fun apply(frameRate: Float?) {
        if (!enabled || frameRate == null || !frameRate.isFinite() || frameRate < 10f || frameRate > 240f) return
        lastRate = frameRate
        if (frameRate == requested) return
        player?.setVideoChangeFrameRateStrategy(androidx.media3.common.C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
        if (set(frameRate)) requested = frameRate
    }

    fun clear() {
        if (enabled && requested != 0f) set(0f)
        requested = 0f
        lastRate = null
    }

    /** The view went away: stop listening to its surface so the long-lived holder does not keep us. */
    fun detach() {
        clear()
        holder?.removeCallback(surfaceCallback)
        holder = null
        view = null
    }

    /** Engine released: also drop the player. */
    fun release() {
        detach()
        player = null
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
