package app.kleer.features.series

import app.kleer.features.keys.KeyCheck
import app.kleer.features.keys.KeyChecker
import app.kleer.features.keys.Service
import app.kleer.features.keys.ServiceAnswer
import app.kleer.features.keys.ServiceHttp
import app.kleer.features.keys.ServiceKeys
import java.io.File
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** A film's series for its title page: the collection's name and its released films in watching order, each with
 *  its IMDb id (how Kleer opens a title). Always two films or more. */
internal data class FilmSeriesAnswer(val name: String, val films: List<CollectionPart>)

/**
 * "Films of a series in order", from TMDB with the viewer's own key. Looked up only when a film's page opens.
 *
 * Budget, the first time a collection is seen: find (IMDb id to TMDB id), the movie (its collection), the collection
 * (its films), then the IMDb id of each other released film (`/movie/{id}/external_ids`, at most [MaxParts], four at
 * a time): 2 + N small requests. Everything is kept on disk for [FreshMs] (collections rarely change), per film and per
 * collection; every film of a collection is remembered with it, so opening the next film asks nothing. Two pages
 * asking for the same film share one lookup. Failures are silent; a 401 marks the key as not accepted; a 429 pauses
 * lookups (Retry-After, else a minute).
 *
 * What is sent: the film's IMDb id or TMDB ids, and the viewer's key. Nothing about the viewer, profile or device.
 */
internal object FilmSeries {
    const val FreshMs = 30L * 24 * 60 * 60 * 1000
    const val MaxParts = 20
    private const val Api = "https://api.themoviedb.org/3"

    @Volatile private var store = JsonStore(null)
    @Volatile internal var clock: () -> Long = System::currentTimeMillis
    @Volatile internal var http: ServiceHttp? = null
    @Volatile private var pausedUntil = 0L
    private val inFlight = HashMap<String, CompletableDeferred<FilmSeriesAnswer?>>()
    /** Answers already worked out this run, by IMDb id (null: the film has no series to show). */
    private val answers = HashMap<String, FilmSeriesAnswer?>()

    fun useFolder(dir: File?) { store = JsonStore(dir) }

    @androidx.annotation.VisibleForTesting fun resetForTests(dir: File? = null) {
        store = JsonStore(dir); pausedUntil = 0; http = null; clock = System::currentTimeMillis
        synchronized(inFlight) { inFlight.clear() }; synchronized(answers) { answers.clear() }
    }

    /** What this run already knows for [imdb], without disk or network: for the page's first frame. */
    fun peek(imdb: String): FilmSeriesAnswer? = synchronized(answers) { answers[imdb] }

    /** The series of the film [imdb], or null (none, fewer than two released films, no usable key, offline, paused). */
    suspend fun lookup(imdb: String, keys: ServiceKeys): FilmSeriesAnswer? {
        if (!imdb.matches(ImdbPattern)) return null
        val state = keys.state(Service.Tmdb).value
        if (state != null && !state.usable) return fromCacheOnly(imdb)
        var mine = false
        val waiting = synchronized(inFlight) {
            inFlight[imdb] ?: CompletableDeferred<FilmSeriesAnswer?>().also { inFlight[imdb] = it; mine = true }
        }
        if (!mine) return waiting.await()
        val result = try { withContext(Dispatchers.IO) { resolve(imdb, keys) } }
            catch (error: Throwable) { waiting.complete(null); throw error }
            finally { synchronized(inFlight) { inFlight.remove(imdb) } }
        waiting.complete(result)
        return result
    }

    private val ImdbPattern = Regex("tt\\d{5,10}")
    private fun fresh(savedAt: Long) = clock() - savedAt < FreshMs
    private fun today(): String = Instant.ofEpochMilli(clock()).atZone(ZoneOffset.UTC).toLocalDate().toString()

    private fun remember(imdb: String, answer: FilmSeriesAnswer?): FilmSeriesAnswer? {
        synchronized(answers) { answers[imdb] = answer; answer?.films?.forEach { answers[it.imdbId!!] = answer } }
        return answer
    }

    private fun answerOf(collection: FilmCollection): FilmSeriesAnswer? {
        val films = TmdbParser.watchingOrder(collection.parts, today()).filter { !it.imdbId.isNullOrEmpty() }
        return if (films.size >= 2) FilmSeriesAnswer(collection.name, films) else null
    }

