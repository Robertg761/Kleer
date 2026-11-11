package app.kleer.playback

import android.content.Context
import android.media.MediaFormat
import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.RendererCapabilities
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

/** The codec a Dolby Vision codecs string is written for, whatever its profile; null when it names none. */
internal fun dolbyVisionCodecMime(codecs: String?): String? = when (codecs?.trim()?.substringBefore('.')?.lowercase()) {
    in hevcNames -> MimeTypes.VIDEO_H265
    in avcNames -> MimeTypes.VIDEO_H264
    "dav1", "av01" -> MimeTypes.VIDEO_AV1
    else -> null
}

/**
 * The base layer's mime type when a Dolby Vision track should be decoded as its base layer: no Dolby Vision decoder
 * of this device declares the track's profile, or one did and then failed ([forced]). Null keeps Media3's choice.
 */
internal fun dolbyVisionBaseLayerChoice(codecs: String?, deviceDecodesProfile: Boolean, forced: Boolean): String? =
    dolbyVisionBaseLayerMime(codecs)?.takeIf { forced || !deviceDecodesProfile }

/** A decode failure of a Dolby Vision track that its base layer could still play. */
@androidx.annotation.OptIn(UnstableApi::class)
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
 * Remembers which Dolby Vision profiles this device's decoder failed on, so later tracks of that profile go straight
 * to their base layer instead of failing a second or two in and retrying. A profile is recorded only when the same
 * file's base layer then played: a file that fails both ways is a bad file, and says nothing about the decoder. (One
 * mislabelled file used to switch Dolby Vision off for every title on a TV that plays it properly.) Kept per profile,
 * because a decoder that cannot take a profile 7 remux may be fine with profile 8, and keyed by the firmware build,
 * so an update that may fix the decoder gets another try.
 */
internal object DolbyVisionMemory {
    private const val FILE = "kleer_playback_device"
    private const val KEY = "dolby_vision_profiles_failed"
    /** The whole-device flag this replaced. It was set on the first failure of any kind, so it is not trusted. */
    private const val LEGACY_KEY = "dolby_vision_failed_on"

    fun failedProfiles(context: Context): Set<Int> = runCatching {
        parse(context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, null), android.os.Build.FINGERPRINT)
    }.getOrDefault(emptySet())

    fun markFailed(context: Context, profile: Int) {
        runCatching {
            val preferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            val known = parse(preferences.getString(KEY, null), android.os.Build.FINGERPRINT)
            preferences.edit().putString(KEY, format(android.os.Build.FINGERPRINT, known + profile)).remove(LEGACY_KEY).apply()
        }
    }

    /** Stored as the firmware build on one line and the profiles on the next. */
    internal fun format(fingerprint: String, profiles: Set<Int>): String = fingerprint + "\n" + profiles.sorted().joinToString(",")

    internal fun parse(stored: String?, fingerprint: String): Set<Int> {
        val lines = stored?.split('\n') ?: return emptySet()
        if (lines.size != 2 || lines[0] != fingerprint) return emptySet()
        return lines[1].split(',').mapNotNull { it.trim().toIntOrNull() }.toSet()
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
    /** Whether a track with these codecs must be decoded as its base layer; read on the playback thread. */
    private val baseLayerOnly: (codecs: String?) -> Boolean,
) : MediaCodecVideoRenderer(context, adapters, selector, joiningMs, decoderFallback, handler, listener, droppedFrames) {
    /**
     * A Dolby Vision track that no decoder declares (profile 7 on most TVs) is still playable through its base layer, so
     * report what the base layer's decoder supports instead of leaving the track unselected.
     */
    override fun supportsFormat(selector: MediaCodecSelector, format: Format): Int {
        val support = super.supportsFormat(selector, format)
        if (format.sampleMimeType != MimeTypes.VIDEO_DOLBY_VISION ||
            RendererCapabilities.getFormatSupport(support) == C.FORMAT_HANDLED) return support
        val base = dolbyVisionBaseLayerMime(format.codecs) ?: return support
        return super.supportsFormat(selector, format.buildUpon().setSampleMimeType(base).setCodecs(null).build())
    }

    override fun getDecoderInfos(selector: MediaCodecSelector, format: Format, requiresSecureDecoder: Boolean): List<MediaCodecInfo> {
        val decoders = super.getDecoderInfos(selector, format, requiresSecureDecoder)
        if (format.sampleMimeType != MimeTypes.VIDEO_DOLBY_VISION) return decoders
        val native = decoders.any { it.mimeType == MimeTypes.VIDEO_DOLBY_VISION && it.isFormatSupported(format) }
        val base = dolbyVisionBaseLayerChoice(format.codecs, native, baseLayerOnly(format.codecs)) ?: return decoders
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
