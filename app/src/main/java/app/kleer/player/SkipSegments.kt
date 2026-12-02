package app.kleer.player

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Skip intro and Skip recap.
 *
 * Kleer streams files straight from addons, so there is no server that could study a series' episodes and find its
 * opening the way Plex or Jellyfin do. Instead the episode's IMDb id, season and number are looked up in three free,
 * community-made timestamp databases at once: TheIntroDB, IntroDB and SkipDB. Each answers with where the intro (and
 * a "previously on" recap, and the end credits) sit in some release of that episode. Releases differ (one has a
 * studio logo up front, another a longer recap), so the answers are compared: where two databases agree, that is the
 * window; where they do not, the one that says its timing was measured on a file of this file's length wins.
 */
data class SkipLookup(val imdbId: String, val season: Int, val episode: Int) {
    init { require(IMDB_ID.matches(imdbId) && season >= 0 && episode >= 0) }
    override fun toString() = "SkipLookup([private])"

    companion object {
        private val IMDB_ID = Regex("tt\\d{5,10}")
        /** A series episode with an IMDb id; anything else (movies, imports, other id schemes) has nothing to look up. */
        fun of(type: String?, id: String?, season: Int?, episode: Int?): SkipLookup? =
            if (type == "series" && id != null && IMDB_ID.matches(id) && season != null && episode != null && season >= 0 && episode > 0)
                SkipLookup(id, season, episode) else null
    }
}

enum class SkipKind { INTRO, RECAP }

/** A part of the episode that can be skipped: [startMs] until [endMs], where playback continues. */
data class SkipSegment(val kind: SkipKind, val startMs: Long, val endMs: Long) {
    val label: String get() = if (kind == SkipKind.INTRO) "Skip intro" else "Skip recap"
}

/** What is known about one episode: its skippable parts, and where its end credits begin, when anyone has said. */
data class SkipSegments(val segments: List<SkipSegment>, val creditsStartMs: Long? = null) {
    /** The part being played at [positionMs], if it can still be skipped (not in its last second and a half). */
    fun at(positionMs: Long): SkipSegment? =
        segments.firstOrNull { positionMs >= it.startMs && positionMs < it.endMs - SKIP_TAIL_MS }

    companion object {
        val NONE = SkipSegments(emptyList())
        /** Too close to the end of a part to be worth a button: the jump would be shorter than the reaction. */
        const val SKIP_TAIL_MS = 1_500L
    }
}

/** How much one database's answer is worth for this file. */
internal enum class Trust(val weight: Int) {
    /** Measured on a release of this file's length (or adjusted to it by the database). */
    MATCHED(3),
    /** Said about the episode, for no particular release. */
    PLAIN(2),
    /** Measured on a release of a clearly different length. */
    MISMATCHED(1),
}

internal data class Candidate(val source: String, val kind: SkipKind?, val startMs: Long, val endMs: Long?, val trust: Trust)

internal object SkipSegmentMerge {
    /** Two answers within this of each other at both ends describe the same intro. */
    private const val AGREE_MS = 6_000L
    private const val MIN_LENGTH_MS = 5_000L
    private const val MAX_LENGTH_MS = 5 * 60_000L
    /** Credits starting earlier than this share of the episode are not believed (and would offer Next episode too soon). */
    private const val CREDITS_EARLIEST = .7
    /** Nor credits said to run longer than this. */
    private const val CREDITS_LONGEST = 6 * 60_000L