    private fun fromCacheOnly(imdb: String): FilmSeriesAnswer? {
        val film = store.read("film-$imdb")?.let(FilmEntry::decode) ?: return null
        if (film.collectionId == 0L) return null
        return store.read("collection-${film.collectionId}")?.let(::decodeCollection)?.collection?.let(::answerOf)
    }

    private suspend fun resolve(imdb: String, keys: ServiceKeys): FilmSeriesAnswer? {
        val film = store.read("film-$imdb")?.let(FilmEntry::decode)
        val saved = film?.takeIf { it.collectionId != 0L }?.let { store.read("collection-${it.collectionId}")?.let(::decodeCollection) }
        if (film != null && fresh(film.savedAt)) {
            if (film.collectionId == 0L) return remember(imdb, null)
            if (saved != null && fresh(saved.savedAt) && !needsIds(saved.collection)) return remember(imdb, answerOf(saved.collection))
        }
        val stale = saved?.collection?.let(::answerOf)
        if (clock() < pausedUntil) return stale
        val key = keys.get(Service.Tmdb) ?: return stale
        val ask = Asker(key, keys)

        var tmdbId = film?.tmdbId ?: 0L
        var collectionRef: Pair<Long, String>? = null
        val filmFresh = film != null && fresh(film.savedAt)
        if (!filmFresh) {
            val found = ask("/find/$imdb", "external_source=imdb_id") ?: return stale
            tmdbId = TmdbParser.findMovieId(found) ?: run { store.write("film-$imdb", FilmEntry(clock(), 0, 0).encode()); return remember(imdb, null) }
            val movie = ask("/movie/$tmdbId", null) ?: return stale
            collectionRef = TmdbParser.movieCollection(movie)
            if (collectionRef == null) { store.write("film-$imdb", FilmEntry(clock(), tmdbId, 0).encode()); return remember(imdb, null) }
            store.write("film-$imdb", FilmEntry(clock(), tmdbId, collectionRef.first).encode())
        }
        val collectionId = collectionRef?.first ?: film!!.collectionId
        var collection: FilmCollection
        var collectionSavedAt: Long
        if (saved != null && saved.collection.id == collectionId && fresh(saved.savedAt)) {
            collection = saved.collection; collectionSavedAt = saved.savedAt
        } else {
            val body = ask("/collection/$collectionId", null) ?: return stale
            val parsed = TmdbParser.collection(body) ?: return stale
            val known = saved?.collection?.parts.orEmpty().associate { it.tmdbId to it.imdbId }
            collection = parsed.copy(parts = parsed.parts.map { part ->
                part.copy(imdbId = if (part.tmdbId == tmdbId && tmdbId != 0L) imdb else known[part.tmdbId])
            })
            collectionSavedAt = clock()
        }
        // The IMDb id of each released film still unknown ("" = TMDB has none: not asked again).
        val missing = TmdbParser.watchingOrder(collection.parts, today()).filter { it.imdbId == null }.take(MaxParts)
        if (missing.isNotEmpty()) {
            val gate = Semaphore(4)
            val found = coroutineScope {
                missing.map { part -> async { gate.withPermit { part.tmdbId to ask("/movie/${part.tmdbId}/external_ids", null) } } }.awaitAll()
            }.toMap()
            collection = collection.copy(parts = collection.parts.map { part ->
                if (part.tmdbId !in found) part
                else found[part.tmdbId]?.let { body -> part.copy(imdbId = TmdbParser.imdbId(body) ?: "") } ?: part
            })
        }
        store.write("collection-$collectionId", encodeCollection(collectionSavedAt, collection))
        val answer = answerOf(collection)
        // Every film of the series is remembered with it: opening the next one asks nothing.
        answer?.films?.forEach { part ->
            val id = part.imdbId!!
            if (id != imdb && store.read("film-$id") == null) store.write("film-$id", FilmEntry(clock(), part.tmdbId, collectionId).encode())
        }
        return remember(imdb, answer)
    }

    private fun needsIds(collection: FilmCollection) =
        TmdbParser.watchingOrder(collection.parts, today()).take(MaxParts).any { it.imdbId == null }

