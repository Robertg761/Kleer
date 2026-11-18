package app.kleer.playback

import java.util.Locale

/** Plain description of a media track, decoupled from Media3's Format so labelling is unit-testable. */
internal data class TrackDescription(
    val type: TrackKind,
    val language: String? = null,
    val label: String? = null,
    val sampleMimeType: String? = null,
    val codecs: String? = null,
    val channelCount: Int = -1,
    val width: Int = -1,
    val height: Int = -1,
    val bitrate: Int = -1,
    val frameRate: Float = -1f,
    val forced: Boolean = false,
    val default: Boolean = false,
    val commentary: Boolean = false,
    val describesVideo: Boolean = false,
    val hearingImpaired: Boolean = false,
    val hdr: String? = null,
)

internal enum class TrackKind { AUDIO, TEXT, VIDEO }

/** Short codec names users recognise from release names and receiver displays. */
internal fun codecDisplayName(sampleMimeType: String?, codecs: String? = null): String? {
    val mime = sampleMimeType?.lowercase(Locale.ROOT) ?: return null
    val codec = codecs?.lowercase(Locale.ROOT).orEmpty()
    return when (mime) {
        "audio/mp4a-latm" -> "AAC"
        "audio/ac3" -> "Dolby Digital"
        "audio/eac3" -> if ("ec+3" in codec || "ec-3.joc" in codec) "Dolby Atmos" else "Dolby Digital+"
        "audio/eac3-joc" -> "Dolby Atmos"
        "audio/ac4" -> "Dolby AC-4"
        "audio/true-hd" -> "Dolby TrueHD"
        "audio/vnd.dts" -> "DTS"
        "audio/vnd.dts.hd", "audio/vnd.dts.hd;profile=lbr" -> "DTS-HD"
        "audio/vnd.dts.uhd;profile=p2" -> "DTS:X"
        "audio/opus" -> "Opus"
        "audio/vorbis" -> "Vorbis"
        "audio/flac" -> "FLAC"
        "audio/alac" -> "ALAC"
        "audio/mpeg", "audio/mpeg-l1", "audio/mpeg-l2" -> "MP3"
        "audio/raw" -> "PCM"
        "audio/3gpp", "audio/amr-wb" -> "AMR"
        "video/dolby-vision" -> "Dolby Vision"
        "video/hevc" -> "HEVC"
        "video/avc" -> "H.264"
        "video/av01" -> "AV1"
        "video/x-vnd.on2.vp9" -> "VP9"
        "video/x-vnd.on2.vp8" -> "VP8"
        "video/mp4v-es" -> "MPEG-4"
        "video/mpeg2" -> "MPEG-2"
        "video/mpeg" -> "MPEG"
        "video/wvc1", "video/vc1" -> "VC-1"
        "video/divx" -> "DivX"
        "video/3gpp" -> "H.263"
        // Blu-ray placeholder tracks (see Bdav.kt) keep the codec they really carry in codecs.
        BD_PLACEHOLDER_MIME, "video/x-unknown", "audio/x-unknown" -> codecs?.takeIf { '/' in it }?.let { codecDisplayName(it) }
        "application/pgs" -> "PGS"
        "application/vobsub" -> "VobSub"
        "application/dvbsubs" -> "DVB"
        "text/x-ssa" -> "SSA"
        "application/x-subrip" -> "SRT"
        "text/vtt" -> "WebVTT"
        "application/ttml+xml" -> "TTML"
        "application/cea-608", "application/cea-708" -> "CC"
        else -> null
    }
}

/**
 * Whether an unsupported video group is worth a warning: a video sample MIME, or a Blu-ray placeholder,
 * whose sample MIME is deliberately not video (see Bdav.kt). A group without either names no codec.
 */
internal fun warnsAsUnsupportedVideo(sampleMimeType: String?): Boolean =
    sampleMimeType.orEmpty().startsWith("video/") || sampleMimeType == BD_PLACEHOLDER_MIME

internal fun channelDescription(channels: Int): String? = when {
    channels <= 0 -> null
    channels == 1 -> "Mono"
    channels == 2 -> "Stereo"
    channels == 3 -> "2.1"
    channels == 6 -> "5.1"
    channels == 7 -> "6.1"
    channels == 8 -> "7.1"
    else -> "$channels ch"
}

