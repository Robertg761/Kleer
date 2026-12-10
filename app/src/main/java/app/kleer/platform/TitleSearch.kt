package app.kleer.platform

import app.kleer.browse.searchMatchRank
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** A movie or series the TV's own search can show for Kleer. */
data class TitleMatch(val type: String, val id: String, val name: String, val year: Int?, val poster: String?)

/**
 * Title lookups for the TV's own search, on their own and read-only: the app's core and its Search screen are never
 * touched, so what the TV asks while someone types elsewhere cannot change what Kleer shows. Kleer's default catalog,
 * Cinemeta (public, no key), answers; the same ids open in the app.
 */
class TitleSearch(
    /** One HTTPS GET: the body, or null on any failure. Replaced in tests with recorded answers. */
    private val fetch: suspend (String) -> String? = ::httpsGet,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Cached(val at: Long, val matches: List<TitleMatch>)
    private val cache = object : LinkedHashMap<String, Cached>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Cached>) = size > CACHE_SIZE
    }

    /**
     * Best matches first, at most [limit]; empty for a query too short to be worth asking about or when Cinemeta
     * cannot be reached. Cancelling the caller abandons the requests.
     */
    suspend fun find(query: String, limit: Int = MAX_RESULTS): List<TitleMatch> {
        val normalized = query.trim().replace(Regex("\\s+"), " ").take(MAX_QUERY)
        if (normalized.length < MIN_QUERY) return emptyList()
        val key = normalized.lowercase()
        synchronized(cache) { cache[key]?.takeIf { now() - it.at < CACHE_MS } }?.let { return it.matches.take(limit) }
        val encoded = URLEncoder.encode(normalized, "UTF-8").replace("+", "%20")
        val (movies, series) = coroutineScope {
            val movies = async { fetch("$BASE/catalog/movie/top/search=$encoded.json") }
            val series = async { fetch("$BASE/catalog/series/top/search=$encoded.json") }
            movies.await() to series.await()
        }
        if (movies == null && series == null) return emptyList() // Not remembered: the network may be back next time.
        val ranked = rank(normalized, parse(movies, "movie"), parse(series, "series"))
        synchronized(cache) { cache[key] = Cached(now(), ranked) }
        return ranked.take(limit)
    }

    companion object {
        const val BASE = "https://v3-cinemeta.strem.io"
        const val MIN_QUERY = 2
        const val MAX_QUERY = 100
        const val MAX_RESULTS = 8
        private const val CACHE_SIZE = 32
        private const val CACHE_MS = 2 * 60_000L
        private const val MAX_BODY = 256 * 1024
        private val IDS = Regex("[A-Za-z0-9:._-]{1,128}")
        private val YEAR = Regex("""^\s*(\d{4})""")
        private val json = Json { ignoreUnknownKeys = true }

        val shared by lazy { TitleSearch() }

        /** One catalog answer; anything malformed is simply no titles, item by item. */
        fun parse(body: String?, type: String): List<TitleMatch> {
            if (body == null) return emptyList()
            val metas = runCatching { (json.parseToJsonElement(body) as? JsonObject)?.get("metas") as? JsonArray }.getOrNull()
                ?: return emptyList()
            return metas.mapNotNull { element ->
                val item = element as? JsonObject ?: return@mapNotNull null
                fun text(name: String) = (item[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
                val id = text("id")?.takeIf { IDS.matches(it) } ?: return@mapNotNull null
                val name = text("name")?.takeIf { it.isNotEmpty() }?.take(200) ?: return@mapNotNull null
                if ((text("type") ?: type) != type) return@mapNotNull null
                val year = text("releaseInfo")?.let { YEAR.find(it)?.groupValues?.get(1)?.toIntOrNull() }
                TitleMatch(type, id, name, year, text("poster")?.takeIf { it.startsWith("https://") && it.length <= 2048 })
            }
        }

        /** Closest titles first (exact, then starting with the words, ...); ties keep Cinemeta's order, movies first. */
        fun rank(query: String, movies: List<TitleMatch>, series: List<TitleMatch>): List<TitleMatch> {
            val (words, year) = splitYear(query)
            return (movies.withIndex().map { Triple(it.value, it.index, 0) } + series.withIndex().map { Triple(it.value, it.index, 1) })
                .distinctBy { it.first.type + ":" + it.first.id }
                .sortedWith(compareBy({ score(it.first, query, words, year) }, { it.second }, { it.third }))
                .map { it.first }
        }

        /**
         * Lower is closer. A year said after the title ("dune 2021") must match the title's own, unless the number is
         * part of the title ("blade runner 2049").
         */
        internal fun score(match: TitleMatch, query: String, words: String, year: Int?): Int {
            val whole = searchMatchRank(match.name, query)
            if (year == null) return whole
            val rank = searchMatchRank(match.name, words)
            return minOf(whole, if (match.year == year) rank else rank + 5)
        }

        /** "dune 2021" is the title "dune" from 2021; "1917" alone is a title. */
        fun splitYear(query: String): Pair<String, Int?> {
            val found = Regex("""^(.*\S)\s+((?:19|20)\d{2})$""").find(query.trim()) ?: return query.trim() to null
            return found.groupValues[1] to found.groupValues[2].toInt()
        }

        /**
         * One GET over HTTPS (never anything else), short timeouts, a capped body. Cancelling the caller disconnects,
         * which ends a read that is still waiting.
         */
        suspend fun httpsGet(url: String): String? = withContext(Dispatchers.IO) {
            runCatching {
                val connection = URL(url).openConnection() as? HttpsURLConnection ?: return@runCatching null
                val watcher = launch { try { awaitCancellation() } finally { connection.disconnect() } }
                try {
                    runInterruptible {
                        connection.connectTimeout = 2_500
                        connection.readTimeout = 2_500
                        connection.instanceFollowRedirects = false
                        connection.setRequestProperty("Accept", "application/json")
                        connection.setRequestProperty("User-Agent", "Kleer")
                        if (connection.responseCode != 200) return@runInterruptible null
                        connection.inputStream.bufferedReader().use { reader ->
                            val text = StringBuilder()
                            val buffer = CharArray(8 * 1024)
                            while (true) {
                                val read = reader.read(buffer)
                                if (read < 0) break
                                text.append(buffer, 0, read)
                                if (text.length > MAX_BODY) return@runInterruptible null
                            }
                            text.toString()
                        }
                    }
                } finally { watcher.cancel(); connection.disconnect() }
            }.getOrNull()
        }
    }
}
