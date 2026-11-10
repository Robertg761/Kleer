package app.kleer.playback.torrent

import app.kleer.playback.MAX_SUBTITLE_DOWNLOAD_BYTES
import app.kleer.playback.foldWord
import app.kleer.playback.languageTagForWord
import app.kleer.playback.sameLanguage
import java.util.Locale

/**
 * A subtitle file shipped inside the torrent, matched to the selected video by name, folder or episode.
 * [language] is a tag normalizePlaybackLanguage accepts, or null when the path names none.
 */
internal data class TorrentSubtitleCandidate(val file: TorrentFile, val language: String?, val forced: Boolean,
    val hearingImpaired: Boolean, val score: Int) {
    val name: String get() = file.path.replace('\\', '/').substringAfterLast('/')
}

// Text formats SubtitlePayload decodes. VobSub (.idx/.sub), PGS (.sup) and archives have no parser here.
private val textSubtitleExtensions = setOf("srt", "vtt", "webvtt", "ass", "ssa", "ttml", "dfxp")
/** MicroDVD .sub is text; a VobSub .sub (MPEG-PS bitmaps) is usually several MiB and has an .idx beside it. */
private const val MAX_MICRODVD_BYTES = 2L * 1024 * 1024
private const val MAX_TORRENT_SUBTITLES = 40
/** Files per language kept before any language keeps more, when there are over [MAX_TORRENT_SUBTITLES]. */
private const val PER_LANGUAGE_FIRST = 4
private val subtitleFolders = setOf("subs", "sub", "subtitles", "subtitle", "subpack")
private val forcedWords = setOf("forced", "foreign", "signs", "songs")
private val hearingImpairedWords = setOf("sdh", "cc", "hoh")
/** Words that may sit between a language and the extension without naming anything. */
private val neutralWords = setOf("sub", "subs", "subtitle", "subtitles", "full", "complete", "default", "commentary",
    "dialogue", "dialog", "america", "american")
/** A word after (or before) a base language that selects a regional variant: "pt.BR", "Spanish (Latin America)". */
private val regionWords = mapOf(
    "419" to "es-419", "la" to "es-419", "lat" to "es-419", "latam" to "es-419", "latin" to "es-419", "latino" to "es-419",
    "america" to "es-419", "american" to "es-419", "mx" to "es-419",
    "br" to "pt-br", "bra" to "pt-br", "brazil" to "pt-br", "brasil" to "pt-br", "brazilian" to "pt-br",
    "cn" to "zh-hans", "sg" to "zh-hans", "hans" to "zh-hans", "chs" to "zh-hans", "sc" to "zh-hans", "simplified" to "zh-hans",
    "tw" to "zh-hant", "hk" to "zh-hant", "hant" to "zh-hant", "cht" to "zh-hant", "tc" to "zh-hant", "traditional" to "zh-hant",
)
private val wordSeparators = Regex("[._\\-\\s()\\[\\]{},+]+")
private val leadingIndex = Regex("^[0-9]{1,3}[ ._-]+")

/** Text subtitle files Kleer can decode, judged by name and size only: nothing is opened here. */
internal fun isTorrentSubtitleFile(file: TorrentFile): Boolean {
    if (file.size !in 1..MAX_SUBTITLE_DOWNLOAD_BYTES.toLong()) return false
    val extension = file.extension()
    return extension in textSubtitleExtensions || extension == "sub" && file.size <= MAX_MICRODVD_BYTES
}

/**
 * Subtitle files for [video], best first. In a season pack (other videos of similar size) only files tied
 * to this video by name, folder or episode are offered, never one that may belong to another episode.
 * [episodeHint] is the requested episode, used when the video's own name carries none. When there are too
 * many, every language keeps its best files before any language keeps a fifth, and files in [languages]
 * (remembered, device) are kept first.
 */
