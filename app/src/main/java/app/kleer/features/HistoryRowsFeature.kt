package app.kleer.features

import app.kleer.core.CatalogRow
import app.kleer.core.CoreFacade
import app.kleer.core.MediaItem
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** The finished rows of each profile, one small file per profile, in the app's private files. */
internal class HistoryRowsStore(private val dir: File) {
    private fun file(profile: String) = File(dir, MessageDigest.getInstance("SHA-256").digest(profile.toByteArray())
        .take(12).joinToString("") { "%02x".format(it) } + ".json")
    fun read(profile: String): HistoryCache? = runCatching { file(profile).takeIf { it.isFile }?.readText()?.let(HistoryCache::decode) }.getOrNull()
    fun write(profile: String, cache: HistoryCache) {
        runCatching {
            dir.mkdirs()
            val target = file(profile); val temp = File(dir, target.name + ".tmp")
            temp.writeText(cache.encode()); if (!temp.renameTo(target)) { target.delete(); temp.renameTo(target) }
        }
    }

    companion object {
        /** Set by [HomeFeatures.onStart] (or a test); the rows wait for it. */
        val installed = MutableStateFlow<HistoryRowsStore?>(null)
    }
}

/**
 * Reads the installed Cinemeta addon (the standard metadata addon): a title's metadata and its popular titles per genre.
 * Used only while Cinemeta is installed and turned on; no key, no other service.
 */
internal class CinemetaPickSource(private val base: String = BASE) : PickSource {
    override fun knows(id: String) = IMDB.matches(id)
    override suspend fun describe(type: String, id: String): MediaItem? =
        fetch("$base/meta/$type/$id.json")?.let { (it["meta"] as? JsonObject)?.let(::item) }
    override suspend fun popular(type: String, genre: String): List<MediaItem> =
        fetch("$base/catalog/$type/top/genre=${URLEncoder.encode(genre, "UTF-8").replace("+", "%20")}.json")
            ?.let { (it["metas"] as? JsonArray).orEmpty().mapNotNull { meta -> (meta as? JsonObject)?.let(::item) } }.orEmpty()

