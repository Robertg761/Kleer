package app.kleer.player

import app.kleer.playback.PlaybackTrack
import app.kleer.playback.normalizePlaybackLanguage
import app.kleer.playback.samePlaybackLanguage
import app.kleer.playback.samePlaybackVariant
import java.text.Collator
import java.util.Locale

/** Up to this many source/addon subtitles are listed one by one; more are listed by language. */
internal const val SUBTITLE_FLAT_LIMIT = 8
/** Kleer-rendered (source/addon) ids; embedded tracks use Media3 group ids (Media3Engine.emitTracks). */
private const val EXTERNAL_PREFIX = "external:"

/** A row in Audio & subtitles: one subtitle, or one language whose files open in their own list. */
internal sealed interface SubtitleEntry {
    /** Stable composition key: focus survives addon results arriving. */
    val key: String
    data class Track(val track: PlaybackTrack) : SubtitleEntry { override val key: String get() = track.id }
    data class Language(val name: String, val tracks: List<PlaybackTrack>) : SubtitleEntry {
        override val key: String get() = "language:$name"
        val selected: Boolean get() = tracks.any { it.selected }
        val summary: String get() = "$name · ${tracks.size} subtitles"
    }
}

/** "English · Addon (2)" -> "English": the engine's labels always start with the language it shows. */
internal fun subtitleLanguageName(track: PlaybackTrack): String =
    track.label.substringBefore(" · ").trim().ifEmpty { "Unknown language" }

/** Source/addon subtitles labelled [language], in engine order (source first, then addon ranking). */
internal fun subtitleVariants(subtitles: List<PlaybackTrack>, language: String?): List<PlaybackTrack> =
    if (language == null) emptyList() else subtitles.filter { it.id.startsWith(EXTERNAL_PREFIX) && subtitleLanguageName(it) == language }

/**
 * The row that now shows what the focused [entry] showed, when regrouping replaced it: the language a file was absorbed
 * into, or the first file of a language whose group was split up. Null while [entry] is still listed (its row kept
 * focus) or once its subtitles are gone.
 */
internal fun subtitleFocusSuccessor(entry: SubtitleEntry, entries: List<SubtitleEntry>): SubtitleEntry? {
    if (entries.any { it.key == entry.key }) return null
    return when (entry) {
        is SubtitleEntry.Track -> entries.firstOrNull { it is SubtitleEntry.Language && it.tracks.any { track -> track.id == entry.track.id } }
        is SubtitleEntry.Language -> entries.firstOrNull {
            it is SubtitleEntry.Track && it.track.id.startsWith(EXTERNAL_PREFIX) && subtitleLanguageName(it.track) == entry.name
        }
    }
}

/**
 * The focus anchor once [gained] takes focus. A row that regrouping removed while focused stays the anchor until focus
 * reaches its successor: out of touch mode Compose hands the lost focus straight to the row nearest the dialog's top,
 * and that row must not erase where focus belongs.
 */
internal fun subtitleFocusAnchor(anchor: SubtitleEntry?, gained: SubtitleEntry, entries: List<SubtitleEntry>): SubtitleEntry {
    if (anchor == null) return gained
    val successor = subtitleFocusSuccessor(anchor, entries)
    return if (successor != null && successor.key != gained.key) anchor else gained
}

/**
 * Embedded tracks first, as listed. Up to [flatLimit] source/addon subtitles follow in engine order; a longer list
 * is grouped by language (remembered tag, same base language, device languages in order, then alphabetical,
 * untagged last) so the subtitle size and appearance rows stay a few remote presses away.
 */
internal fun subtitleEntries(subtitles: List<PlaybackTrack>, preferredLanguage: String?, deviceLanguages: List<String>,
    locale: Locale = Locale.getDefault(), flatLimit: Int = SUBTITLE_FLAT_LIMIT): List<SubtitleEntry> {
    val (external, embedded) = subtitles.partition { it.id.startsWith(EXTERNAL_PREFIX) }
    val direct: List<SubtitleEntry> = embedded.map { SubtitleEntry.Track(it) }
    if (external.size <= flatLimit) return direct + external.map { SubtitleEntry.Track(it) }
    val preferred = normalizePlaybackLanguage(preferredLanguage)
    fun rank(tracks: List<PlaybackTrack>): Int {
        val tags = tracks.mapNotNull { it.language }.distinct()
        if (tags.isEmpty()) return Int.MAX_VALUE // no recognisable tag: last, like the engine's U+FFFF rule
        // The remembered variant under any spelling (pob vs pt-br), as the engine's flat order and automatic choice do.
        if (preferred != null && (preferred in tags || tags.any { samePlaybackVariant(it, preferred) })) return 0
        if (preferred != null && tags.any { samePlaybackLanguage(it, preferred) }) return 1
        val device = deviceLanguages.indexOfFirst { d -> tags.any { samePlaybackLanguage(it, d) } }
        return if (device >= 0) 2 + device else Int.MAX_VALUE - 1
    }
    val collator = Collator.getInstance(locale).apply { strength = Collator.SECONDARY }
    // groupBy keeps engine order inside each language; a language with one file stays a direct row.
    return direct + external.groupBy(::subtitleLanguageName).map { (name, tracks) -> Triple(rank(tracks), name, tracks) }
        .sortedWith(compareBy<Triple<Int, String, List<PlaybackTrack>>> { it.first }.thenComparator { a, b -> collator.compare(a.second, b.second) })
        .map { (_, name, tracks) -> tracks.singleOrNull()?.let { SubtitleEntry.Track(it) } ?: SubtitleEntry.Language(name, tracks) }
}
