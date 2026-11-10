package app.kleer.playback.torrent

import java.io.IOException
import java.util.Locale

/** [path] is display metadata, never an instruction to open or create a host file. */
data class TorrentFile(val index: Int, val path: String, val offset: Long, val size: Long)
data class TorrentLayout(val pieceLength: Int, val totalSize: Long, val files: List<TorrentFile>)

enum class TorrentReadFailure { INVALID_LAYOUT, PIECE_TOO_LARGE, INVALID_FILE, NO_VIDEO, INVALID_RANGE, INVALID_PIECE, CLOSED, UNSUPPORTED_FORMAT,
    /** A Blu-ray folder whose film is not one dominant clip (seamless branching, an episode disc). */
    DISC_WITHOUT_MAIN }
class TorrentReadException(val failure: TorrentReadFailure, message: String) : IOException(message)

internal const val MAX_PIECE_BYTES = 32 * 1024 * 1024
internal const val CACHE_TARGET_BYTES = 16 * 1024 * 1024
internal const val LOOKAHEAD_BYTES = 8 * 1024 * 1024

internal fun TorrentLayout.validate() {
    if (pieceLength > MAX_PIECE_BYTES) throw TorrentReadException(TorrentReadFailure.PIECE_TOO_LARGE, "Torrent piece exceeds 32 MiB")
    if (pieceLength <= 0 || totalSize < 0) invalidLayout()
    val count = if (totalSize == 0L) 0L else (totalSize - 1) / pieceLength + 1
    if (count > Int.MAX_VALUE) invalidLayout()
    val indices = HashSet<Int>()
    for (file in files) {
        if (file.index < 0 || !indices.add(file.index) || file.offset < 0 || file.size < 0 ||
            file.offset > totalSize || file.size > totalSize - file.offset) invalidLayout()
    }
}
private fun invalidLayout(): Nothing = throw TorrentReadException(TorrentReadFailure.INVALID_LAYOUT, "Invalid torrent file or piece layout")

/** Containers Media3's progressive extractors (and Kleer's BDAV extractor for Blu-ray/AVCHD clips) can demux. */
private val playableVideoExtensions = setOf("mkv", "mk3d", "webm", "mp4", "m4v", "mov", "qt", "f4v", "3gp", "3g2", "avi", "divx",
    "ts", "m2t", "trp", "tsv", "m2ts", "mts", "mpg", "mpeg", "vob", "flv")
/** Recognisable video files that Android's player cannot read (ASF, RealMedia, Theora, disc images, HD DVD). */
private val unplayableVideoExtensions = setOf("wmv", "asf", "rm", "rmvb", "ogv", "ogm", "iso", "evo")

internal fun TorrentFile.extension() = path.substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT)
fun isSupportedVideoFile(file: TorrentFile): Boolean = file.size > 0 && file.extension() in playableVideoExtensions
internal fun isUnplayableVideoFile(file: TorrentFile): Boolean = file.size > 0 && file.extension() in unplayableVideoExtensions

/** A clip of a Blu-ray (BDMV/STREAM) or AVCHD (PRIVATE/AVCHD/BDMV/STREAM) folder; 3D .ssif files are not playable anyway. */
private val discClip = Regex("(?i)(?:^|/)BDMV/STREAM/[^/]+\\.(?:m2ts|mts)$")
internal fun isDiscClip(file: TorrentFile): Boolean = discClip.containsMatchIn(file.path.replace('\\', '/'))
/** The folder holding a clip's BDMV directory: one disc of a (possibly multi-disc) release. */
private fun discRoot(file: TorrentFile): String = file.path.replace('\\', '/').lowercase(Locale.ROOT).substringBeforeLast("bdmv/stream/")

/**
 * A disc folder holds dozens of clips (menus, trailers, extras) and may split its film across several
 * by seamless branching, which only the MPLS playlist describes. Its largest clip is taken as the film
 * only when it holds at least 70% of the disc's clip bytes; otherwise the disc has no main clip.
 */
private fun discClipsByDisc(files: List<TorrentFile>): Collection<List<TorrentFile>> =
    files.filter { isSupportedVideoFile(it) && isDiscClip(it) }.groupBy(::discRoot).values
private fun mainClip(clips: List<TorrentFile>): TorrentFile? =
    clips.maxByOrNull { it.size }?.takeIf { main -> main.size * 10 >= clips.sumOf { it.size } * 7 }
internal fun discMainFeatures(files: List<TorrentFile>): Set<TorrentFile> = discClipsByDisc(files).mapNotNull(::mainClip).toSet()

/** Videos worth offering in a file list: a disc folder contributes only its main clip, if it has one. */
fun listableVideoFiles(files: List<TorrentFile>): List<TorrentFile> {
    val mains = discMainFeatures(files)
    return files.filter { isSupportedVideoFile(it) && (!isDiscClip(it) || it in mains) }
}

/**
 * An explicit index wins. Otherwise Stremio's fileMustInclude narrows the candidates, an addon's
 * filename hint or the requested episode picks the matching file (season packs without fileIdx),
 * then the largest playable video (skipping samples by size). Only a disc folder's main clip is ever
 * picked without an index or a hint naming the clip; a disc without one is refused rather than playing
 * a fragment, a menu or an extra in the film's place.
 */
