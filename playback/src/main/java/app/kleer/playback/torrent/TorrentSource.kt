package app.kleer.playback.torrent

import app.kleer.core.StreamDescriptor
import app.kleer.playback.classifyTransportUrl
import java.io.IOException
import kotlinx.serialization.json.*

enum class TorrentSessionFailure { INVALID_SOURCE, INVALID_FILE, NATIVE, STORAGE, CLOSED, RELEASE, LIMIT, UNSUPPORTED_FORMAT, NO_VIDEO,
    DISC_WITHOUT_MAIN }
/** Never attach native exceptions: their messages may contain tracker credentials or file paths. */
class TorrentSessionException(val failure: TorrentSessionFailure) : IOException(when (failure) {
    TorrentSessionFailure.INVALID_SOURCE -> "The torrent source is invalid."
    TorrentSessionFailure.INVALID_FILE -> "The selected torrent file is unavailable."
    TorrentSessionFailure.NATIVE -> "The torrent could not be read."
    TorrentSessionFailure.STORAGE -> "There is not enough private storage for torrent playback."
    TorrentSessionFailure.CLOSED -> "Torrent playback was stopped."
    TorrentSessionFailure.RELEASE -> "The previous torrent could not be released."
    TorrentSessionFailure.LIMIT -> "The torrent exceeds the playback resource limit."
    TorrentSessionFailure.UNSUPPORTED_FORMAT -> "The torrent's video format is not playable."
    TorrentSessionFailure.NO_VIDEO -> "The torrent contains no playable video."
    TorrentSessionFailure.DISC_WITHOUT_MAIN -> "The torrent is a Blu-ray folder without a single main video file."
})

/** Transport values are preserved verbatim until consumed at the native boundary. */
sealed class TorrentSource(val fileIndex: Int?) {
    /** Addon behaviorHints.filename: display metadata used only to choose among the torrent's own files. */
    var filenameHint: String? = null
        internal set
    /** Stremio fileMustInclude: patterns that the chosen file's path must match (season packs). */
    var fileMustInclude: List<String> = emptyList()
        internal set
    /** Season and episode the user asked for, to pick the right file from a pack without fileIdx. */
    var episodeHint: Pair<Int, Int>? = null
        internal set
    class InfoHash internal constructor(val infoHash: String, sources: List<String>, fileIndex: Int?) : TorrentSource(fileIndex) {
        val sources: List<String> = sources.toList()
    }
    class Magnet internal constructor(val uri: String, fileIndex: Int?) : TorrentSource(fileIndex)
    class LocalTorrent internal constructor(bytes: ByteArray, fileIndex: Int?) : TorrentSource(fileIndex) {
        private val data = bytes.copyOf()
        fun bytes(): ByteArray = data.copyOf()
    }
    final override fun toString() = "TorrentSource([private])"

    companion object {
        const val MAX_METADATA_BYTES = 8 * 1024 * 1024
        fun fromDescriptor(stream: StreamDescriptor): TorrentSource {
            val payload = stream.payload
            val index = when (val raw = payload["fileIdx"]) {
                null, JsonNull -> null
                is JsonPrimitive -> raw.intOrNull?.takeIf { !raw.isString && it >= 0 } ?: invalid()
                else -> invalid()
            }
            val hint = ((payload["behaviorHints"] as? JsonObject)?.get("filename") as? JsonPrimitive)
                ?.takeIf { it.isString }?.content?.takeIf { it.length <= 512 }
            val mustInclude = (payload["fileMustInclude"] as? JsonArray).orEmpty().take(8)
                .mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.takeIf { s -> s.isNotBlank() && s.length <= 256 } }
            return parse(payload, index).also {
                if (it.fileIndex == null) { it.filenameHint = hint; it.fileMustInclude = mustInclude }
            }
        }
        private fun parse(payload: JsonObject, index: Int?): TorrentSource {
            val transportUrl = (payload["url"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            // A malformed optional URL must not hide native core's torrent fallback.
            // Accepted HTTP/unsupported URLs still take precedence and are rejected by this torrent-only parser.
            if (classifyTransportUrl(transportUrl) != null) return magnet(requireNotNull(transportUrl), index)
            val hash = payload["infoHash"]
            if (hash != null && hash != JsonNull) {
                val value = (hash as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() } ?: invalid()
                val sources = when (val raw = payload["sources"].takeUnless { it == JsonNull } ?: payload["announce"]) {
                    null, JsonNull -> emptyList()
                    is JsonArray -> raw.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: invalid() }
                    else -> invalid()
                }
                return InfoHash(value, sources, index)
            }
            val url = (payload["url"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid()
            return magnet(url, index)
        }
        fun magnet(uri: String, fileIndex: Int? = null): TorrentSource {
            if (!uri.startsWith("magnet:?", ignoreCase = true) || fileIndex != null && fileIndex < 0 || uri.length > MAX_METADATA_BYTES) invalid()
            return Magnet(uri, fileIndex)
        }
        /** Android document imports supply owned bytes, never an arbitrary filesystem path. */
        fun localTorrent(bytes: ByteArray, fileIndex: Int? = null): TorrentSource {
            if (bytes.isEmpty() || bytes.size > MAX_METADATA_BYTES || fileIndex != null && fileIndex < 0) invalid()
            return LocalTorrent(bytes, fileIndex)
        }
        private fun invalid(): Nothing = throw TorrentSessionException(TorrentSessionFailure.INVALID_SOURCE)
    }
}
