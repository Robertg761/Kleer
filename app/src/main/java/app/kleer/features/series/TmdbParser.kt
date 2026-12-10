package app.kleer.features.series

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** A film series (a TMDB "collection") as Kleer keeps it: its name and its films, in TMDB's order. */
internal data class FilmCollection(val id: Long, val name: String, val parts: List<CollectionPart>)

/** One film of a collection. [releaseDate] is "YYYY-MM-DD" or null; [imdbId] is filled in later (null until known). */
internal data class CollectionPart(val tmdbId: Long, val title: String, val releaseDate: String?, val imdbId: String? = null) {
    val year: Int? get() = releaseDate?.take(4)?.toIntOrNull()
}

/**
 * Reads TMDB's answers (developer.themoviedb.org reference: find-by-id, movie-details, collection-details,
 * movie-external-ids). Defensive: anything missing or of the wrong type gives null, never an exception.
 */
internal object TmdbParser {
    private fun parse(body: String): JsonObject? = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
    private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    private fun JsonElement?.id(): Long? = (this as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it > 0 }
    private val Imdb = Regex("tt\\d{5,10}")

    /** `GET /3/find/{imdb}?external_source=imdb_id`: the first movie's TMDB id. */
    fun findMovieId(body: String): Long? =
        ((parse(body)?.get("movie_results") as? JsonArray)?.firstOrNull() as? JsonObject)?.get("id").id()

    /** `GET /3/movie/{id}`: the collection the film belongs to (id and name), or null when it has none. */
    fun movieCollection(body: String): Pair<Long, String>? {
        val c = parse(body)?.get("belongs_to_collection") as? JsonObject ?: return null
        val id = c["id"].id() ?: return null
        return id to (c["name"].str() ?: return null)
    }

    /** `GET /3/movie/{id}` or `/3/movie/{id}/external_ids`: the IMDb id, when it looks like one. */
    fun imdbId(body: String): String? = parse(body)?.get("imdb_id").str()?.takeIf { it.matches(Imdb) }

    /** `GET /3/collection/{id}`. Parts without an id or a title are left out. The docs name a part's title `name`; the
     *  live API has used `title`: either is read. */
    fun collection(body: String): FilmCollection? {
        val o = parse(body) ?: return null
        val id = o["id"].id() ?: return null
        val name = o["name"].str() ?: return null
        val parts = (o["parts"] as? JsonArray).orEmpty().mapNotNull { element ->
            val part = element as? JsonObject ?: return@mapNotNull null
            if ((part["media_type"].str() ?: "movie") != "movie") return@mapNotNull null
            val partId = part["id"].id() ?: return@mapNotNull null
            val title = part["title"].str() ?: part["name"].str() ?: return@mapNotNull null
            CollectionPart(partId, title, part["release_date"].str()?.takeIf { it.matches(Date) })
        }.distinctBy { it.tmdbId }
        return FilmCollection(id, name, parts)
    }
    private val Date = Regex("\\d{4}-\\d{2}-\\d{2}")

    /** Watching order = release order. Only released films (a date on or before [today], "YYYY-MM-DD") are kept: an
     *  unreleased one cannot be played, so it is left out. Ties keep TMDB's order. */
    fun watchingOrder(parts: List<CollectionPart>, today: String): List<CollectionPart> =
        parts.filter { it.releaseDate != null && it.releaseDate <= today }.sortedBy { it.releaseDate }
}