internal fun torrentSubtitleCandidates(layout: TorrentLayout, video: TorrentFile, episodeHint: Pair<Int, Int>?,
    languages: List<String> = emptyList()): List<TorrentSubtitleCandidate> {
    val videoPath = video.path.replace('\\', '/').lowercase(Locale.ROOT)
    val videoName = videoPath.substringAfterLast('/')
    val videoStem = videoName.substringBeforeLast('.')
    val videoDir = videoPath.substringBeforeLast('/', "")
    val videoFolders = videoDir.split('/').filter { it.isNotEmpty() }
    val paths = layout.files.map { it.path.replace('\\', '/').lowercase(Locale.ROOT) }
    // A multi-file torrent's name is everyone's first folder; it says nothing about one file's episode.
    val root = paths.firstOrNull()?.substringBefore('/', "")?.takeIf { first -> first.isNotEmpty() && paths.all { it.startsWith("$first/") } }
    val nameEpisodes = episodeTokens(videoName)
    // Else the requested episode, else its folders': "Show.S01E03/video.mkv", "Season 1/Episode 1.mkv".
    val videoEpisodes = nameEpisodes.ifEmpty { setOfNotNull(episodeHint) }
        .ifEmpty { nearestEpisodeTokens(videoFolders.drop(if (root != null) 1 else 0), videoName) }
    // "Season 2/Show - 01.mkv": the episode's season, else the nearest folder naming one. Empty when unknown.
    val videoSeasons = videoEpisodes.mapTo(HashSet()) { it.first }
        .ifEmpty { videoFolders.asReversed().firstNotNullOfOrNull { seasonTokens(it).ifEmpty { null } } ?: emptySet() }
    val videoWords = words(videoStem).toSet()
    val others = layout.files.filter { it != video && (isSupportedVideoFile(it) || isUnplayableVideoFile(it)) && it.size >= video.size / 4 }
    val pack = others.isNotEmpty()
    // "Season 1/Show - 01.mkv" and "Season 2/Show - 01.mkv": the name alone does not tell their subtitles apart.
    val sharedName = others.any { it.path.replace('\\', '/').lowercase(Locale.ROOT).substringAfterLast('/').substringBeforeLast('.') == videoStem }
    val vobSubStems = paths.filter { it.endsWith(".idx") }.map { it.substringBeforeLast('.') }.toSet()
    val ranked = ArrayList<RankedSubtitle>()
    for ((index, file) in layout.files.withIndex()) {
        if (file == video || !isTorrentSubtitleFile(file)) continue
        val path = paths[index]
        if (file.extension() == "sub" && path.substringBeforeLast('.') in vobSubStems) continue
        val name = path.substringAfterLast('/')
        val stem = name.substringBeforeLast('.')
        val dir = path.substringBeforeLast('/', "")
        val folders = dir.split('/').filter { it.isNotEmpty() }
        val stemMatch = videoStem.isNotEmpty() && (stem == videoStem ||
            stem.length > videoStem.length && stem.startsWith(videoStem) && stem[videoStem.length] in ".-_ [(")
        // Folders the video is not in: a release folder named like the video holds everything, not just this.
        val ownFolders = folders.drop(folders.zip(videoFolders).takeWhile { (a, b) -> a == b }.size)
        val score = when {
            stemMatch -> if (dir == videoDir) 100 else 95
            videoStem in ownFolders -> 90
            else -> {
                // The file's own episode, else its nearest folder's: "S01E01-E10/Subs/S01E05.srt" is episode 5 only.
                val episodes = nearestEpisodeTokens(folders.drop(if (root != null) 1 else 0), name)
                when {
                    episodes.isNotEmpty() -> if (episodes.any { it in videoEpisodes }) 80 else continue
                    !pack -> if (dir == videoDir || folders.any { it in subtitleFolders }) 50 else 40
                    else -> continue
                }
            }
        }
        val near = videoDir.isEmpty() || dir == videoDir || dir.startsWith("$videoDir/")
        // A video name without an episode ("Show - 01", "video") recurs across a pack's season or episode folders: a
        // name or folder match must not sit under another episode's or season's folder ("Season 2/Subs/Show - 01.en.srt").
        if (pack && score >= 90 && nameEpisodes.isEmpty() && !fitsVideoFolders(ownFolders, near, sharedName, videoEpisodes, videoSeasons)) continue
        val text = if (stemMatch) stem.substring(videoStem.length) else stem.replace(leadingIndex, "")
        val named = parseLanguage(words(text), videoWords)
        // "Subs/French/movie.srt": a folder named only by a language (and flags) labels the files in it.
        val folder = if (named?.language != null) null
            else folders.lastOrNull()?.let { parseLanguage(words(it.replace(leadingIndex, "")), emptySet(), wholeName = true) }
        ranked += RankedSubtitle(TorrentSubtitleCandidate(file, named?.language ?: folder?.language,
            named?.forced == true || folder?.forced == true, named?.hearingImpaired == true || folder?.hearingImpaired == true, score),
            near, path)
    }
    // Full subtitles before SDH and forced ones; "2_English" before "10_French" (numbers compare as numbers).
    val sorted = ranked.sortedWith(compareByDescending<RankedSubtitle> { it.candidate.score }.thenByDescending { it.near }
        .thenBy { it.candidate.forced }.thenBy { it.candidate.hearingImpaired }
        .thenComparator { a, b -> naturalCompare(a.path, b.path) }.thenBy { it.candidate.file.path })
    if (sorted.size <= MAX_TORRENT_SUBTITLES) return sorted.map { it.candidate }
    // A 45-language subpack keeps every language: each one's best files first, wanted languages before others,
    // then the rest round by round. The kept files stay in match order.
    val perLanguage = HashMap<String?, Int>()
    sorted.forEach { entry ->
        entry.rank = perLanguage.getOrDefault(entry.candidate.language, 0)
        perLanguage[entry.candidate.language] = entry.rank + 1
    }
    val kept = sorted.withIndex().sortedWith(compareBy<IndexedValue<RankedSubtitle>> { it.value.rank >= PER_LANGUAGE_FIRST }
        .thenBy { entry -> languages.none { sameLanguage(entry.value.candidate.language, it) } }
        .thenBy { it.value.rank }.thenBy { it.index })
        .take(MAX_TORRENT_SUBTITLES)
    return kept.sortedBy { it.index }.map { it.value.candidate }
}

