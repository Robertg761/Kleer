package app.kleer.features.ratings

import app.kleer.features.keys.KeyCheck
import app.kleer.features.keys.Service
import app.kleer.features.keys.ServiceAnswer
import app.kleer.features.keys.ServiceHttp
import app.kleer.features.keys.ServiceKeys
import java.io.File
import java.net.URLEncoder
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Facts about a title from MDBList (scores and age certification), looked up only when a title page opens, with the
 * viewer's own key, and kept on disk per title so the free key's daily allowance (reported as about 1,000 lookups) is
 * spent once a week per title at most.
 *
 * Other features read the cache only:
 * ```kotlin
 * TitleFacts.certification("movie", "tt0073195")   // "PG", or null when not looked up (yet) or none
 * TitleFacts.cached("series", "tt0903747")?.ratings
 * ```
 * Only a title page spends lookups ([lookup]); never call it for rows of posters.
 *
 * What is sent: the title's IMDb id and the viewer's key, with a generic client name. Nothing about the profile, the
 * device or the account.
 */
internal object TitleFacts {
    /** How long an answer is kept: a week, a month for titles more than two years old (their scores barely move). */
    const val FreshMs = 7L * 24 * 60 * 60 * 1000
    const val OldTitleFreshMs = 30L * 24 * 60 * 60 * 1000

    @Volatile private var store: FactsStore = FactsStore(null)
    @Volatile internal var clock: () -> Long = System::currentTimeMillis
    @Volatile internal var http: ServiceHttp? = null
    /** No lookups before this time (a 429: the day's allowance is spent; it resets at midnight UTC). */
    @Volatile private var pausedUntil = 0L
    private val inFlight = HashMap<String, CompletableDeferred<TitleFactsEntry?>>()

    /** Keeps answers in [dir] (created when needed) from now on. Called once at start with the app's cache folder. */
    fun useFolder(dir: File?) { store = FactsStore(dir) }

    /** Tests: forget everything (memory and pause), keep answers in [dir] (null: memory only). */
    @androidx.annotation.VisibleForTesting fun resetForTests(dir: File? = null) {
        store = FactsStore(dir); pausedUntil = 0; http = null; clock = System::currentTimeMillis; testIds = null
        synchronized(inFlight) { inFlight.clear() }
    }

    /** The IMDb id MDBList is asked with: Cinemeta ids are IMDb ids; an episode id ("tt…:1:2") is its series'. */
    fun imdbId(id: String): String? = testIds?.invoke(id) ?: id.substringBefore(':').takeIf { it.matches(ImdbPattern) }
    private val ImdbPattern = Regex("tt\\d{5,10}")
    /** Tests: the stand-in core's titles have no IMDb ids; this maps them to some. */
    @androidx.annotation.VisibleForTesting @Volatile internal var testIds: ((String) -> String?)? = null
    private fun mdbType(type: String): String? = when (type.lowercase()) { "movie" -> "movie"; "series", "show", "tv" -> "show"; else -> null }
    private fun cacheKey(type: String, imdb: String) = "${mdbType(type)}-$imdb"

    /**
     * What is known about the title without asking anyone: memory, then the disk (call off the main thread when not
     * sure it is in memory). Kept even when stale. Null when never looked up, or MDBList did not know it.
     */
    fun cached(type: String, id: String): TitleFactsEntry? {
        val imdb = imdbId(id) ?: return null
        if (mdbType(type) == null) return null
        return store.read(cacheKey(type, imdb))?.entry
    }

    /** What memory holds for the title now (no disk, no network): for drawing the first frame of a title page. */
    internal fun peek(type: String, id: String): Saved? {
        val imdb = imdbId(id) ?: return null
        if (mdbType(type) == null) return null
        return store.peek(cacheKey(type, imdb))
    }

    internal fun isFresh(saved: Saved): Boolean = clock() - saved.savedAt < freshFor(saved.entry)

    /** The title's age certification ("PG-13", "TV-14") as last looked up, or null. Cache only, never a lookup. */
    fun certification(type: String, id: String): String? = cached(type, id)?.certification

    /**
     * The facts for a title page: from the cache while fresh, else one lookup (shared with any already asking for the
     * same title). Null, silently, without a usable key, while paused after a 429, offline, on a slow answer (a few
     * seconds at most), or when MDBList does not know the title. A 401 marks the key as not accepted.
     */
    suspend fun lookup(type: String, id: String, keys: ServiceKeys): TitleFactsEntry? {
        val imdb = imdbId(id) ?: return null
        val kind = mdbType(type) ?: return null
        val name = cacheKey(type, imdb)
        val cached = withContext(Dispatchers.IO) { store.read(name) }
        val now = clock()
        if (cached != null && isFresh(cached)) return cached.entry
        val state = keys.state(Service.MdbList).value
        if (state != null && !state.usable) return cached?.entry
        if (now < pausedUntil) return cached?.entry

        var mine = false
        val waiting = synchronized(inFlight) {
            inFlight[name] ?: CompletableDeferred<TitleFactsEntry?>().also { inFlight[name] = it; mine = true }
        }
        if (!mine) return waiting.await() ?: cached?.entry
        // A lookup for the same title may have finished between the read above and now: its answer is used, not asked again.
        store.peek(name)?.takeIf { it !== cached && isFresh(it) }?.let { fresh ->
            synchronized(inFlight) { inFlight.remove(name) }; waiting.complete(fresh.entry); return fresh.entry
        }
        val result = try { ask(kind, imdb, name, keys, cached) } catch (error: Throwable) { waiting.complete(cached?.entry); throw error }
            finally { synchronized(inFlight) { inFlight.remove(name) } }
        waiting.complete(result)
        return result
    }

