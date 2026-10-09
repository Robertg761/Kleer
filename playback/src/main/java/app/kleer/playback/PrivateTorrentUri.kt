package app.kleer.playback

import java.io.IOException
import java.net.URI

internal enum class TorrentRoute { TORRENT, HTTP }
/** Exact opaque binding; no prefixes, redirects, extension guesses, or private-URI fallbacks. */
internal fun torrentRoute(requestUri: String, privateUri: String): TorrentRoute {
    if (requestUri == privateUri) return TorrentRoute.TORRENT
    val scheme = try { URI(requestUri).scheme } catch (_: Exception) { null }
    if (scheme.equals("https", true) || scheme.equals("http", true)) return TorrentRoute.HTTP
    throw IOException("Unsupported playback resource")
}
