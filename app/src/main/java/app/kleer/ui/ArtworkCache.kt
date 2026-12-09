package app.kleer.ui

import coil.request.CachePolicy
import coil.request.ImageRequest
import java.net.URI

/**
 * Which artwork Kleer keeps on the device between launches (Robert, 2026-12-09: "public image sites only").
 *
 * Posters, backdrops, logos and episode stills from the public picture sites the catalogs point at go into Coil's
 * disk cache, so Home and title pages draw them from storage after a restart instead of downloading them again.
 * Anything else (an addon's own server, a debrid or local address, a plain-http link, a link with a user name in
 * it) is still fetched fresh and kept in memory only, as before.
 */
internal object ArtworkCache {
    private val hosts = setOf(
        "image.tmdb.org",
        "media.kitsu.app", "media.kitsu.io",
        "artworks.thetvdb.com",
        "assets.fanart.tv",
        "m.media-amazon.com",
    )
    private const val MetaHub = "metahub.space"

    fun keepsOnDevice(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.rawUserInfo != null) return false
        if (uri.port != -1 && uri.port != 443) return false
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return false
        return host in hosts || host.endsWith(".$MetaHub")
    }

    fun policy(url: String?): CachePolicy = if (keepsOnDevice(url)) CachePolicy.ENABLED else CachePolicy.DISABLED
}

/** Disk caching for one picture request, by [ArtworkCache]'s rule. */
internal fun ImageRequest.Builder.artworkDiskCache(url: String?): ImageRequest.Builder =
    diskCachePolicy(ArtworkCache.policy(url))
