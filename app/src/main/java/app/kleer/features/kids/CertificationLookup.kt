package app.kleer.features.kids

import app.kleer.features.keys.Service
import app.kleer.features.keys.ServiceAnswer
import app.kleer.features.keys.ServiceKeys
import app.kleer.features.ratings.TitleFacts
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** A POST of a JSON body (MDBList's batch endpoint). The answer may be large (200 titles), so the cap is higher than [app.kleer.features.keys.ServiceHttp]'s. */
internal fun interface BatchHttp {
    suspend fun post(url: String, json: String): ServiceAnswer

    companion object {
        private const val MAX_BODY = 4 * 1024 * 1024
        val Real = BatchHttp { url, json ->
            withContext(Dispatchers.IO) {
                withTimeoutOrNull(15_000) {
                    runCatching {
                        val connection = URL(url).openConnection() as HttpURLConnection
                        try {
                            connection.connectTimeout = 4_000; connection.readTimeout = 10_000
                            connection.instanceFollowRedirects = false
                            connection.requestMethod = "POST"; connection.doOutput = true
                            connection.setRequestProperty("Content-Type", "application/json")
                            connection.setRequestProperty("Accept", "application/json")
                            connection.setRequestProperty("User-Agent", "Kleer")
                            connection.outputStream.use { it.write(json.toByteArray()) }
                            val status = connection.responseCode
                            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                            val body = stream?.bufferedReader()?.use { r ->
                                val text = StringBuilder(); val buf = CharArray(16 * 1024)
                                while (true) { val n = r.read(buf); if (n < 0) break; text.append(buf, 0, n); if (text.length > MAX_BODY) return@use null }
                                text.toString()
                            }
                            ServiceAnswer(status, body, connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull())
                        } finally { connection.disconnect() }
                    }.getOrNull()
                } ?: ServiceAnswer(0, null)
            }
        }
    }
}

/** What is known of a title's certification: [value] null means MDBList answered and has none (hidden in kids profiles). */
internal data class KnownCertification(val value: String?, val savedAt: Long)

/**
 * Age certifications for whole rows of posters, for the kids filter: MDBList's batch endpoint
 * (`POST https://api.mdblist.com/imdb/{movie|show}?apikey=KEY` with `{"ids": [...]}`, up to 200 ids, answered with an
 * array of items carrying `ids.imdb` and `certification`), with the viewer's own MDBList key.
 *
 * - Answers are kept on disk: a certification for [KnownMs] (90 days: they rarely change), "none" for [UnknownMs] (7 days).
 * - Ids asked for while a request runs join the next one; an id already being asked is never asked twice.
 * - Budget: at most [DailyRequests] batch requests per UTC day (counted on disk), a small share of the free key's daily
 *   allowance (about 1,000), so title pages (ratings) keep theirs. Over budget, titles simply stay hidden until tomorrow.
 * - A 429 stops all requests until the next midnight UTC (or Retry-After); a 401/403 marks the key as not accepted.
 * Sent: IMDb ids and the key, nothing about the profile, device or account.
 */
internal class CertificationLookup(private val dir: File?, private val keys: ServiceKeys,
    private val http: BatchHttp = BatchHttp.Real, private val clock: () -> Long = System::currentTimeMillis) {
    private val memory = HashMap<String, KnownCertification>()
    private val asking = HashSet<String>()
    private val waiting = LinkedHashSet<String>()
    private val run = Mutex()
    private var loaded = false
    private var pausedUntil = 0L
    private var day = -1L
    private var spentToday = 0
    private val answers = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** Emits when answers arrived (the filter re-filters; the seam merges bursts). */
    val changes: SharedFlow<Unit> = answers.asSharedFlow()

    /** Memory only, any thread: the answer for this title, or null while not known (hidden meanwhile). */
    fun known(type: String, id: String): KnownCertification? {
        val name = key(type, id) ?: return null
        synchronized(memory) { memory[name]?.let { return it } }
        // A title page opened with a key already knows it.
        TitleFacts.peek(type, id)?.let { saved -> return KnownCertification(saved.entry?.certification, saved.savedAt) }
        return null
    }

    /** Asks for every title of [items] (type to id) not known or stale; returns once the answers are in (or not to be had). */
    suspend fun request(items: Collection<Pair<String, String>>) {
        loadOnce()
        val now = clock()
        synchronized(memory) {
            items.forEach { (type, id) ->
                val name = key(type, id) ?: return@forEach
                val have = memory[name]
                if ((have == null || !fresh(have, now)) && name !in asking) waiting += name
            }
        }
        flush()
    }

    private suspend fun flush() = run.withLock {
        while (true) {
            val batch = synchronized(memory) {
                val first = waiting.firstOrNull() ?: return@withLock
                val kind = first.substringBefore('-')
                waiting.filter { it.startsWith("$kind-") }.take(BatchSize).also { taken -> waiting.removeAll(taken.toSet()); asking.addAll(taken) }
            }
            try { if (!ask(batch)) { synchronized(memory) { waiting.clear() }; return@withLock } }
            finally { synchronized(memory) { asking.removeAll(batch.toSet()) } }
        }
    }

    /** False when nothing more should be asked now (no key, paused, over budget). */
    private suspend fun ask(batch: List<String>): Boolean {
        val now = clock()
        if (now < pausedUntil) return false
        val state = keys.state(Service.MdbList).value
        if (state != null && !state.usable) return false
        val today = now / DayMs
        if (today != day) { day = today; spentToday = 0 }
        if (spentToday >= DailyRequests) return false
        val key = keys.get(Service.MdbList) ?: return false
        val kind = batch.first().substringBefore('-')
        spentToday++
        save()
        val body = buildJsonObject { put("ids", buildJsonArray { batch.forEach { add(JsonPrimitive(it.substringAfter('-'))) } }) }.toString()
        val answer = http.post("https://api.mdblist.com/imdb/$kind?apikey=${URLEncoder.encode(key, "UTF-8")}", body)
        when (answer.status) {
            in 200..299 -> {
                val found = parse(answer.body ?: return true)
                val at = clock()
                synchronized(memory) { batch.forEach { name -> memory[name] = KnownCertification(found[name.substringAfter('-')], at) } }
                save(); answers.tryEmit(Unit)
                return true
            }
            401, 403 -> { keys.markChecked(Service.MdbList, accepted = false); return false }
            429 -> { pausedUntil = TitleFacts.pauseAfterLimit(clock(), answer.retryAfterSeconds); return false }
            else -> return false
        }
    }

    private fun fresh(known: KnownCertification, now: Long) = now - known.savedAt < if (known.value != null) KnownMs else UnknownMs

    private fun key(type: String, id: String): String? {
        val kind = when (type.lowercase()) { "movie" -> "movie"; "series", "show", "tv" -> "show"; else -> return null }
        return "$kind-" + (TitleFacts.imdbId(id) ?: return null)
    }

    private suspend fun loadOnce() {
        if (loaded) return
        var read = 0
        withContext(Dispatchers.IO) {
            val text = dir?.let { File(it, FileName) }?.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
            val o = text?.let { runCatching { Json.parseToJsonElement(it) as JsonObject }.getOrNull() }
            synchronized(memory) {
                (o?.get("titles") as? JsonObject)?.forEach { (name, v) ->
                    val e = v as? JsonObject ?: return@forEach
                    val at = (e["t"] as? JsonPrimitive)?.longOrNull ?: return@forEach
                    if (memory.putIfAbsent(name, KnownCertification((e["c"] as? JsonPrimitive)?.contentOrNull, at)) == null) read++
                }
                day = (o?.get("day") as? JsonPrimitive)?.longOrNull ?: -1
                spentToday = (o?.get("spent") as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
                loaded = true
            }
        }
        // Titles hidden at start only because the disk had not been read yet show now, without asking MDBList.
        if (read > 0) answers.tryEmit(Unit)
    }

    private suspend fun save() {
        val folder = dir ?: return
        val now = clock()
        val text = synchronized(memory) {
            buildJsonObject {
                put("v", 1); put("day", day); put("spent", spentToday)
                put("titles", buildJsonObject {
                    memory.forEach { (name, k) -> if (fresh(k, now)) put(name, buildJsonObject { put("c", k.value); put("t", k.savedAt) }) }
                })
            }.toString()
        }
        withContext(Dispatchers.IO) {
            runCatching {
                folder.mkdirs()
                val temp = File(folder, "$FileName.tmp"); temp.writeText(text)
                val target = File(folder, FileName)
                if (!temp.renameTo(target)) { target.delete(); temp.renameTo(target) }
            }
        }
    }

    companion object {
        const val BatchSize = 200
        const val DailyRequests = 100
        const val KnownMs = 90L * 24 * 60 * 60 * 1000
        const val UnknownMs = 7L * 24 * 60 * 60 * 1000
        private const val DayMs = 24L * 60 * 60 * 1000
        const val FileName = "certifications.json"

        /** imdb id to certification (null when the item has none or "NR"-like text: [Certifications.rung] decides later). */
        fun parse(body: String): Map<String, String?> {
            val array = runCatching { Json.parseToJsonElement(body) as? JsonArray }.getOrNull() ?: return emptyMap()
            return array.mapNotNull { it as? JsonObject }.mapNotNull { item ->
                val imdb = ((item["ids"] as? JsonObject)?.get("imdb") as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val cert = (item["certification"]?.takeIf { it !is JsonNull } as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                imdb to cert
            }.toMap()
        }

        @Suppress("unused") private fun utcDay(now: Long) = Instant.ofEpochMilli(now).atZone(ZoneOffset.UTC).toLocalDate()
    }
}
