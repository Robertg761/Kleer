package app.kleer.features

import app.kleer.core.CatalogRow
import app.kleer.core.LibraryEntry
import app.kleer.core.MediaItem
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Where "Because you watched" finds its titles. The keyless one reads the installed Cinemeta addon; a better source
 * (TMDB's own recommendations, when a key exists) can be added behind the same two calls.
 */
internal interface PickSource {
    /** Whether [describe] can know this title (Cinemeta: IMDb ids only). */
    fun knows(id: String): Boolean
    /** The title's metadata (genres, cast, directors), or null when unknown or unreachable. */
    suspend fun describe(type: String, id: String): MediaItem?
    /** Popular titles of [type] in [genre], most popular first; empty when unreachable. */
    suspend fun popular(type: String, genre: String): List<MediaItem>
}

/** One finished history row, as cached: a stable [key] (its place on the Home rows page), heading, type and titles. */
internal data class HistoryRow(val key: String, val name: String, val type: String, val items: List<MediaItem>) {
    override fun toString() = "HistoryRow([private])"
}

/** The rows built for one profile, when, and from which history (so a newly finished title refreshes them). */
internal data class HistoryCache(val builtAt: Long, val signature: String, val rows: List<HistoryRow>) {
    /** Rebuilt at most about once a day, or as soon as the history behind it changed. */
    fun stale(now: Long, current: String) = current != signature || now - builtAt !in 0 until HistoryPicks.REFRESH_MS
    override fun toString() = "HistoryCache([private])"

    fun encode(): String = buildJsonObject {
        put("v", 1); put("builtAt", builtAt); put("signature", signature)
        put("rows", buildJsonArray { rows.forEach { row -> add(buildJsonObject {
            put("key", row.key); put("name", row.name); put("type", row.type)
            put("items", buildJsonArray { row.items.forEach { item -> add(buildJsonObject {
                put("id", item.id); put("type", item.type); put("name", item.name); item.poster?.let { put("poster", it) }
            }) } })
        }) } })
    }.toString()

    companion object {
        fun decode(text: String): HistoryCache? = runCatching {
            val json = Json.parseToJsonElement(text) as JsonObject
            if ((json["v"] as? JsonPrimitive)?.longOrNull != 1L) return null
            HistoryCache((json["builtAt"] as JsonPrimitive).longOrNull ?: return null, json.text("signature") ?: return null,
                (json["rows"] as JsonArray).map { r ->
                    val row = r as JsonObject
                    HistoryRow(row.text("key")!!, row.text("name")!!, row.text("type").orEmpty(), (row["items"] as JsonArray).map { i ->
                        val item = i as JsonObject
                        HistoryPicks.title(item.text("id")!!, item.text("type")!!, item.text("name")!!, item.text("poster"))
                    })
                })
        }.getOrNull()
        private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    }
}

/** The pure part of history rows: which titles seed them, how candidates rank, the headings and where rows go. */
internal object HistoryPicks {
    const val REFRESH_MS = 20L * 60 * 60 * 1000
    /** A row with fewer titles than this is not shown. */
    const val MIN_TITLES = 8
    const val MAX_TITLES = 20
    /** At most this many titles are described per refresh, and at most [MAX_CATALOGS] catalogs read. */
    const val MAX_SEEDS = 4
    const val MAX_CATALOGS = 4
    const val REQUEST_TIMEOUT_MS = 8_000L
    const val SOURCE = "Your history"
    val Keys = listOf("history-watched-1", "history-watched-2", "history-genre")

    fun title(id: String, type: String, name: String, poster: String?) = MediaItem(id, type, name, poster,
        payload = buildJsonObject { put("id", id); put("type", type); put("name", name); poster?.let { put("poster", it) } })

    /**
     * Titles of the history worth recommending from, newest first: finished, or a film watched past halfway, or a series
     * with an episode under way. Only ones [knows] can describe.
     */
    fun seeds(library: List<LibraryEntry>, knows: (String) -> Boolean): List<LibraryEntry> = library
        .filter { knows(it.id) && (it.type == "movie" || it.type == "series") }
        .filter { it.watched || (if (it.type == "series") it.videoId != null && it.begun
            else it.durationMs > 0 && it.positionMs * 2 >= it.durationMs) }
        .sortedByDescending { it.modifiedAt }.distinctBy { it.id }.take(MAX_SEEDS)

    /** What the rows are built from: when it changes (a title finished or newly watched), the rows are rebuilt. */
    fun signature(library: List<LibraryEntry>): String =
        seeds(library) { true }.joinToString(",") { it.id + if (it.watched) "+" else "" }

    /** Titles never recommended: everything in the history or the Library (finished, under way or saved). */
    fun known(library: List<LibraryEntry>): Set<String> = library.mapTo(HashSet()) { it.id }

    /**
     * [candidates] most like [seed]: same type, sharing at least two genres (one when the seed has one), ranked by shared
     * genres, then shared directors and cast, then the catalog's own popularity order. Poorly rated titles are left out.
     */
    fun rank(seed: MediaItem, candidates: List<MediaItem>, excluded: Set<String>): List<MediaItem> {
        val genres = seed.genres.map { it.lowercase() }.toSet()
        if (genres.isEmpty()) return emptyList()
        val needed = minOf(2, genres.size)
        val directors = seed.directors.toSet(); val cast = seed.cast.toSet()
        return candidates.asSequence().withIndex()
            .filter { (_, item) -> item.type == seed.type && item.id != seed.id && item.id !in excluded && item.poster != null }
            .filter { (_, item) -> item.rating.let { it == null || it >= 5.5f } }
            .map { (index, item) ->
                val shared = item.genres.count { it.lowercase() in genres }
                val score = shared * 3 + item.directors.count { it in directors } * 2 + minOf(3, item.cast.count { it in cast })
                Triple(item, shared, score) to index
            }
            .filter { (scored, _) -> scored.second >= needed }
            .sortedWith(compareByDescending<Pair<Triple<MediaItem, Int, Int>, Int>> { it.first.third }.thenBy { it.second })
            .map { it.first.first }.distinctBy { it.id }.take(MAX_TITLES).toList()
    }

    /** The genre the recent history shares most (newer titles weigh more), when at least two titles share it. */
    fun favouriteGenre(described: List<MediaItem>): String? {
        val weights = HashMap<String, Int>(); val counts = HashMap<String, Int>()
        described.forEachIndexed { index, item -> item.genres.forEach { genre ->
            weights[genre] = (weights[genre] ?: 0) + (described.size - index); counts[genre] = (counts[genre] ?: 0) + 1
        } }
        return weights.entries.filter { (counts[it.key] ?: 0) >= 2 }.maxByOrNull { it.value }?.key
    }

    /** "Because you watched The Lord of the Rings…": a long name is cut at a word, after a subtitle's colon first. */
    fun heading(name: String): String = "Because you watched ${shorten(name)}"
    fun shorten(name: String, max: Int = 28): String {
        val clean = name.trim().replace(Regex("\\s+"), " ")
        if (clean.length <= max) return clean
        clean.substringBefore(':').trim().takeIf { it.length in 3..max }?.let { return it }
        val cut = clean.take(max).substringBeforeLast(' ').trimEnd(',', '-', ':', ' ').ifEmpty { clean.take(max) }
        return "$cut…"
    }
    fun genreHeading(genre: String) = "More $genre"

    /**
     * Builds up to three rows: "Because you watched" the newest seed with enough good matches, a second for a seed of
     * the other type (or another lead genre), and "More <genre>" for the favourite genre. Each title shows once.
     * Requests: at most [MAX_SEEDS] descriptions (at once) and [MAX_CATALOGS] catalogs, each with a timeout.
     */
    suspend fun build(library: List<LibraryEntry>, source: PickSource): List<HistoryRow> = coroutineScope {
        val seeds = seeds(library, source::knows)
        if (seeds.isEmpty()) return@coroutineScope emptyList()
        val described = seeds.map { seed -> async { withTimeoutOrNull(REQUEST_TIMEOUT_MS) { source.describe(seed.type, seed.id) } } }
            .awaitAll().filterNotNull().filter { it.genres.isNotEmpty() }
        val catalogs = HashMap<Pair<String, String>, List<MediaItem>>()
        suspend fun popular(type: String, genre: String): List<MediaItem> = catalogs[type to genre] ?: run {
            if (catalogs.size >= MAX_CATALOGS) return emptyList()
            (withTimeoutOrNull(REQUEST_TIMEOUT_MS) { source.popular(type, genre) } ?: emptyList()).also { catalogs[type to genre] = it }
        }
        val excluded = known(library).toMutableSet()
        val rows = ArrayList<HistoryRow>()
        suspend fun because(seed: MediaItem): HistoryRow? {
            val candidates = seed.genres.take(2).flatMap { popular(seed.type, it) }
            val picks = rank(seed, candidates, excluded + seeds.map { it.id })
            return if (picks.size < MIN_TITLES) null else HistoryRow(Keys[rows.size], heading(seed.name), "", picks)
        }
        var first: MediaItem? = null
        for (seed in described) {
            val row = because(seed) ?: continue
            rows += row; excluded += row.items.map { it.id }; first = seed; break
        }
        first?.let { lead ->
            val others = described.filter { it.id != lead.id }
            val second = others.firstOrNull { it.type != lead.type }
                ?: others.firstOrNull { it.genres.first() != lead.genres.first() }
            second?.let { because(it) }?.let { rows += it; excluded += it.items.map { item -> item.id } }
        }
        favouriteGenre(described)?.let { genre ->
            val type = described.filter { genre in it.genres }.groupingBy { it.type }.eachCount().maxByOrNull { it.value }!!.key
            val picks = popular(type, genre).filter { it.id !in excluded && it.type == type && it.poster != null &&
                it.rating.let { r -> r == null || r >= 5.5f } }.distinctBy { it.id }.take(MAX_TITLES)
            if (picks.size >= MIN_TITLES) rows += HistoryRow(Keys[2], genreHeading(genre), type, picks)
        }
        rows
    }

    /** Leaves out titles that became known since the rows were built (finished, started or saved since). */
    fun fresh(rows: List<HistoryRow>, known: Set<String>): List<HistoryRow> =
        rows.map { row -> row.copy(items = row.items.filter { it.id !in known }) }.filter { it.items.size >= MIN_TITLES }

    /**
     * Home's rows with the history rows among them: not above everything, but after the first addon row, the second after
     * the third, the third after the fifth, so Home keeps its own lead and history is spread through it. Nothing
     * changes when Home has no rows of its own.
     */
    fun place(rows: List<CatalogRow>, history: List<CatalogRow>): List<CatalogRow> {
        if (history.isEmpty() || rows.isEmpty()) return rows
        val out = ArrayList<CatalogRow>(rows.size + history.size)
        var next = 0
        rows.forEachIndexed { index, row ->
            out += row
            if (next < history.size && index == next * 2) out += history[next++]
        }
        while (next < history.size) out += history[next++]
        return out
    }
}