private class RankedSubtitle(val candidate: TorrentSubtitleCandidate, val near: Boolean, val path: String) {
    /** Place among the files of the same language, best first. */
    var rank = 0
}

private val episodeRange = Regex("(?i)(?<![0-9a-z])s[0-9]{1,3}[ ._-]*e([0-9]{1,4})[ ._]*[-~][ ._]*(?:s[0-9]{1,3}[ ._-]*)?e?([0-9]{1,4})(?![0-9a-z])")
/** "S01E01-E10", "S01E01-10": a folder for several episodes, which names none of its files' episode. */
private fun namesEpisodeRange(folder: String) = episodeRange.findAll(folder).any { match ->
    (match.groupValues[2].toIntOrNull() ?: 0) > (match.groupValues[1].toIntOrNull() ?: Int.MAX_VALUE)
}

/**
 * Episodes [name] names, else those named by the nearest of [folders] (outermost first) together with what lies
 * below it, so "Season 3/Episode 3.srt" is (3, 3). The search stops at a folder for a range of episodes.
 */
private fun nearestEpisodeTokens(folders: List<String>, name: String? = null): Set<Pair<Int, Int>> {
    if (name != null) episodeTokens(name).let { if (it.isNotEmpty()) return it }
    for (start in folders.indices.reversed()) {
        if (namesEpisodeRange(folders[start])) break
        val tokens = episodeTokens((folders.subList(start, folders.size) + listOfNotNull(name)).joinToString("/"))
        if (tokens.isNotEmpty()) return tokens
    }
    return emptySet()
}

/**
 * For a pack video whose name names no episode: the folders between the video's and a subtitle's ([ownFolders]) must
 * not name another episode or (when the video's is known) another season. When another video has the same name
 * ([sharedName]), a match outside the video's folder ([near]) needs those folders to name its episode or season.
 */
private fun fitsVideoFolders(ownFolders: List<String>, near: Boolean, sharedName: Boolean, videoEpisodes: Set<Pair<Int, Int>>,
    videoSeasons: Set<Int>): Boolean {
    val episodes = nearestEpisodeTokens(ownFolders)
    if (episodes.isNotEmpty() && episodes.none { it in videoEpisodes }) return false
    val seasons = ownFolders.map(::seasonTokens)
    if (videoSeasons.isNotEmpty() && seasons.any { it.isNotEmpty() && it.none(videoSeasons::contains) }) return false
    return near || !sharedName || episodes.isNotEmpty() || seasons.any { it.any(videoSeasons::contains) }
}

private val seasonPatterns = listOf(
    Regex("(?i)(?<![0-9a-z])s([0-9]{1,3})(?![0-9])"),
    Regex("(?i)(?<![a-z])(?:season|saison|staffel|temporada|stagione|sezon)[ ._-]*([0-9]{1,3})(?![0-9])"),
)
private val specialsFolder = Regex("(?i)(?<![a-z])specials(?![a-z])")