/** Common resolution class; uses width too so 1920×800 scope films still read as 1080p. */
internal fun resolutionDescription(width: Int, height: Int): String? {
    if (height <= 0 && width <= 0) return null
    val classes = listOf(4320 to 7680, 2160 to 3840, 1440 to 2560, 1080 to 1920, 720 to 1280, 576 to 1024, 480 to 854, 360 to 640, 240 to 426)
    val byHeight = classes.firstOrNull { height >= it.first * 0.9 }
    val byWidth = classes.firstOrNull { width >= it.second * 0.9 }
    val chosen = listOfNotNull(byHeight, byWidth).maxByOrNull { it.first } ?: return if (height > 0) "${height}p" else null
    return when (chosen.first) { 4320 -> "8K"; 2160 -> "4K"; else -> "${chosen.first}p" }
}

private fun bitrateDescription(bitrate: Int): String? = when {
    bitrate <= 0 -> null
    bitrate >= 1_000_000 -> String.format(Locale.ROOT, "%.1f Mbps", bitrate / 1_000_000.0)
    else -> "${bitrate / 1_000} kbps"
}

/** One line per track, e.g. "English · 5.1 · Dolby Atmos · Commentary". */
internal fun trackLabel(track: TrackDescription, locale: Locale = Locale.getDefault()): String {
    val language = languageDisplayName(track.language, locale)
    val customLabel = track.label?.trim()?.takeIf { it.isNotEmpty() && it.length <= 80 && !it.equals(language, true) &&
        !it.equals(track.language, true) }
    val parts = mutableListOf<String>()
    when (track.type) {
        TrackKind.VIDEO -> {
            resolutionDescription(track.width, track.height)?.let(parts::add)
            track.hdr?.let(parts::add)
            codecDisplayName(track.sampleMimeType, track.codecs)?.takeIf { it != track.hdr }?.let(parts::add)
            bitrateDescription(track.bitrate)?.let(parts::add)
            customLabel?.let(parts::add)
            if (parts.isEmpty()) parts += "Video"
        }
        TrackKind.AUDIO -> {
            parts += language ?: customLabel ?: "Unknown language"
            channelDescription(track.channelCount)?.let(parts::add)
            codecDisplayName(track.sampleMimeType, track.codecs)?.let(parts::add)
            if (track.commentary) parts += "Commentary"
            if (track.describesVideo) parts += "Audio description"
            if (language != null) customLabel?.takeUnless { label -> parts.any { it.equals(label, true) } }?.let(parts::add)
        }
        TrackKind.TEXT -> {
            val closedCaptions = track.sampleMimeType?.lowercase(Locale.ROOT) in setOf("application/cea-608", "application/cea-708")
            if (closedCaptions && language == null && customLabel == null) return "Closed captions (if broadcast)"
            parts += language ?: customLabel ?: "Unknown language"
            if (track.forced) parts += "Forced"
            if (track.hearingImpaired) parts += "SDH"
            if (track.commentary) parts += "Commentary"
            if (language != null) customLabel?.takeUnless { label -> isRedundantSubtitleLabel(label, parts) }?.let(parts::add)
            codecDisplayName(subtitleFormat(track))?.takeIf { it in setOf("PGS", "VobSub", "DVB", "CC") }?.let(parts::add)
        }
    }
    return parts.joinToString(" · ")
}

/** Media3's MIME type for subtitles parsed during extraction (MimeTypes.APPLICATION_MEDIA3_CUES). */
internal const val MEDIA3_CUES_MIME_TYPE = "application/x-media3-cues"

/**
 * Embedded subtitles are parsed during extraction: the track then reads as Media3 cues and keeps
 * its original format (PGS, VobSub, DVB...) in codecs.
 */
internal fun subtitleFormat(track: TrackDescription): String? =
    if (track.sampleMimeType.equals(MEDIA3_CUES_MIME_TYPE, ignoreCase = true)) track.codecs else track.sampleMimeType

/**
 * A container label that adds nothing: a bare generic word ("Forced", "Full"), or only words the row already says
 * ("French Forced" on a forced French track). "French Full" stays: it is what tells that track from the forced one.
 */
private fun isRedundantSubtitleLabel(label: String, parts: List<String>): Boolean {
    fun words(text: String) = text.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
    if (label.lowercase(Locale.ROOT) in setOf("forced", "sdh", "subtitles", "subtitle", "full", "cc")) return true
    val said = parts.flatMap(::words).toSet()
    return words(label).all { it in said }
}

