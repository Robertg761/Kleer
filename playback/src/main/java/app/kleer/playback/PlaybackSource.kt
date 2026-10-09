package app.kleer.playback

import app.kleer.core.StreamDescriptor
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

enum class PlaybackSourceKind { DIRECT, TORRENT, USENET, EXTERNAL, NOTICE }

/** URL-first ordering with the native torrent fallback; listing never fetches a source. */
fun classifyStream(stream: StreamDescriptor): PlaybackSourceKind {
    fun text(key: String) = (stream.payload[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    classifyTransportUrl(text("url"))?.let { return it }
    return when {
        !text("infoHash").isNullOrBlank() -> PlaybackSourceKind.TORRENT
        text("nzbUrl") != null || text("nzb") != null || stream.payload["nzbUrls"] is JsonArray -> PlaybackSourceKind.USENET
        text("externalUrl") != null || text("ytId") != null -> PlaybackSourceKind.EXTERNAL
        else -> PlaybackSourceKind.NOTICE
    }
}

/** Shared precedence check only: do not rewrite the opaque descriptor or its credentials. */
internal fun classifyTransportUrl(url: String?): PlaybackSourceKind? {
    if (url == null) return null
    if (url.toHttpUrlOrNull() != null) return PlaybackSourceKind.DIRECT
    // Rust's URL parser ignores C0/space padding and ASCII tabs/newlines. Use only a
    // temporary view for this decision; the selected descriptor stays byte-for-byte intact.
    val view = url.trim { it <= ' ' }.filterNot { it == '\t' || it == '\r' || it == '\n' }
    val scheme = absoluteScheme.find(view)?.value?.dropLast(1)?.lowercase() ?: return null
    return when (scheme) {
        // Preserve native URL precedence even if the unchanged raw URL is not accepted
        // by our HTTP client. Never play a different torrent in its place.
        "http", "https" -> if (view.toHttpUrlOrNull() != null) PlaybackSourceKind.EXTERNAL else null
        "magnet" -> if (url.startsWith("magnet:?", true)) PlaybackSourceKind.TORRENT else PlaybackSourceKind.EXTERNAL
        "ftp", "ws", "wss" -> if (("http:" + view.substringAfter(':')).toHttpUrlOrNull() != null) PlaybackSourceKind.EXTERNAL else null
        else -> PlaybackSourceKind.EXTERNAL // Absolute unsupported transports retain URL precedence.
    }
}

private val absoluteScheme = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
