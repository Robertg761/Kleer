package app.kleer.features

import app.kleer.core.MediaItem
import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Where a public list lives. [code] is what is stored. */
internal enum class ListSource(val code: String, val displayName: String) {
    /** mdblist.com: its public lists have a JSON export that needs no key. */
    MdbList("mdblist", "MDBList"),
    /** themoviedb.org: lists are read with the viewer's TMDB key (Settings, Service keys). */
    Tmdb("tmdb", "TMDB");

    companion object { fun of(code: String?) = entries.firstOrNull { it.code == code } }
}

/** A list a viewer pasted: MDBList's `user/slug`, or TMDB's numeric id. */
internal data class ListRef(val source: ListSource, val ref: String) {
    /** Unique, letters, digits and dashes: the Home row's key is `public-list-<id>`. */
    val id: String get() = source.code + "-" + ref.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
    val rowKey: String get() = "public-list-$id"
}

/** One of a profile's lists: what was pasted and the name it shows under. */
internal data class SavedList(val list: ListRef, val name: String)

/** One title of a list, as Kleer opens it (by IMDb id, through the addons). [tmdbId] keeps TMDB's id to skip a lookup. */
internal data class ListTitle(val imdb: String, val type: String, val name: String, val poster: String?, val tmdbId: Long? = null) {
    fun toMedia() = MediaItem(imdb, type, name, poster, payload = JsonObject(mapOf("name" to JsonPrimitive(name))))
}

/** A list's titles as last read, kept on disk so Home draws it without the network. */
internal data class CachedList(val savedAt: Long, val name: String, val titles: List<ListTitle>)

/** The rules of "Lists on Home", kept pure for tests. */
internal object PublicLists {
    const val MaxLists = 12
    const val MaxTitles = 40
    const val RefreshMs = 12L * 60 * 60 * 1000
    private val Imdb = Regex("tt\\d{5,10}")
    private val MdbSegment = Regex("[A-Za-z0-9_.~-]{1,80}")

    /**
     * Reads a pasted link: `mdblist.com/lists/<user>/<list>` (with or without https://, www., a trailing path or query)
     * or `themoviedb.org/list/<id>` (`<id>-<name>` too). Anything else is null.
     */
    fun parse(text: String): ListRef? {
        val trimmed = text.trim().takeIf { it.isNotEmpty() && it.length < 500 } ?: return null
        val withScheme = if (trimmed.contains("://")) trimmed else "https://$trimmed"
        val uri = runCatching { URI(withScheme) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() !in setOf("https", "http")) return null
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
        val parts = uri.path.orEmpty().split('/').filter { it.isNotEmpty() }
        return when (host) {
            "mdblist.com" -> {
                if (parts.size < 3 || parts[0] != "lists") return null
                val user = parts[1]; val slug = parts[2]
                if (!user.matches(MdbSegment) || !slug.matches(MdbSegment)) return null
                ListRef(ListSource.MdbList, "$user/$slug")
            }
            "themoviedb.org" -> {
                // themoviedb.org/list/123-name, also with a language prefix (/en/list/123) on some shares.
                val at = parts.indexOf("list").takeIf { it >= 0 && it + 1 < parts.size } ?: return null
                val id = parts[at + 1].substringBefore('-').toLongOrNull()?.takeIf { it > 0 } ?: return null
                ListRef(ListSource.Tmdb, id.toString())
            }
            else -> null
        }
    }

    /** "top-watched-movies-of-the-week" -> "Top watched movies of the week": MDBList's export has no name. */
    fun nameFromSlug(slug: String): String =
        slug.replace('-', ' ').replace('_', ' ').trim().replace(Regex("\\s+"), " ").replaceFirstChar(Char::uppercase).ifEmpty { "List" }

    fun metahubPoster(imdb: String) = "https://images.metahub.space/poster/medium/$imdb/img"