/** Append (2), (3)... to otherwise identical labels so every choice is distinguishable. */
internal fun disambiguateLabels(labels: List<String>): List<String> {
    val totals = labels.groupingBy { it }.eachCount()
    val seen = mutableMapOf<String, Int>()
    return labels.map { label ->
        if ((totals[label] ?: 0) < 2) label else {
            val index = (seen[label] ?: 0) + 1
            seen[label] = index
            "$label ($index)"
        }
    }
}

private val secondaryAudioName = Regex("""audio[\s._-]?descri|descriptive|visually[\s._-]?impaired|commentar|kommentar|comentari""", RegexOption.IGNORE_CASE)

/**
 * Sound made for a particular listener: scenes narrated for blind viewers, or a director talking over the film.
 * By the container's flags, or by the track's own name, because discs are often ripped with only the name
 * ("Original + Audiodescription").
 */
internal fun isSecondaryAudio(track: TrackDescription): Boolean =
    track.commentary || track.describesVideo || track.label?.let(secondaryAudioName::containsMatchIn) == true

/**
 * The ordinary track to play instead of [selected] when [selected] is narration or commentary: one in the same
 * language, the fullest first. Null when [selected] is ordinary or nothing else speaks its language. Media3 prefers
 * the codec the device handles natively, which on a TV is often the narrated Dolby Digital track of a disc whose
 * main track is DTS.
 */
internal fun ordinaryAudioInstead(tracks: List<TrackDescription>, selected: Int): Int? {
    val current = tracks.getOrNull(selected) ?: return null
    if (!isSecondaryAudio(current)) return null
    val language = normalizePlaybackLanguage(current.language)
    return tracks.withIndex().filter { (index, track) -> index != selected && !isSecondaryAudio(track) &&
        normalizePlaybackLanguage(track.language) == language }
        .maxWithOrNull(compareBy<IndexedValue<TrackDescription>> { it.value.channelCount }.thenBy { it.value.bitrate }.thenBy { -it.index })?.index
}

/**
 * The track to play instead of [selected] when the automatic choice landed on narration or commentary:
 * [ordinaryAudioInstead], or, when nothing ordinary speaks that language, the video's own main track (the one its
 * file marks as the default, else its first). A commentary that happens to be in the viewer's language is no reason
 * to play a film with somebody talking over it.
 */
internal fun mainAudioInstead(tracks: List<TrackDescription>, selected: Int): Int? {
    ordinaryAudioInstead(tracks, selected)?.let { return it }
    if (tracks.getOrNull(selected)?.let(::isSecondaryAudio) != true) return null
    val ordinary = tracks.withIndex().filter { !isSecondaryAudio(it.value) }
    return (ordinary.firstOrNull { it.value.default } ?: ordinary.firstOrNull())?.index
}

/**
 * What to show instead of the subtitle the player chose by itself ([selected], an index into [tracks]) when the viewer
 * cannot read it: null to leave the choice alone, the index of a track the file marks as default in a language they do
 * read, or -1 for no subtitle. Media3 shows the track a file marks as default whenever nothing in the wanted language
 * exists, and that mark is only the release's home market: a Japanese release of an American series plays its
 * English sound under Japanese subtitles. [readable]: the languages the viewer picked for subtitles and audio and the
 * device's own. A track without a language is left alone, and so is a forced one in the language being spoken.
 */
internal fun readableSubtitleInstead(tracks: List<TrackDescription>, selected: Int, audioLanguage: String?, readable: List<String>): Int? {
    val current = tracks.getOrNull(selected) ?: return null
    val language = normalizePlaybackLanguage(current.language) ?: return null
    val known = readable.mapNotNull(::normalizePlaybackLanguage)
    if (known.isEmpty() || known.any { sameLanguage(it, language) }) return null
    if (current.forced && sameLanguage(language, audioLanguage)) return null
    return tracks.indexOfFirst { track -> track.default && !track.forced && known.any { sameLanguage(it, track.language) } }
}

/**
 * The audio languages asked of the player, best first: the language the viewer chose, or else the device's own.
 * Without any, Media3 plays the track the file marks as its default before it looks at the device's language, and
 * that mark is only the release's home market: a German or Brazilian release of an English show marks its dub, and
 * its "forced" subtitles then follow the dub onto the screen with subtitles set to Off.
 */
internal fun preferredAudioLanguages(chosen: String?, device: List<String>): List<String> =
    normalizePlaybackLanguage(chosen)?.let(::listOf) ?: device.mapNotNull(::normalizePlaybackLanguage).distinct()