    fun merge(candidates: List<Candidate>, durationMs: Long?): SkipSegments {
        val segments = listOf(SkipKind.INTRO, SkipKind.RECAP).mapNotNull { kind ->
            pick(candidates.filter { it.kind == kind && it.endMs != null && plausible(it, durationMs) })
                ?.let { SkipSegment(kind, it.startMs, it.endMs!!) }
        }.sortedBy { it.startMs }.fold(emptyList<SkipSegment>()) { kept, next ->
            // A recap and an intro that overlap (one database calls the whole opening "intro") are one jump.
            val last = kept.lastOrNull()
            if (last != null && next.startMs < last.endMs) kept.dropLast(1) + last.copy(endMs = maxOf(last.endMs, next.endMs))
            else kept + next
        }
        val credits = pick(candidates.filter { it.kind == null && it.startMs > 0 &&
            (durationMs == null || it.startMs in maxOf((durationMs * CREDITS_EARLIEST).toLong(), durationMs - CREDITS_LONGEST) until durationMs) })
        return SkipSegments(segments, credits?.startMs)
    }

    private fun plausible(candidate: Candidate, durationMs: Long?): Boolean {
        val end = candidate.endMs ?: return false
        val length = end - candidate.startMs
        return candidate.startMs >= 0 && length in MIN_LENGTH_MS..MAX_LENGTH_MS &&
            (durationMs == null || end < durationMs - 60_000L)
    }

    /**
     * Group answers that agree; the group with the most weight wins, then the one holding the most trusted single
     * answer, then the earlier-listed database. The group's most trusted answer gives the times.
     */
    private fun pick(candidates: List<Candidate>): Candidate? {
        if (candidates.isEmpty()) return null
        val groups = candidates.map { anchor -> candidates.filter { agree(anchor, it) } }.distinct()
        val best = groups.maxWithOrNull(compareBy<List<Candidate>>({ group -> group.sumOf { it.trust.weight } },
            { group -> group.maxOf { it.trust.weight } },
            { group -> -group.minOf { candidates.indexOf(it) } })) ?: return null
        return best.sortedWith(compareByDescending<Candidate> { it.trust.weight }.thenBy { candidates.indexOf(it) }).first()
    }

    private fun agree(a: Candidate, b: Candidate): Boolean =
        abs(a.startMs - b.startMs) <= AGREE_MS && (a.endMs == null || b.endMs == null || abs(a.endMs - b.endMs) <= AGREE_MS)
}

/** Reads each database's answer. Separate from the network so it can be checked with recorded answers. */
internal object SkipSegmentParsers {
    /** Lengths this close are the same release (frame rates and container padding vary a little; a recap does not). */
    private fun sameLength(a: Long, b: Long) = abs(a - b) <= maxOf(5_000L, (b * .003).toLong())

    /** TheIntroDB v4: arrays of {start_ms, end_ms} per kind; null start is the beginning, null end is the end. */
    fun theIntroDb(body: String, durationMs: Long?): List<Candidate> {
        val json = parse(body) ?: return emptyList()
        val group = json.ms("group_duration_ms")?.takeIf { it > 0 }
        val trust = when {
            group == null || durationMs == null -> Trust.PLAIN
            sameLength(group, durationMs) -> Trust.MATCHED
            else -> Trust.MISMATCHED
        }
        fun read(name: String, kind: SkipKind?) = (json[name] as? JsonArray).orEmpty().mapNotNull { item ->
            (item as? JsonObject)?.let { Candidate("theintrodb", kind, it.ms("start_ms") ?: 0L, it.ms("end_ms"), trust) }
        }
        return read("intro", SkipKind.INTRO) + read("recap", SkipKind.RECAP) + read("credits", null)
    }

    /** IntroDB: one {start_ms, end_ms} object (or null) per kind; no release length, so plain trust. */
    fun introDb(body: String): List<Candidate> {
        val json = parse(body) ?: return emptyList()
        fun read(name: String, kind: SkipKind?) = (json[name] as? JsonObject)?.let { item ->
            Candidate("introdb", kind, item.ms("start_ms") ?: 0L, item.ms("end_ms"), Trust.PLAIN)
        }
        return listOfNotNull(read("intro", SkipKind.INTRO), read("recap", SkipKind.RECAP), read("outro", null))
    }

