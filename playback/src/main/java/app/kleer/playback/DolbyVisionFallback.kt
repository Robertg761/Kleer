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

/** Dolby Vision profile of a codecs string such as `dvhe.07.06` or `dav1.10.09`, or null. */
internal fun dolbyVisionProfile(codecs: String?): Int? {
    val parts = codecs?.trim()?.split('.') ?: return null
    if (parts.size < 2 || parts[0].lowercase() !in dolbyVisionPrefixes) return null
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
        4, 7, 8 -> MimeTypes.VIDEO_H265.takeIf { prefix == "dvhe" || prefix == "dvh1" }
        9 -> MimeTypes.VIDEO_H264.takeIf { prefix == "dvav" || prefix == "dva1" }
        10 -> MimeTypes.VIDEO_AV1.takeIf { prefix == "dav1" }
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

private val dolbyVisionPrefixes = setOf("dvhe", "dvh1", "dvav", "dva1", "dav1")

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
