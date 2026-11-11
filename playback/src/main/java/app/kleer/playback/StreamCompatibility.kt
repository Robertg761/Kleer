package app.kleer.playback

import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import app.kleer.core.StreamDescriptor
import java.util.Locale
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Video traits a release name advertises (Torrentio/Comet style "2160p DV HDR10 HEVC"). */
data class StreamTraits(val dolbyVision: Boolean = false, val hdr10: Boolean = false, val hevc: Boolean = false,
    val tenBit: Boolean = false, val av1: Boolean = false, val discRelease: Boolean = false) {
    /** DV without an HDR10 base layer mentioned: usually profile 5, which needs a Dolby Vision decoder. */
    val dolbyVisionOnly: Boolean get() = dolbyVision && !hdr10
}

/** What this device's video decoders can do; probed once. */
data class DeviceVideoSupport(val dolbyVision: Boolean, val hevc: Boolean, val hevcMain10: Boolean, val av1: Boolean) {
    companion object {
        val Permissive = DeviceVideoSupport(dolbyVision = true, hevc = true, hevcMain10 = true, av1 = true)

        @Volatile private var probed: DeviceVideoSupport? = null

        /** The probe result if it already ran; never blocks (for composition). */
        fun cached(): DeviceVideoSupport? = probed

        /** Probe on a background thread so the first source list and quick resume never wait for MediaCodec. */
        fun warmUp() { if (probed == null) Thread({ current() }, "kleer-codec-probe").apply { isDaemon = true }.start() }

        /** Queries MediaCodec once per process (cached by Media3 as well); safe on any thread. */
        @androidx.annotation.OptIn(UnstableApi::class)
        fun current(): DeviceVideoSupport = probed ?: try {
            fun has(mime: String) = MediaCodecUtil.getDecoderInfos(mime, false, false).isNotEmpty()
            val hevcInfos = MediaCodecUtil.getDecoderInfos(MimeTypes.VIDEO_H265, false, false)
            val main10 = hevcInfos.any { info -> info.profileLevels.any {
                it.profile == android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                    it.profile == android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 } }
            DeviceVideoSupport(has(MimeTypes.VIDEO_DOLBY_VISION), hevcInfos.isNotEmpty(), main10, has(MimeTypes.VIDEO_AV1))
        } catch (_: Throwable) { Permissive }.also { probed = it }
    }
}

private val tokenSplit = Regex("[^a-z0-9+]+")
private val discTokens = setOf("bdmv", "bd25", "bd50", "bd66", "bd100")
private val completeBluray = Regex("complete[ ._-]+(?:uhd[ ._-]+)?blu-?ray")

/** Parse the stream's name, title, description and file name; never fetches anything. */
fun streamTraits(stream: StreamDescriptor): StreamTraits {
    fun field(json: JsonObject, key: String) = (json[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    val hints = stream.payload["behaviorHints"] as? JsonObject ?: JsonObject(emptyMap())
    val filename = field(hints, "filename")
    val text = listOf(field(stream.payload, "name"), field(stream.payload, "title"), field(stream.payload, "description"),
        filename).joinToString(" ").lowercase(Locale.ROOT)
    // "COMPLETE BLURAY" in the name of one .mkv is a boast about its source, not a disc folder.
    return streamTraitsFromText(text).let { if (it.discRelease && isSingleVideoFile(filename)) it.copy(discRelease = false) else it }
}

private val singleVideoExtensions = setOf("mkv", "mp4", "m4v", "avi", "mov", "webm", "wmv", "mpg", "mpeg")
internal fun isSingleVideoFile(filename: String): Boolean =
    filename.substringAfterLast('.', "").lowercase(Locale.ROOT) in singleVideoExtensions

internal fun streamTraitsFromText(text: String): StreamTraits {
    val lower = text.lowercase(Locale.ROOT)
    val tokens = lower.split(tokenSplit).filter { it.isNotEmpty() }.toSet()
    val dolbyVision = "dv" in tokens || "dovi" in tokens || "dolby vision" in lower || "dolbyvision" in tokens
    val hdr10 = "hdr" in tokens || "hdr10" in tokens || "hdr10+" in tokens || "hdr10plus" in tokens || "hlg" in tokens
    val hevc = "hevc" in tokens || "x265" in tokens || "h265" in tokens || "h 265" in lower || "h.265" in lower
    val tenBit = "10bit" in tokens || "10 bit" in lower || "10-bit" in lower || "hi10p" in tokens
    val av1 = "av1" in tokens
    // Full-disc releases: a BDMV folder, played (when one clip dominates) without track languages and with limited audio.
    val disc = tokens.any { it in discTokens } || completeBluray.containsMatchIn(lower)
    return StreamTraits(dolbyVision, hdr10, hevc, tenBit || hdr10 || dolbyVision, av1, disc)
}

/** A short warning for the source list, or null when nothing suggests a problem on this device. */
fun compatibilityNote(traits: StreamTraits, support: DeviceVideoSupport): String? = when {
    traits.av1 && !support.av1 -> "AV1 video · not supported by this device"
    traits.dolbyVisionOnly && !support.dolbyVision -> "Dolby Vision only · may show no picture on this device"
    traits.hevc && !support.hevc -> "HEVC video · not supported by this device"
    traits.hevc && traits.tenBit && !support.hevcMain10 -> "10-bit HEVC · may not play on this device"
    // Not a device limit, but quick resume should still prefer a remux of the same film.
    traits.discRelease -> "Blu-ray disc folder · audio and languages may be limited"
    else -> null
}

fun streamBingeGroup(stream: StreamDescriptor): String? =
    ((stream.payload["behaviorHints"] as? JsonObject)?.get("bingeGroup") as? JsonPrimitive)?.contentOrNull
        ?.takeIf { it.isNotBlank() && it.length <= 256 }

/**
 * Choose among a provider's playable streams, keeping the provider's own order: the same binge
 * group as the previous episode first (same release/quality), then streams this device can decode.
 */
fun <T> chooseStream(candidates: List<T>, stream: (T) -> StreamDescriptor, bingeGroup: String?,
    compatible: (StreamDescriptor) -> Boolean): T? {
    if (candidates.isEmpty()) return null
    if (bingeGroup != null) {
        candidates.firstOrNull { streamBingeGroup(stream(it)) == bingeGroup && compatible(stream(it)) }?.let { return it }
    }
    return candidates.firstOrNull { compatible(stream(it)) } ?: candidates.first()
}