    /** SkipDB: segments.{intro,recap,outro}, each saying how well it matched the length it was asked about. */
    fun skipDb(body: String): List<Candidate> {
        val segments = parse(body)?.get("segments") as? JsonObject ?: return emptyList()
        fun read(name: String, kind: SkipKind?) = (segments[name] as? JsonObject)?.let { item ->
            val trust = when ((item["match"] as? JsonPrimitive)?.takeIf { it.isString }?.content) {
                "exact", "shifted" -> Trust.MATCHED
                "out-of-range" -> Trust.MISMATCHED
                else -> Trust.PLAIN
            }
            Candidate("skipdb", kind, item.ms("start_ms") ?: 0L, item.ms("end_ms"), trust)
        }
        return listOfNotNull(read("intro", SkipKind.INTRO), read("recap", SkipKind.RECAP), read("outro", null))
    }

    private fun parse(body: String): JsonObject? = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()

    private fun JsonObject.ms(name: String): Long? {
        val value = this[name] as? JsonPrimitive ?: return null
        if (value is JsonNull || value.isString) return null
        return value.longOrNull ?: value.doubleOrNull?.takeIf { it.isFinite() }?.toLong()
    }
}

/** Looks an episode up in the three databases at once, a few seconds at most, and remembers answers for the session. */
object SkipSegmentRepository {
    private const val TIMEOUT_MS = 6_000L
    private val cache = object : LinkedHashMap<String, SkipSegments>(32, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SkipSegments>) = size > 64
    }

    suspend fun lookup(key: SkipLookup, durationMs: Long?): SkipSegments {
        // Lengths are rounded to the minute for the cache, so a source switch to the same release reuses the answer.
        val cacheKey = "${key.imdbId}:${key.season}:${key.episode}:${durationMs?.div(60_000)}"
        synchronized(cache) { cache[cacheKey] }?.let { return it }
        val result = withContext(Dispatchers.IO) {
            withTimeoutOrNull(TIMEOUT_MS) {
                coroutineScope {
                    val query = "season=${key.season}&episode=${key.episode}"
                    val id = URLEncoder.encode(key.imdbId, "UTF-8")
                    val theIntroDb = async { fetch("https://api.theintrodb.org/v4/media?imdb_id=$id&$query&details=true" +
                        (durationMs?.let { "&duration_ms=$it" } ?: ""))?.let { body ->
                        runCatching { SkipSegmentParsers.theIntroDb(body, durationMs) }.getOrNull() } }
                    val introDb = async { fetch("https://api.introdb.app/segments?imdb_id=$id&$query")?.let { body ->
                        runCatching { SkipSegmentParsers.introDb(body) }.getOrNull() } }
                    val skipDb = async { fetch("https://api.skipdb.tv/api/segments?imdb_id=$id&$query" +
                        (durationMs?.let { "&duration=${it / 1000}" } ?: ""))?.let { body ->
                        runCatching { SkipSegmentParsers.skipDb(body) }.getOrNull() } }
                    // Listed in order of preference when answers tie.
                    SkipSegmentMerge.merge(listOf(theIntroDb, skipDb, introDb).flatMap { it.await().orEmpty() }, durationMs)
                }
            }
        } ?: return SkipSegments.NONE // Not remembered: a slow network now may answer next time.
        synchronized(cache) { cache[cacheKey] = result }
        return result
    }

    /** One GET; any failure (offline, not found, malformed) is simply no answer from that database. */
    private fun fetch(url: String): String? = runCatching {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 4_000
            connection.readTimeout = 4_000
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", "Kleer")
            if (connection.responseCode != 200) return@runCatching null
            connection.inputStream.bufferedReader().use { reader ->
                // Answers are a few hundred bytes; anything far larger is not one.
                val text = StringBuilder()
                val buffer = CharArray(8 * 1024)
                while (true) {
                    val read = reader.read(buffer)
                    if (read < 0) break
                    text.append(buffer, 0, read)
                    if (text.length > 64 * 1024) return@runCatching null
                }
                text.toString().takeIf { it.isNotBlank() }
            }
        } finally { connection.disconnect() }
    }.getOrNull()
}