    /** One GET with the viewer's key; the body on a 2xx, null otherwise (a 401 marks the key, a 429 pauses). */
    private class Asker(private val key: String, private val keys: ServiceKeys) {
        suspend operator fun invoke(path: String, query: String?): String? {
            if (clock() < pausedUntil) return null
            val bearer = KeyChecker.looksLikeBearer(key)
            val params = listOfNotNull(query, if (bearer) null else "api_key=" + URLEncoder.encode(key.trim(), "UTF-8"))
            val url = Api + path + if (params.isEmpty()) "" else "?" + params.joinToString("&")
            val headers = if (bearer) mapOf("Authorization" to "Bearer ${key.trim()}") else emptyMap()
            val answer: ServiceAnswer = (http ?: ServiceHttp.current).get(url, headers)
            return when (answer.status) {
                in 200..299 -> {
                    if (keys.state(Service.Tmdb).value?.check != KeyCheck.Accepted) keys.markChecked(Service.Tmdb, accepted = true)
                    answer.body
                }
                401 -> { keys.markChecked(Service.Tmdb, accepted = false); null }
                429 -> { pausedUntil = clock() + 1000 * (answer.retryAfterSeconds?.takeIf { it in 1..3600 } ?: 60); null }
                else -> null
            }
        }
    }

    // Kept answers -------------------------------------------------------------------------------------------------

    /** What is known about one film: its TMDB id (0: TMDB does not know it) and its collection's (0: none). */
    internal data class FilmEntry(val savedAt: Long, val tmdbId: Long, val collectionId: Long) {
        fun encode() = buildJsonObject { put("v", 1); put("savedAt", savedAt); put("tmdb", tmdbId); put("collection", collectionId) }.toString()
        companion object {
            fun decode(text: String): FilmEntry? = runCatching {
                val o = Json.parseToJsonElement(text) as JsonObject
                fun n(name: String) = (o[name] as? JsonPrimitive)?.longOrNull
                FilmEntry(n("savedAt") ?: return null, n("tmdb") ?: 0, n("collection") ?: 0)
            }.getOrNull()
        }
    }

    internal class SavedCollection(val savedAt: Long, val collection: FilmCollection)

    internal fun encodeCollection(savedAt: Long, c: FilmCollection) = buildJsonObject {
        put("v", 1); put("savedAt", savedAt); put("id", c.id); put("name", c.name)
        putJsonArray("parts") {
            c.parts.forEach { p -> addJsonObject {
                put("id", p.tmdbId); put("title", p.title); p.releaseDate?.let { put("date", it) }; p.imdbId?.let { put("imdb", it) }
            } }
        }
    }.toString()

    internal fun decodeCollection(text: String): SavedCollection? = runCatching {
        val o = Json.parseToJsonElement(text) as JsonObject
        fun JsonObject.s(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull
        fun JsonObject.n(name: String) = (this[name] as? JsonPrimitive)?.longOrNull
        val parts = (o["parts"] as? JsonArray).orEmpty().mapNotNull { e ->
            val p = e as? JsonObject ?: return@mapNotNull null
            CollectionPart(p.n("id") ?: return@mapNotNull null, p.s("title") ?: return@mapNotNull null, p.s("date"), p.s("imdb"))
        }
        SavedCollection(o.n("savedAt") ?: return null, FilmCollection(o.n("id") ?: return null, o.s("name") ?: return null, parts))
    }.getOrNull()
}

/** Small JSON texts in memory and, when there is a folder, one file each. Read and write off the main thread. */
internal class JsonStore(private val dir: File?) {
    private val memory = object : LinkedHashMap<String, String>(64, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > 400
    }
    fun read(name: String): String? {
        synchronized(memory) { memory[name]?.let { return it } }
        val text = dir?.let { File(it, "$name.json") }?.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() } ?: return null
        synchronized(memory) { memory[name] = text }
        return text
    }
    fun write(name: String, text: String) {
        synchronized(memory) { memory[name] = text }
        val folder = dir ?: return
        runCatching {
            folder.mkdirs()
            val target = File(folder, "$name.json"); val temp = File(folder, "$name.json.tmp")
            temp.writeText(text)
            if (!temp.renameTo(target)) { target.delete(); temp.renameTo(target) }
        }
    }
}