fun selectTorrentFile(layout: TorrentLayout, explicitIndex: Int?, filenameHint: String? = null,
    mustInclude: List<String> = emptyList(), episode: Pair<Int, Int>? = null): TorrentFile {
    layout.validate()
    if (explicitIndex != null) {
        val file = layout.files.firstOrNull { it.index == explicitIndex }
        if (file != null && isUnplayableVideoFile(file)) throw unsupportedFormat()
        return file?.takeIf(::isSupportedVideoFile)
            ?: throw TorrentReadException(TorrentReadFailure.INVALID_FILE, "Explicit torrent file index is invalid")
    }
    val playable = layout.files.filter(::isSupportedVideoFile)
    val unplayable = layout.files.filter(::isUnplayableVideoFile)
    // An addon hint naming one clip of a disc folder (00800.m2ts) is followed like any other.
    hintedFile(filterMustInclude(playable, mustInclude).ifEmpty { playable }, filenameHint)?.let { return it }
    // The addon named a file this device cannot play: say so instead of playing something else.
    if (hintedFile(unplayable, filenameHint) != null) throw unsupportedFormat()
    val discs = discClipsByDisc(layout.files)
    val mains = discs.mapNotNull(::mainClip).toSet()
    val ordinary = playable.filter { !isDiscClip(it) || it in mains }
    val candidates = filterMustInclude(ordinary, mustInclude).ifEmpty { ordinary }
    episodeFile(candidates, episode)?.let { return it }
    val best = candidates.maxByOrNull { it.size }
    val largestUnplayable = unplayable.maxByOrNull { it.size }
    val splitDiscs = discs.filter { clips -> clips.none { it in mains } }
    if (best != null && splitDiscs.any { splitFilmOutweighs(it, best) }) throw discWithoutMain()
    // A small playable file next to a much larger unplayable one is a sample or extra, not the video.
    if (best != null && largestUnplayable != null && largestUnplayable.size > best.size * 4) throw unsupportedFormat()
    return best ?: when {
        splitDiscs.isNotEmpty() -> throw discWithoutMain()
        unplayable.isNotEmpty() -> throw unsupportedFormat()
        else -> throw TorrentReadException(TorrentReadFailure.NO_VIDEO, "Torrent contains no recognized video file")
    }
}

/**
 * Whether a disc without a main clip, weighed with all its clips, more likely holds the film than [best].
 * A sample, trailer or extra file is a fraction of a film: the split disc wins at four times its size.
 * Another disc's main clip is film-sized itself, so the split disc needs twice its size or one fragment
 * larger than it (a bonus disc next to a seamless-branched film); a theatrical cut next to a split
 * extended cut, or a 2D disc next to a 3D one, still plays.
 */
private fun splitFilmOutweighs(split: List<TorrentFile>, best: TorrentFile): Boolean {
    val total = split.sumOf { it.size }
    if (!isDiscClip(best)) return total > best.size * 4
    return total > best.size * 2 || split.any { it.size > best.size }
}

private fun filterMustInclude(files: List<TorrentFile>, patterns: List<String>): List<TorrentFile> {
    if (patterns.isEmpty()) return files
    val matchers = patterns.map { raw ->
        // Accept "/pattern/flags" (JavaScript style), a plain regex, or a literal substring.
        val body = Regex("^/(.*)/([a-z]*)$").matchEntire(raw)?.groupValues?.get(1) ?: raw
        val regex = try { Regex(body, RegexOption.IGNORE_CASE) } catch (_: Exception) { null }
        return@map { path: String -> regex?.containsMatchIn(path) ?: path.contains(raw, ignoreCase = true) }
    }
    return files.filter { file -> matchers.any { it(file.path) } }
}

private fun episodeFile(files: List<TorrentFile>, episode: Pair<Int, Int>?): TorrentFile? {
    episode ?: return null
    return files.filter { file -> episode in episodeTokens(file.path.substringAfterLast('/')) }.maxByOrNull { it.size }
}

private val episodePatterns = listOf(
    Regex("(?i)(?<![0-9a-z])s([0-9]{1,3})[ ._-]*e([0-9]{1,4})(?![0-9])"),
    // Two-digit seasons: a resolution such as 720x480 or 1920x1080 is not an episode.
    Regex("(?i)(?<![0-9])([0-9]{1,2})x([0-9]{1,3})(?![0-9])"),
    Regex("(?i)season[ ._-]*([0-9]{1,3})(?![0-9]).*?episode[ ._-]*([0-9]{1,4})(?![0-9])"),
)

/**
 * Every (season, episode) named in [text]: S01E03, 1x03, "Season 1 Episode 3". File selection and
 * subtitle matching share these patterns, so a subtitle is matched to the episode that was selected.
 */
internal fun episodeTokens(text: String): Set<Pair<Int, Int>> = episodePatterns.flatMapTo(LinkedHashSet()) { pattern ->
    pattern.findAll(text).mapNotNull { match ->
        val season = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
        val number = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
        season to number
    }
}

private fun unsupportedFormat() = TorrentReadException(TorrentReadFailure.UNSUPPORTED_FORMAT, "Torrent video format is not playable")
private fun discWithoutMain() = TorrentReadException(TorrentReadFailure.DISC_WITHOUT_MAIN, "Blu-ray folder has no single main clip")

private fun hintedFile(candidates: List<TorrentFile>, hint: String?): TorrentFile? {
    val name = hint?.substringAfterLast('/')?.substringAfterLast('\\')?.trim()?.lowercase(Locale.ROOT)
        ?.takeIf { it.length in 3..512 } ?: return null
    fun base(file: TorrentFile) = file.path.substringAfterLast('/').lowercase(Locale.ROOT)
    candidates.filter { base(it) == name }.maxByOrNull { it.size }?.let { return it }
    val stem = name.substringBeforeLast('.')
    return candidates.filter { base(it).substringBeforeLast('.') == stem }.maxByOrNull { it.size }
}
