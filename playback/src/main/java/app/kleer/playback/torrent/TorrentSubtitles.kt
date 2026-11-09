package app.kleer.playback.torrent

import app.kleer.playback.MAX_SUBTITLE_DOWNLOAD_BYTES
import app.kleer.playback.foldWord
import app.kleer.playback.languageTagForWord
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
 * [episodeHint] is the requested episode, used when the video's own name carries none.
 */
internal fun torrentSubtitleCandidates(layout: TorrentLayout, video: TorrentFile, episodeHint: Pair<Int, Int>?): List<TorrentSubtitleCandidate> {
    val videoPath = video.path.replace('\\', '/').lowercase(Locale.ROOT)
    val videoName = videoPath.substringAfterLast('/')
    val videoStem = videoName.substringBeforeLast('.')
    val videoDir = videoPath.substringBeforeLast('/', "")
    val videoFolders = videoDir.split('/').filter { it.isNotEmpty() }
    val videoEpisodes = episodeTokens(videoName).ifEmpty { setOfNotNull(episodeHint) }
    val videoWords = words(videoStem).toSet()
    val pack = layout.files.any { it != video && (isSupportedVideoFile(it) || isUnplayableVideoFile(it)) && it.size >= video.size / 4 }
    val paths = layout.files.map { it.path.replace('\\', '/').lowercase(Locale.ROOT) }
    // A multi-file torrent's name is everyone's first folder; it says nothing about one file's episode.
    val root = paths.firstOrNull()?.substringBefore('/', "")?.takeIf { first -> first.isNotEmpty() && paths.all { it.startsWith("$first/") } }
    val vobSubStems = paths.filter { it.endsWith(".idx") }.map { it.substringBeforeLast('.') }.toSet()
    val candidates = ArrayList<TorrentSubtitleCandidate>()
    for ((index, file) in layout.files.withIndex()) {
        if (file == video || !isTorrentSubtitleFile(file)) continue
        val path = paths[index]
        if (file.extension() == "sub" && path.substringBeforeLast('.') in vobSubStems) continue
        val stem = path.substringAfterLast('/').substringBeforeLast('.')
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
                val episodes = episodeTokens(if (root != null) path.removePrefix("$root/") else path)
                when {
                    episodes.isNotEmpty() -> if (episodes.any { it in videoEpisodes }) 80 else continue
                    !pack -> if (dir == videoDir || folders.any { it in subtitleFolders }) 50 else 40
                    else -> continue
                }
            }
        }
        val text = if (stemMatch) stem.substring(videoStem.length) else stem.replace(leadingIndex, "")
        val named = parseLanguage(words(text), videoWords)
        // "Subs/French/movie.srt": a folder named only by a language (and flags) labels the files in it.
        val folder = if (named?.language != null) null
            else folders.lastOrNull()?.let { parseLanguage(words(it.replace(leadingIndex, "")), emptySet(), wholeName = true) }
        candidates += TorrentSubtitleCandidate(file, named?.language ?: folder?.language, named?.forced == true || folder?.forced == true,
            named?.hearingImpaired == true || folder?.hearingImpaired == true, score)
    }
    return candidates.sortedWith(compareByDescending<TorrentSubtitleCandidate> { it.score }.thenBy { it.forced }.thenBy { it.file.path })
        .take(MAX_TORRENT_SUBTITLES)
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
