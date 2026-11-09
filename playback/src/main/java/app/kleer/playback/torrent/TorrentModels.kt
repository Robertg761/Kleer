package app.kleer.playback.torrent

import java.io.IOException
import java.util.Locale

/** [path] is display metadata, never an instruction to open or create a host file. */
data class TorrentFile(val index: Int, val path: String, val offset: Long, val size: Long)
data class TorrentLayout(val pieceLength: Int, val totalSize: Long, val files: List<TorrentFile>)

enum class TorrentReadFailure { INVALID_LAYOUT, PIECE_TOO_LARGE, INVALID_FILE, NO_VIDEO, INVALID_RANGE, INVALID_PIECE, CLOSED, UNSUPPORTED_FORMAT }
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

/** Containers Media3's progressive extractors can demux. */
private val playableVideoExtensions = setOf("mkv", "mk3d", "webm", "mp4", "m4v", "mov", "qt", "f4v", "3gp", "3g2", "avi", "divx",
    "ts", "m2t", "trp", "tsv", "mpg", "mpeg", "vob", "flv")
/** Recognisable video files that Android's player cannot read (ASF, RealMedia, Theora, BDAV 192-byte TS, disc images). */
private val unplayableVideoExtensions = setOf("wmv", "asf", "rm", "rmvb", "ogv", "ogm", "m2ts", "mts", "iso", "evo")

private fun TorrentFile.extension() = path.substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT)
fun isSupportedVideoFile(file: TorrentFile): Boolean = file.size > 0 && file.extension() in playableVideoExtensions
internal fun isUnplayableVideoFile(file: TorrentFile): Boolean = file.size > 0 && file.extension() in unplayableVideoExtensions

/**
 * An explicit index wins. Otherwise an addon's filename hint picks the matching file (season packs
 * without fileIdx), then the largest playable video (skipping samples by size).
 */
fun selectTorrentFile(layout: TorrentLayout, explicitIndex: Int?, filenameHint: String? = null): TorrentFile {
    layout.validate()
    if (explicitIndex != null) {
        val file = layout.files.firstOrNull { it.index == explicitIndex }
        if (file != null && isUnplayableVideoFile(file)) throw unsupportedFormat()
        return file?.takeIf(::isSupportedVideoFile)
            ?: throw TorrentReadException(TorrentReadFailure.INVALID_FILE, "Explicit torrent file index is invalid")
    }
    val playable = layout.files.filter(::isSupportedVideoFile)
    hintedFile(playable, filenameHint)?.let { return it }
    return playable.maxByOrNull { it.size }
        ?: if (layout.files.any(::isUnplayableVideoFile)) throw unsupportedFormat()
        else throw TorrentReadException(TorrentReadFailure.NO_VIDEO, "Torrent contains no recognized video file")
}

private fun unsupportedFormat() = TorrentReadException(TorrentReadFailure.UNSUPPORTED_FORMAT, "Torrent video format is not playable")

private fun hintedFile(candidates: List<TorrentFile>, hint: String?): TorrentFile? {
    val name = hint?.substringAfterLast('/')?.substringAfterLast('\\')?.trim()?.lowercase(Locale.ROOT)
        ?.takeIf { it.length in 3..512 } ?: return null
    fun base(file: TorrentFile) = file.path.substringAfterLast('/').lowercase(Locale.ROOT)
    candidates.filter { base(it) == name }.maxByOrNull { it.size }?.let { return it }
    val stem = name.substringBeforeLast('.')
    return candidates.filter { base(it).substringBeforeLast('.') == stem }.maxByOrNull { it.size }
}
