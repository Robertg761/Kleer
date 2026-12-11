package app.kleer.features

import app.kleer.core.CatalogRow
import app.kleer.core.MediaItem
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/**
 * The Simkl "plan to watch" list of each profile, cached on the device (one small file per profile). Refreshed in the
 * background at most every [refreshMs], and only when `/sync/activities` says the watchlist changed; Home reads
 * memory only, so its first draw never waits for Simkl.
 */
internal class SimklWatchlistCache(private val dir: File?, private val now: () -> Long = System::currentTimeMillis,
    private val refreshMs: Long = 4 * 3_600_000L) {
    data class Saved(val stamp: String?, val fetchedAt: Long, val titles: List<SimklTitle>)

    /** Per profile; absent: not read yet or not connected. */
    val lists = MutableStateFlow<Map<String, List<SimklTitle>>>(emptyMap())

    private fun file(profile: String) = dir?.let { File(it, "simkl-watchlist-${SimklAccounts.hash(profile)}.tsv") }

    fun read(profile: String): Saved? {
        val lines = runCatching { file(profile)?.takeIf { it.isFile }?.readLines() }.getOrNull() ?: return null
        val head = lines.firstOrNull()?.split('\t') ?: return null
        val titles = lines.drop(1).mapNotNull { line ->
            val p = line.split('\t')
            if (p.size != 5 || !SimklApi.IMDB.matches(p[0])) null
            else SimklTitle(p[0], p[1], p[2], p[3].ifEmpty { null }, p[4].ifEmpty { null })
        }
        return Saved(head.getOrNull(0)?.ifEmpty { null }, head.getOrNull(1)?.toLongOrNull() ?: 0, titles)
    }

    fun write(profile: String, saved: Saved) {
        val file = file(profile) ?: return
        fun clean(s: String?) = s.orEmpty().replace('\t', ' ').replace('\n', ' ')
        runCatching {
            file.writeText((listOf("${clean(saved.stamp)}\t${saved.fetchedAt}") + saved.titles.map {
                listOf(it.imdb, it.type, clean(it.name), clean(it.poster), clean(it.year)).joinToString("\t")
            }).joinToString("\n"))
        }
    }

    fun forget(profile: String) { file(profile)?.delete(); lists.value = lists.value - profile }

    /** Publishes the saved list, then asks Simkl if it is due. Off the main thread. */
    suspend fun refresh(profile: String, accounts: SimklAccounts) = withContext(Dispatchers.IO) {
        val token = accounts.token(profile)
        if (token == null) { lists.value = lists.value - profile; return@withContext }
        val saved = read(profile)
        if (saved != null) lists.value = lists.value + (profile to saved.titles)
        if (saved != null && now() - saved.fetchedAt < refreshMs) return@withContext
        val api = accounts.api() ?: return@withContext
        val stamp = when (val a = api.activities(token)) {
            is Answer.Ok -> a.value
            Answer.SignedOut -> { accounts.signedOut(profile); forget(profile); return@withContext }
            else -> return@withContext
        }
        if (saved != null && stamp != null && stamp == saved.stamp) { write(profile, saved.copy(fetchedAt = now())); return@withContext }
        when (val a = api.planToWatch(token)) {
            is Answer.Ok -> { write(profile, Saved(stamp, now(), a.value)); lists.value = lists.value + (profile to a.value) }
            Answer.SignedOut -> { accounts.signedOut(profile); forget(profile) }
            else -> Unit
        }
    }

    /** The process-lifetime loop from `onStart`: the profile watching now, on a change of profile or connection, and every [refreshMs]. */
    fun start(env: FeatureStartEnv, accounts: SimklAccounts) {
        env.scope.launch {
            combine(env.profileIds(), accounts.changes) { p, _ -> p }.collectLatest { profile ->
                while (true) {
                    runCatching { refresh(profile, accounts) }.onFailure { if (it is CancellationException) throw it }
                    delay(refreshMs)
                }
            }
        }
    }
}

internal object SimklWatchlistRuntime {
    private val current = MutableStateFlow(SimklWatchlistCache(null))
    /**
     * The cache now, and each one after it. Home's row follows this rather than [cache] as it was when the row was made:
     * the browse model (and so the row) is made before the feature modules start, which is when [SimklSync] sets the cache.
     */
    val caches: StateFlow<SimklWatchlistCache> = current.asStateFlow()
    var cache: SimklWatchlistCache
        get() = current.value
        set(value) { current.value = value }
}

internal const val SimklRowKey = "simkl-watchlist"
internal const val SimklRowName = "From your Simkl watchlist"

/** Home: "From your Simkl watchlist" as the second row, while the profile is connected and its list has titles. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal object SimklWatchlistRow : HomeRowsTransform {
    override fun create(env: ContentFilterEnv): LiveHomeRows = object : LiveHomeRows {
        private val titles = MutableStateFlow<List<MediaItem>>(emptyList())
        override val active = MutableStateFlow(false)
        override val changes: Flow<Unit> = titles.map { }
        init {
            env.scope.launch {
                combine(env.profileIds(), SimklWatchlistRuntime.caches.flatMapLatest { it.lists }) { p, lists -> lists[p].orEmpty() }.collect { list ->
                    titles.value = rowItems(list)
                    active.value = titles.value.isNotEmpty()
                }
            }
        }
        override fun apply(rows: List<CatalogRow>): List<CatalogRow> = insertRow(rows, titles.value)
    }

    fun rowItems(list: List<SimklTitle>): List<MediaItem> = list.distinctBy { it.imdb }.map {
        MediaItem(it.imdb, it.type, it.name, it.poster, payload = JsonObject(emptyMap()))
    }

    fun insertRow(rows: List<CatalogRow>, items: List<MediaItem>): List<CatalogRow> {
        if (items.isEmpty()) return rows
        val type = if (items.count { it.type == "series" } > items.size / 2) "series" else "movie"
        val mine = FeatureRows.row(SimklRowKey, SimklRowName, type, items)
        val at = minOf(1, rows.size)
        return rows.take(at) + mine + rows.drop(at)
    }
}
