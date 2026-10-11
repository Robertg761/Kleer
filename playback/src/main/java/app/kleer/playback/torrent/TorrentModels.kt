package app.kleer.playback.torrent

import java.io.IOException
import java.util.Locale

/** [path] is display metadata, never an instruction to open or create a host file. */
data class TorrentFile(val index: Int, val path: String, val offset: Long, val size: Long)
data class TorrentLayout(val pieceLength: Int, val totalSize: Long, val files: List<TorrentFile>)

enum class TorrentReadFailure { INVALID_LAYOUT, PIECE_TOO_LARGE, INVALID_FILE, NO_VIDEO, INVALID_RANGE, INVALID_PIECE, CLOSED }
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

private val videoExtensions = setOf("mkv", "mp4", "m4v", "avi", "mov", "webm", "ts", "m2ts", "mts", "mpg", "mpeg", "wmv", "flv", "ogv", "3gp", "vob")
fun isSupportedVideoFile(file: TorrentFile): Boolean = file.size > 0 &&
    file.path.substringAfterLast('.', "").lowercase(Locale.ROOT) in videoExtensions

fun selectTorrentFile(layout: TorrentLayout, explicitIndex: Int?): TorrentFile {
    layout.validate()
    if (explicitIndex != null) {
        return layout.files.firstOrNull { it.index == explicitIndex && isSupportedVideoFile(it) }
            ?: throw TorrentReadException(TorrentReadFailure.INVALID_FILE, "Explicit torrent file index is invalid")
    }
    return layout.files.filter(::isSupportedVideoFile)
        .maxByOrNull { it.size }
        ?: throw TorrentReadException(TorrentReadFailure.NO_VIDEO, "Torrent contains no recognized video file")
}
