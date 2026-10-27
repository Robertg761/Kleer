package app.kleer.playback

import android.content.Context
import android.media.MediaFormat
import android.os.Handler
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener

/**
 * Dolby Vision profile of a Dolby Vision track's codecs string, or null. Only meaningful when the track's sample
 * type is Dolby Vision: Media3 1.5.1 names profiles 1 to 7 `dvhe.0P.LL`, but profile 8 `hev1.08.LL` and profile 9
 * `avc3.09.LL` (DolbyVisionConfig), so the base codec's own names count too.
 */
internal fun dolbyVisionProfile(codecs: String?): Int? {
    val parts = codecs?.trim()?.split('.') ?: return null
    // Dolby Vision writes the profile as two digits; a plain HEVC string such as hvc1.2.4.L153 has one.
    if (parts.size < 2 || parts[0].lowercase() !in dolbyVisionPrefixes || parts[1].length != 2) return null
    return parts[1].toIntOrNull()
}

/**
 * Mime type of the backward-compatible base layer that an ordinary decoder can show, or null when the profile has
 * none. Profile 7 (UHD Blu-ray dual layer) carries HDR10 in its HEVC base layer; the enhancement NAL units are types
 * an HEVC decoder skips. Profile 5 has no compatible base layer: decoded plainly its colours are wrong.
 */
internal fun dolbyVisionBaseLayerMime(codecs: String?): String? {
    val prefix = codecs?.substringBefore('.')?.lowercase()
    return when (dolbyVisionProfile(codecs)) {
        4, 7, 8 -> MimeTypes.VIDEO_H265.takeIf { prefix in hevcNames }
        9 -> MimeTypes.VIDEO_H264.takeIf { prefix in avcNames }
        10 -> MimeTypes.VIDEO_AV1.takeIf { prefix == "dav1" || prefix == "av01" }
        else -> null
    }
}

/**
 * The base layer's mime type when a Dolby Vision track should be decoded as its base layer: no Dolby Vision decoder
 * of this device declares the track's profile, or one did and then failed ([forced]). Null keeps Media3's choice.
 */
internal fun dolbyVisionBaseLayerChoice(codecs: String?, deviceDecodesProfile: Boolean, forced: Boolean): String? =
    dolbyVisionBaseLayerMime(codecs)?.takeIf { forced || !deviceDecodesProfile }

/** A decode failure of a Dolby Vision track that its base layer could still play. */
internal fun canRetryOnDolbyVisionBaseLayer(error: Throwable): Boolean {
    val playback = error as? ExoPlaybackException ?: return false
    return canRetryOnDolbyVisionBaseLayer(playback.type == ExoPlaybackException.TYPE_RENDERER, playback.errorCode,
        playback.rendererFormat?.sampleMimeType, playback.rendererFormat?.codecs)
}

internal fun canRetryOnDolbyVisionBaseLayer(renderer: Boolean, errorCode: Int, sampleMimeType: String?, codecs: String?): Boolean =
    renderer && errorCode in 4000..4999 && sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION && dolbyVisionBaseLayerMime(codecs) != null

private val hevcNames = setOf("dvhe", "dvh1", "hev1", "hvc1")
private val avcNames = setOf("dvav", "dva1", "avc3", "avc1")
private val dolbyVisionPrefixes = hevcNames + avcNames + setOf("dav1", "av01")

/**
 * Remembers that this device's Dolby Vision decoder failed on real content, so later Dolby Vision tracks go straight to
 * their base layer instead of failing a second or two in and retrying. Keyed by the firmware build, so an update that
 * may fix the decoder gets another try.
 */
internal object DolbyVisionMemory {
    private const val FILE = "kleer_playback_device"
    private const val KEY = "dolby_vision_failed_on"

    fun failed(context: Context): Boolean = runCatching {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, null) == android.os.Build.FINGERPRINT
    }.getOrDefault(false)

    fun markFailed(context: Context) {
        runCatching { context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY, android.os.Build.FINGERPRINT).apply() }
    }
}

/**
 * Media3 1.5.1 falls back from Dolby Vision only for profiles 4, 8, 9 and 10. Without this a profile 7 remux goes to
 * whichever Dolby Vision decoder comes first, which on the Google TV Streamer is the AVC one, and fails mid-stream.
 */
@UnstableApi
internal class KleerVideoRenderer(
    context: Context, adapters: MediaCodecAdapter.Factory, selector: MediaCodecSelector, joiningMs: Long,
    decoderFallback: Boolean, handler: Handler?, listener: VideoRendererEventListener?, droppedFrames: Int,
    private val baseLayerOnly: () -> Boolean,
) : MediaCodecVideoRenderer(context, adapters, selector, joiningMs, decoderFallback, handler, listener, droppedFrames) {
    override fun getDecoderInfos(selector: MediaCodecSelector, format: Format, requiresSecureDecoder: Boolean): List<MediaCodecInfo> {
        val decoders = super.getDecoderInfos(selector, format, requiresSecureDecoder)
        if (format.sampleMimeType != MimeTypes.VIDEO_DOLBY_VISION) return decoders
        val native = decoders.any { it.mimeType == MimeTypes.VIDEO_DOLBY_VISION && it.isFormatSupported(format) }
        val base = dolbyVisionBaseLayerChoice(format.codecs, native, baseLayerOnly()) ?: return decoders
        return selector.getDecoderInfos(base, requiresSecureDecoder, false).ifEmpty { decoders }
    }

    /** Media3 writes the Dolby Vision profile into the codec format even for a plain decoder; give it the base layer. */
    override fun getMediaFormat(format: Format, codecMimeType: String, codecMaxValues: MediaCodecVideoRenderer.CodecMaxValues, codecOperatingRate: Float,
        deviceNeedsNoPostProcessWorkaround: Boolean, tunnelingAudioSessionId: Int): MediaFormat {
        val decoded = if (format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION && codecMimeType != MimeTypes.VIDEO_DOLBY_VISION)
            format.buildUpon().setSampleMimeType(codecMimeType).build() else format
        return super.getMediaFormat(decoded, codecMimeType, codecMaxValues, codecOperatingRate, deviceNeedsNoPostProcessWorkaround,
            tunnelingAudioSessionId)
    }
}

/** Default renderers with decoder fallback on and [KleerVideoRenderer] for video. */
@UnstableApi
internal class KleerRenderersFactory(context: Context, private val baseLayerOnly: () -> Boolean) : DefaultRenderersFactory(context) {
    init { setEnableDecoderFallback(true) }

    override fun buildVideoRenderers(context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean, eventHandler: Handler, eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long, out: ArrayList<Renderer>) {
        val first = out.size
        super.buildVideoRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, eventHandler,
            eventListener, allowedVideoJoiningTimeMs, out)
        val index = (first until out.size).firstOrNull { out[it] is MediaCodecVideoRenderer } ?: return
        out[index] = KleerVideoRenderer(context, codecAdapterFactory, mediaCodecSelector, allowedVideoJoiningTimeMs,
            enableDecoderFallback, eventHandler, eventListener, MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY, baseLayerOnly)
    }
}