/** Seasons a folder name names: "Season 2", "Show.S02.1080p", "S02E05", "Specials" (season 0). */
internal fun seasonTokens(text: String): Set<Int> {
    val seasons = seasonPatterns.flatMapTo(LinkedHashSet()) { pattern -> pattern.findAll(text).mapNotNull { it.groupValues[1].toIntOrNull() } }
    if (specialsFolder.containsMatchIn(text)) seasons += 0
    return seasons
}

/** Case-insensitive order in which digit runs compare by value: "2_English" < "10_French". */
internal fun naturalCompare(a: String, b: String): Int {
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
        if (a[i].isAsciiDigit() && b[j].isAsciiDigit()) {
            val endA = a.indexOfFirstFrom(i) { !it.isAsciiDigit() }
            val endB = b.indexOfFirstFrom(j) { !it.isAsciiDigit() }
            val numberA = a.substring(i, endA).trimStart('0')
            val numberB = b.substring(j, endB).trimStart('0')
            val byValue = if (numberA.length != numberB.length) numberA.length - numberB.length else numberA.compareTo(numberB)
            if (byValue != 0) return byValue
            i = endA; j = endB
        } else {
            val byChar = a[i].lowercaseChar().compareTo(b[j].lowercaseChar())
            if (byChar != 0) return byChar
            i++; j++
        }
    }
    return (a.length - i) - (b.length - j)
}

private fun Char.isAsciiDigit() = this in '0'..'9'
private inline fun String.indexOfFirstFrom(start: Int, predicate: (Char) -> Boolean): Int {
    for (index in start until length) if (predicate(this[index])) return index
    return length
}

private class ParsedLanguage(val language: String?, val forced: Boolean, val hearingImpaired: Boolean)

private fun words(text: String): List<String> = text.split(wordSeparators).filter { it.isNotEmpty() }.map(::foldWord)

private fun isRunWord(word: String) = word in forcedWords || word in hearingImpairedWords || word in neutralWords ||
    word in regionWords || word == "hi" || word.length <= 2 && word.all(Char::isDigit) || languageTagForWord(word) != null

/**
 * Language and flags from the words nearest the extension ("movie.en.forced", "2_English_SDH"), then from a
 * language name elsewhere that is not part of the video's own name (so "The.English.Patient" is not English).
 * With [wholeName] (a folder such as "Subs/French"), every word must be a language or flag word.
 * Null when nothing is found. "hi" is Hindi unless another language word is present ("movie.en.hi" is SDH).
 */
private fun parseLanguage(words: List<String>, videoWords: Set<String>, wholeName: Boolean = false): ParsedLanguage? {
    var start = words.size
    while (start > 0 && isRunWord(words[start - 1])) start--
    if (wholeName && start != 0) return null
    val run = words.subList(start, words.size)
    val hiIsFlag = "hi" in run && run.any { it != "hi" && it !in forcedWords && it !in hearingImpairedWords && languageTagForWord(it) != null }
    val forced = run.any { it in forcedWords }
    val hearingImpaired = run.any { it in hearingImpairedWords } || hiIsFlag
    var language: String? = null
    for (index in run.indices.reversed()) {
        val word = run[index]
        if (word in forcedWords || word in hearingImpairedWords || word in neutralWords && word !in regionWords || hiIsFlag && word == "hi") continue
        val previous = run.getOrNull(index - 1)
        // "pt.BR", "zh-Hant", "Spanish (Latin America)": a region word qualifies the base language before it.
        regionWords[word]?.let { region -> if (previous != null && baseOf(languageTagForWord(previous)) == baseOf(region)) language = region }
        if (language != null) break
        val tag = languageTagForWord(word) ?: continue
        // "Brazilian Portuguese", "Simplified Chinese": a region word before the base language.
        val before = previous?.let(regionWords::get)?.takeIf { baseOf(it) == tag }
        language = before ?: tag
        break
    }
    if (language == null && !wholeName) {
        language = words.subList(0, start).asReversed().firstOrNull { word ->
            word !in videoWords && (word.length >= 4 || word.any { it.code > 0x24F }) && languageTagForWord(word) != null
        }?.let(::languageTagForWord)
    }
    if (language == null && !forced && !hearingImpaired) return null
    return ParsedLanguage(language, forced, hearingImpaired)
}

private fun baseOf(tag: String?): String? = tag?.substringBefore('-')