    private suspend fun ask(kind: String, imdb: String, name: String, keys: ServiceKeys, cached: Saved?): TitleFactsEntry? {
        val key = keys.get(Service.MdbList) ?: return cached?.entry
        val url = "https://api.mdblist.com/imdb/$kind/${URLEncoder.encode(imdb, "UTF-8")}?apikey=${URLEncoder.encode(key, "UTF-8")}"
        val answer: ServiceAnswer = (http ?: ServiceHttp.current).get(url, emptyMap())
        when (answer.status) {
            in 200..299 -> {
                val entry = answer.body?.let(MdbListParser::parse) ?: return cached?.entry
                if (keys.state(Service.MdbList).value?.check != KeyCheck.Accepted) keys.markChecked(Service.MdbList, accepted = true)
                withContext(Dispatchers.IO) { store.write(name, Saved(clock(), entry)) }
                return entry
            }
            // Not a title MDBList knows: remembered (as nothing) for a week so it is not asked again on every visit.
            404 -> { withContext(Dispatchers.IO) { store.write(name, Saved(clock(), null)) }; return null }
            401, 403 -> { keys.markChecked(Service.MdbList, accepted = false); return cached?.entry }
            429 -> { pausedUntil = pauseAfterLimit(clock(), answer.retryAfterSeconds); return cached?.entry }
            else -> return cached?.entry
        }
    }

    /** After a 429: until the service says (Retry-After), else the next midnight UTC, when its daily count resets. */
    internal fun pauseAfterLimit(now: Long, retryAfterSeconds: Long?): Long {
        if (retryAfterSeconds != null && retryAfterSeconds in 1..(2L * 24 * 60 * 60)) return now + retryAfterSeconds * 1000
        val today = java.time.Instant.ofEpochMilli(now).atZone(ZoneOffset.UTC).toLocalDate()
        return today.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    }

    private fun freshFor(entry: TitleFactsEntry?): Long {
        val year = entry?.year ?: return FreshMs
        val thisYear = java.time.Instant.ofEpochMilli(clock()).atZone(ZoneOffset.UTC).year
        return if (thisYear - year >= 2) OldTitleFreshMs else FreshMs
    }

    /** Whether [lookup] is holding off after a 429 now. */
    val paused: Boolean get() = clock() < pausedUntil
}

/** One kept answer: when it was saved, and what it said (null: MDBList does not know the title). */
internal data class Saved(val savedAt: Long, val entry: TitleFactsEntry?) {
    fun encode(): String = buildJsonObject {
        put("v", 1); put("savedAt", savedAt)
        entry?.let { e ->
            put("found", true)
            e.ratings.imdb?.let { put("imdb", it) }; e.ratings.tomatoes?.let { put("tomatoes", it) }
            e.ratings.audience?.let { put("audience", it) }; e.ratings.metacritic?.let { put("metacritic", it) }
            e.certification?.let { put("certification", it) }; e.ageRating?.let { put("ageRating", it) }; e.year?.let { put("year", it) }
        }
    }.toString()

    companion object {
        fun decode(text: String): Saved? = runCatching {
            val o = Json.parseToJsonElement(text) as JsonObject
            fun p(name: String) = o[name] as? JsonPrimitive
            val savedAt = p("savedAt")?.longOrNull ?: return null
            if (p("found")?.contentOrNull != "true") return Saved(savedAt, null)
            Saved(savedAt, TitleFactsEntry(
                Ratings(p("imdb")?.contentOrNull?.toFloatOrNull(), p("tomatoes")?.contentOrNull?.toIntOrNull(),
                    p("audience")?.contentOrNull?.toIntOrNull(), p("metacritic")?.contentOrNull?.toIntOrNull()),
                p("certification")?.contentOrNull, p("ageRating")?.contentOrNull?.toIntOrNull(), p("year")?.contentOrNull?.toIntOrNull()))
        }.getOrNull()
    }
}

/** Answers in memory (a small LRU) and, when there is a folder, one small JSON file per title. */
internal class FactsStore(private val dir: File?) {
    private val memory = object : LinkedHashMap<String, Saved>(64, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Saved>) = size > 200
    }
    private val missing = HashSet<String>()

    fun peek(name: String): Saved? = synchronized(memory) { memory[name] }

    fun read(name: String): Saved? {
        synchronized(memory) { memory[name]?.let { return it }; if (name in missing) return null }
        val file = dir?.let { File(it, "$name.json") }
        val saved = file?.takeIf { it.isFile }?.let { runCatching { Saved.decode(it.readText()) }.getOrNull() }
        synchronized(memory) { if (saved != null) memory[name] = saved else missing += name }
        return saved
    }

    fun write(name: String, saved: Saved) {
        synchronized(memory) { memory[name] = saved; missing -= name }
        val folder = dir ?: return
        runCatching {
            folder.mkdirs()
            val target = File(folder, "$name.json")
            val temp = File(folder, "$name.json.tmp")
            temp.writeText(saved.encode())
            if (!temp.renameTo(target)) { target.delete(); temp.renameTo(target) }
        }
    }
}
