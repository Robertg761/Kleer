package app.kleer.features

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Genres of watched titles, for "Top genres". Library items carry none, so they are looked up in Cinemeta (the
 * catalog addon Kleer already uses) one title at a time, most watched first, at most [perVisit] lookups each time the
 * page opens, and remembered on disk in [file] (a title's genres do not change). A failed lookup is not remembered
 * (it is tried on a later visit); a title Cinemeta does not know, or whose answer is oversized, is remembered as
 * having none. Lookups stop when the page closes and whenever playback is not idle.
 */
internal class GenreCache(private val file: File?, private val lookup: suspend (type: String, id: String) -> GenreAnswer,
    private val perVisit: Int = 12, private val maxKept: Int = 2000) {
    sealed interface GenreAnswer { class Found(val genres: List<String>) : GenreAnswer; data object Unknown : GenreAnswer; data object Failed : GenreAnswer }

    private val known = LinkedHashMap<String, List<String>>()
    private var loaded = false

    /** Every genre remembered so far (reads the file the first time: call off the main thread). */
    @Synchronized fun known(): Map<String, List<String>> { load(); return HashMap(known) }

    /**
     * Looks up the titles of [titles] whose genres are not known, in order, at most [perVisit] of them, calling
     * [settled] with all known genres after each answer. Call off the main thread.
     */
    suspend fun resolve(titles: List<Pair<String, String>>, mayLookUp: () -> Boolean = { true },
        settled: (Map<String, List<String>>) -> Unit) {
        val missing = synchronized(this) { load(); titles.filter { (type, id) -> id !in known && lookupable(type, id) } }.take(perVisit)
        for ((type, id) in missing) {
            // Stops when the page closes (its effect is cancelled) and as soon as anything plays.
            currentCoroutineContext().ensureActive()
            if (!mayLookUp()) return
            val genres = when (val answer = lookup(type, id)) {
                is GenreAnswer.Found -> answer.genres
                GenreAnswer.Unknown -> emptyList()
                GenreAnswer.Failed -> continue
            }
            settled(synchronized(this) { known[id] = genres; trim(); save(); HashMap(known) })
        }
    }

    private fun trim() { while (known.size > maxKept) known.remove(known.keys.first()) }

    private fun load() {
        if (loaded) return
        loaded = true
        val text = file?.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() } ?: return
        text.lineSequence().forEach { line ->
            val parts = line.split('\t')
            if (parts.size >= 1 && parts[0].isNotEmpty()) known[parts[0]] = parts.drop(1).filter { it.isNotBlank() }
        }
    }

    private fun save() {
        val target = file ?: return
        runCatching {
            target.parentFile?.mkdirs()
            val temp = File(target.path + ".tmp")
            temp.writeText(known.entries.joinToString("\n") { (id, genres) -> (listOf(id) + genres).joinToString("\t") })
            if (!temp.renameTo(target)) { target.delete(); temp.renameTo(target) }
        }
    }

    companion object {
        private val ImdbId = Regex("tt\\d{1,10}")
        fun lookupable(type: String, id: String) = (type == "movie" || type == "series") && ImdbId.matches(id)

        /** Cinemeta's answer for one title: its `genres` (or `genre`) list. */
        fun parse(body: String): GenreAnswer {
            val meta = runCatching { (Json.parseToJsonElement(body) as? JsonObject)?.get("meta") as? JsonObject }.getOrNull()
                ?: return GenreAnswer.Unknown
            fun list(key: String) = (meta[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            return GenreAnswer.Found(list("genres").ifEmpty { list("genre") }.map { it.take(40) }.distinct().take(8))
        }

        /** One GET to Cinemeta, as the app's other lookups do it (short timeouts, a size cap). Blocking: call on IO. */
        fun cinemeta(type: String, id: String): GenreAnswer = runCatching {
            if (!lookupable(type, id)) return@runCatching GenreAnswer.Unknown
            val connection = URL("https://v3-cinemeta.strem.io/meta/$type/$id.json").openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 5_000; connection.readTimeout = 5_000
                connection.setRequestProperty("Accept", "application/json")
                connection.setRequestProperty("User-Agent", "Kleer")
                when (connection.responseCode) {
                    404 -> return@runCatching GenreAnswer.Unknown
                    200 -> Unit
                    else -> return@runCatching GenreAnswer.Failed
                }
                val text = StringBuilder()
                connection.inputStream.bufferedReader().use { reader ->
                    val buffer = CharArray(16 * 1024)
                    while (true) {
                        val read = reader.read(buffer)
                        if (read < 0) break
                        text.append(buffer, 0, read)
                        // Oversized: remembered as none, so it is not fetched again on every visit.
                        if (text.length > 2 * 1024 * 1024) return@runCatching GenreAnswer.Unknown
                    }
                }
                parse(text.toString())
            } finally { connection.disconnect() }
        }.getOrDefault(GenreAnswer.Failed)

        @Volatile private var shared: GenreCache? = null
        fun get(context: android.content.Context): GenreCache = shared ?: synchronized(this) {
            shared ?: GenreCache(File(context.filesDir, "viewing-log/genres.tsv"), { type, id -> cinemeta(type, id) }).also { shared = it }
        }
        internal fun installForTests(cache: GenreCache?) { shared = cache }
    }
}