    private fun json(body: String): JsonElement? = runCatching { Json.parseToJsonElement(body) }.getOrNull()
    private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    private fun JsonElement?.num(): Long? = (this as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

    /**
     * MDBList's export (`mdblist.com/lists/<user>/<list>/json`): an array of `{imdb_id, mediatype, title}`; "show" is a
     * series. Titles without an IMDb id are left out. Null when the body is not such an array.
     */
    fun mdbListTitles(body: String): List<ListTitle>? {
        val array = json(body) as? JsonArray ?: return null
        return array.mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            val imdb = o["imdb_id"].str()?.takeIf { it.matches(Imdb) } ?: return@mapNotNull null
            val type = when (o["mediatype"].str()?.lowercase()) { "movie" -> "movie"; "show", "series", "tv" -> "series"; else -> return@mapNotNull null }
            ListTitle(imdb, type, o["title"].str() ?: imdb, metahubPoster(imdb))
        }.distinctBy { it.imdb }.take(MaxTitles)
    }

    /** One title of TMDB's `GET /3/list/{id}`: its TMDB id and kind, still without an IMDb id. */
    data class TmdbEntry(val tmdbId: Long, val type: String, val name: String, val poster: String?)

    /** TMDB's list (`GET /3/list/{id}`): its name and its films and series (people are left out). Null when unreadable. */
    fun tmdbList(body: String): Pair<String, List<TmdbEntry>>? {
        val o = json(body) as? JsonObject ?: return null
        val items = o["items"] as? JsonArray ?: return null
        val name = o["name"].str() ?: "TMDB list"
        return name to items.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val id = item["id"].num()?.takeIf { it > 0 } ?: return@mapNotNull null
            val type = when (item["media_type"].str() ?: "movie") { "movie" -> "movie"; "tv" -> "series"; else -> return@mapNotNull null }
            val title = item["title"].str() ?: item["name"].str() ?: return@mapNotNull null
            TmdbEntry(id, type, title, item["poster_path"].str()?.takeIf { it.startsWith("/") }?.let { "https://image.tmdb.org/t/p/w342$it" })
        }.distinctBy { it.type + it.tmdbId }.take(MaxTitles)
    }

    /** `GET /3/movie/{id}/external_ids` or `/3/tv/{id}/external_ids`: the IMDb id, when it looks like one. */
    fun imdbOf(body: String): String? = ((json(body) as? JsonObject)?.get("imdb_id")).str()?.takeIf { it.matches(Imdb) }

    /** Whether a cached list should be read again. */
    fun stale(cached: CachedList?, now: Long) = cached == null || now - cached.savedAt >= RefreshMs || now < cached.savedAt

    // Stored forms ----------------------------------------------------------------------------------------------------

    fun encodeSaved(lists: List<SavedList>): String = if (lists.isEmpty()) "" else buildJsonArray {
        lists.forEach { s -> addJsonObject { put("s", s.list.source.code); put("r", s.list.ref); put("n", s.name) } }
    }.toString()

    fun decodeSaved(text: String?): List<SavedList> {
        if (text.isNullOrBlank()) return emptyList()
        val array = json(text) as? JsonArray ?: return emptyList()
        return array.mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            val source = ListSource.of(o["s"].str()) ?: return@mapNotNull null
            SavedList(ListRef(source, o["r"].str() ?: return@mapNotNull null), o["n"].str() ?: "List")
        }.distinctBy { it.list.id }
    }

    fun encodeCached(c: CachedList): String = buildJsonObject {
        put("v", 1); put("savedAt", c.savedAt); put("name", c.name)
        putJsonArray("titles") {
            c.titles.forEach { t -> add(buildJsonObject {
                put("id", t.imdb); put("type", t.type); put("name", t.name); t.poster?.let { put("poster", it) }; t.tmdbId?.let { put("tmdb", it) }
            }) }
        }
    }.toString()

    fun decodeCached(text: String): CachedList? = runCatching {
        val o = json(text) as JsonObject
        CachedList(o["savedAt"].num() ?: return null, o["name"].str() ?: "List", (o["titles"] as? JsonArray).orEmpty().mapNotNull { e ->
            val t = e as? JsonObject ?: return@mapNotNull null
            ListTitle(t["id"].str()?.takeIf { it.matches(Imdb) } ?: return@mapNotNull null, t["type"].str() ?: return@mapNotNull null,
                t["name"].str() ?: return@mapNotNull null, t["poster"].str(), t["tmdb"].num())
        })
    }.getOrNull()
}