    private fun item(json: JsonObject): MediaItem? {
        fun text(key: String) = (json[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val id = text("id") ?: return null; val type = text("type") ?: return null; val name = text("name") ?: return null
        return MediaItem(id, type, name, text("poster")?.takeIf { it.startsWith("https://") }, payload = json)
    }

    private suspend fun fetch(url: String): JsonObject? = withContext(Dispatchers.IO) {
        runCatching {
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 5_000; connection.readTimeout = 6_000
                connection.setRequestProperty("Accept", "application/json"); connection.setRequestProperty("User-Agent", "Kleer")
                if (connection.responseCode != 200) return@runCatching null
                val text = connection.inputStream.bufferedReader().use { reader ->
                    val out = StringBuilder(); val buffer = CharArray(16 * 1024)
                    while (true) { val read = reader.read(buffer); if (read < 0) break; out.append(buffer, 0, read)
                        if (out.length > 3 * 1024 * 1024) return@runCatching null }
                    out.toString()
                }
                Json.parseToJsonElement(text) as? JsonObject
            } finally { connection.disconnect() }
        }.getOrNull()
    }

    companion object {
        const val BASE = "https://v3-cinemeta.strem.io"
        private val IMDB = Regex("tt\\d{5,10}")
        /** The source when Cinemeta is installed and on, else null (no rows). */
        fun ifInstalled(core: CoreFacade): PickSource? =
            if (core.state.value.addons.any { it.manifestId == "com.linvo.cinemeta" && it.enabled }) CinemetaPickSource() else null
    }
}

/**
 * "Because you watched …" and "More <genre>" rows, per profile. Home is never held up: the rows shown come from the
 * profile's cache file only. After Home has loaded, the rows are rebuilt in the background when the cache is older than
 * about a day or the history changed; the new rows are saved and shown at the next visit (the next start of the app, or
 * when this profile is chosen again), so nothing moves under the viewer's focus.
 */
internal class HistoryRowsTransform(
    private val source: (ContentFilterEnv) -> PickSource? = { CinemetaPickSource.ifInstalled(it.core) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val settleMs: Long = 5_000,
    private val homeWaitMs: Long = 30_000,
    /** Tests only: the profile flow (the app's is [ContentFilterEnv.profileIds]). */
    private val profiles: ((ContentFilterEnv) -> Flow<String>)? = null,
) : HomeRowsTransform {
    override fun create(env: ContentFilterEnv): LiveHomeRows = Live(env)

    private inner class Live(private val env: ContentFilterEnv) : LiveHomeRows {
        private val rows = MutableStateFlow<List<CatalogRow>>(emptyList())
        override val active = MutableStateFlow(false)
        override val changes: Flow<Unit> = rows.map { }

        init {
            HistoryPicks.Keys.forEach { HomeRowLabels.register(it, HistoryPicks.SOURCE) }
            env.scope.launch {
                (profiles?.invoke(env) ?: env.profileIds()).collectLatest { profile ->
                    // The previous person's rows go at once.
                    rows.value = emptyList(); active.value = false
                    if (profile == app.kleer.settings.GuestProfileId) return@collectLatest
                    val store = HistoryRowsStore.installed.filterNotNull().first()
                    val cached = withContext(Dispatchers.IO) { store.read(profile) }
                    cached?.let { reveal(it) }
                    refreshLater(profile, store, cached)
                }
            }
        }

        private fun reveal(cache: HistoryCache) {
            // Each row once, each title once in a row: Home keys rows and cards, and a repeat would crash it.
            val shown = HistoryPicks.fresh(cache.rows, HistoryPicks.known(env.core.state.value.library))
                .distinctBy { it.key }
                .map { FeatureRows.row(it.key, it.name, it.type, it.items.distinctBy { item -> item.type + item.id }) }
            rows.value = shown; active.value = shown.isNotEmpty()
        }

        private suspend fun refreshLater(profile: String, store: HistoryRowsStore, cached: HistoryCache?) {
            // Only once Home has its rows (or gave up waiting), and a little after: Home's own requests go first.
            withTimeoutOrNull(homeWaitMs) { env.core.state.first { s -> s.catalogRows.isNotEmpty() && s.catalogRows.none { it.loading } } }
            delay(settleMs)
            val library = env.core.state.value.library
            val signature = HistoryPicks.signature(library)
            if (cached != null && !cached.stale(clock(), signature)) return
            val pickSource = Answered(source(env) ?: return)
            val built = withContext(Dispatchers.IO) { withTimeoutOrNull(45_000) { HistoryPicks.build(library, pickSource) } } ?: return
            // Offline (or Cinemeta down): nothing answered, so the rows saved before stay and the next start tries again.
            if (pickSource.unreachable) return
            withContext(Dispatchers.IO) { store.write(profile, HistoryCache(clock(), signature, built)) }
        }

        override fun apply(rows: List<CatalogRow>): List<CatalogRow> {
            val mine = this.rows.value
            // A row key already on Home (another feature's) is never added a second time.
            val clash = mine.any { row -> rows.any { it.key == row.key } }
            return HistoryPicks.place(rows, if (clash) mine.filter { row -> rows.none { it.key == row.key } } else mine)
        }
    }

}

/**
 * Notes whether [source] answered: when no title could be described, or no catalog asked for came back, the build says
 * nothing about the history and must not replace the rows saved before.
 */
private class Answered(private val source: PickSource) : PickSource by source {
    @Volatile private var described = false
    @Volatile private var catalogsAsked = false
    @Volatile private var catalogsAnswered = false
    @Volatile private var describesAsked = false
    val unreachable get() = (describesAsked && !described) || (catalogsAsked && !catalogsAnswered)
    override suspend fun describe(type: String, id: String): MediaItem? {
        describesAsked = true
        return source.describe(type, id)?.also { described = true }
    }
    override suspend fun popular(type: String, genre: String): List<MediaItem> {
        catalogsAsked = true
        return source.popular(type, genre).also { if (it.isNotEmpty()) catalogsAnswered = true }
    }
}

/** The app's history rows. */
internal val HistoryRows: HomeRowsTransform = HistoryRowsTransform()
