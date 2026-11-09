package app.kleer.playback.torrent

import java.util.Locale

/**
 * Verified metadata and recently useful peers of the last few torrents, so reopening the same info-hash
 * (import then play, the next episode of a season pack, Try again, automatic restarts) skips the
 * metadata round and dials known peers at once. In memory only: on disk it would be viewing history.
 * Keys are lowercase 40-digit hex info-hashes; anything else is ignored, so no lookup can cross torrents.
 */
internal class SwarmHintCache<M : Any>(private val maxEntries: Int = 3, private val maxPeers: Int = 50) {
    private class Entry<M>(var metadata: M? = null, var peers: List<Endpoint> = emptyList())
    // Access order: a lookup or update keeps an entry; the least recently used beyond maxEntries goes.
    private val entries = object : LinkedHashMap<String, Entry<M>>(maxEntries + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry<M>>?) = size > maxEntries
    }

    @Synchronized fun putMetadata(key: String, metadata: M) { entry(key)?.metadata = metadata }
    @Synchronized fun metadata(key: String): M? = normalize(key)?.let { entries[it]?.metadata }
    /** Keeps the first [maxPeers] distinct peers, in the caller's order of preference; an empty list keeps the old ones. */
    @Synchronized fun putPeers(key: String, peers: List<Endpoint>) {
        val kept = peers.distinct().take(maxPeers)
        if (kept.isNotEmpty()) entry(key)?.peers = kept
    }
    @Synchronized fun peers(key: String): List<Endpoint> = normalize(key)?.let { entries[it]?.peers }.orEmpty()
    @Synchronized fun remove(key: String) { normalize(key)?.let(entries::remove) }

    private fun entry(key: String): Entry<M>? = normalize(key)?.let { entries.getOrPut(it) { Entry() } }
    private fun normalize(key: String) = key.lowercase(Locale.ROOT).takeIf { HEX_40.matches(it) }

    private companion object { val HEX_40 = Regex("[0-9a-f]{40}") }
}

internal data class Endpoint(val host: String, val port: Int)

/** libtorrent4j's PeerInfo.ip(): "tcp://1.2.3.4:6881" or "tcp://[2001:db8::1]:6881" (the prefix is optional). */
internal fun parseEndpoint(text: String): Endpoint? {
    val value = text.removePrefix("tcp://")
    val host: String
    val port: String
    if (value.startsWith("[")) {
        val end = value.indexOf("]:")
        if (end < 0) return null
        host = value.substring(1, end)
        port = value.substring(end + 2)
        if (':' !in host) return null
    } else {
        val colon = value.indexOf(':')
        if (colon < 0 || value.lastIndexOf(':') != colon) return null
        host = value.substring(0, colon)
        port = value.substring(colon + 1)
        if (!host.all { it in '0'..'9' || it == '.' }) return null
    }
    if (host.isEmpty() || !host.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == '.' || it == ':' }) return null
    if (port.length !in 1..5 || !port.all { it in '0'..'9' }) return null
    return port.toInt().takeIf { it in 1..65535 }?.let { Endpoint(host, it) }
}
