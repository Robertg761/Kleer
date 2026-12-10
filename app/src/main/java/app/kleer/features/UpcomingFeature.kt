package app.kleer.features

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.kleer.core.CatalogRow
import app.kleer.core.LibraryEntry
import app.kleer.core.MediaItem
import app.kleer.ui.CinemaArtwork
import app.kleer.ui.CinemaListRow
import app.kleer.ui.CinemaStyle
import app.kleer.ui.CinemaText
import app.kleer.ui.rememberFocusOnAppear
import app.kleer.ui.restorationFocus
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Small labels a Home feature puts on its own row's cards (a badge on the poster). Read by Home's poster rows. */
object HomeCardBadges {
    @Volatile private var badges: Map<String, Map<String, String>> = emptyMap()
    /** [rowKey] is the whole `CatalogRow.key`. */
    fun of(rowKey: String, mediaId: String): String? = badges[rowKey]?.get(mediaId)
    internal fun set(rowKey: String, byId: Map<String, String>) {
        badges = if (byId.isEmpty()) badges - rowKey else badges + (rowKey to byId)
    }
}

/** Each profile's schedule cache, one small file per profile in the app's private files. */
internal class UpcomingStore(private val dir: File) {
    private fun file(profile: String) = File(dir, MessageDigest.getInstance("SHA-256").digest(profile.toByteArray())
        .take(12).joinToString("") { "%02x".format(it) } + ".json")
    fun read(profile: String): ScheduleCache? = runCatching { file(profile).takeIf { it.isFile }?.readText()?.let(ScheduleCache::decode) }.getOrNull()
    fun write(profile: String, cache: ScheduleCache) {
        runCatching {
            dir.mkdirs()
            val target = file(profile); val temp = File(dir, target.name + ".tmp")
            temp.writeText(cache.encode()); if (!temp.renameTo(target)) { target.delete(); temp.renameTo(target) }
        }
    }

    companion object {
        val installed = MutableStateFlow<UpcomingStore?>(null)
    }
}

/** Where a series' episodes come from: its metadata (`meta` object), or null when it could not be read. */
internal fun interface SeriesMetaSource { suspend fun meta(id: String): JsonObject? }

/** Cinemeta's `meta/series/<id>.json`, like the history rows' source: 5 s connect, 6 s read, 3 MB cap, no retries. */
internal class CinemetaSeriesSource(private val base: String = CinemetaPickSource.BASE) : SeriesMetaSource {
    override suspend fun meta(id: String): JsonObject? = withContext(Dispatchers.IO) {
        runCatching {
            val connection = URL("$base/meta/series/$id.json").openConnection() as HttpURLConnection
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
                (Json.parseToJsonElement(text) as? JsonObject)?.get("meta") as? JsonObject
            } finally { connection.disconnect() }
        }.getOrNull()
    }

    companion object {
        fun ifInstalled(core: app.kleer.core.CoreFacade): SeriesMetaSource? =
            if (core.state.value.addons.any { it.manifestId == "com.linvo.cinemeta" && it.enabled }) CinemetaSeriesSource() else null
    }
}

/**
 * The "New episodes" row and the schedule refresh. Home never waits: the row comes from the profile's cache file read
 * off the main thread. After Home has loaded, up to 10 followed series whose check is older than 12 hours (a week for
 * an ended series) are read one by one, each within 8 s, the run within 60 s; a failure keeps the old entry and waits
 * for the next start. The row's entries leave as soon as the episode is watched or 14 days have passed.
 */
internal class UpcomingRowsTransform(
    private val source: (ContentFilterEnv) -> SeriesMetaSource? = { CinemetaSeriesSource.ifInstalled(it.core) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val settleMs: Long = 8_000,
    private val homeWaitMs: Long = 30_000,
    private val profiles: ((ContentFilterEnv) -> Flow<String>)? = null,
    /** Tests only: the profile's library (the app's is the core's). */
    private val libraries: ((ContentFilterEnv) -> Flow<List<LibraryEntry>>)? = null,
) : HomeRowsTransform {
    override fun create(env: ContentFilterEnv): LiveHomeRows = Live(env)

    private inner class Live(private val env: ContentFilterEnv) : LiveHomeRows {
        private val cache = MutableStateFlow<ScheduleCache?>(null)
        private val row = MutableStateFlow<CatalogRow?>(null)
        override val active = MutableStateFlow(false)
        override val changes: Flow<Unit> = row.map { }
        private val library = MutableStateFlow<List<LibraryEntry>>(emptyList())

        init {
            HomeRowLabels.register(KEY, SOURCE, "New episodes")
            // The core's state changes several times a second (during playback too): comparing libraries and working out
            // the new episodes happen off the main thread; only the finished row is handed back.
            env.scope.launch {
                (libraries?.invoke(env) ?: env.core.state.map { it.library }).distinctUntilChanged().flowOn(Dispatchers.Default)
                    .collect { library.value = it }
            }
            env.scope.launch {
                (profiles?.invoke(env) ?: env.profileIds()).collectLatest { profile ->
                    // The previous person's schedule goes at once.
                    cache.value = null; UpcomingEpisodes.state.value = null
                    if (profile == app.kleer.settings.GuestProfileId) return@collectLatest
                    val store = UpcomingStore.installed.filterNotNull().first()
                    val cached = withContext(Dispatchers.IO) { store.read(profile) } ?: ScheduleCache.Empty
                    publish(profile, cached)
                    refreshLater(profile, store, cached)
                }
            }
            env.scope.launch {
                combine(cache, library) { c, library ->
                    c?.let { UpcomingSchedule.newEpisodes(it, library, clock(), zone()) }.orEmpty()
                }.distinctUntilChanged().flowOn(Dispatchers.Default).collect { fresh ->
                    // Short enough for a TV card's badge; the day it aired is on the Upcoming page.
                    HomeCardBadges.set(FeatureRows.AddonKey + ":" + KEY, fresh.associate { it.seriesId to "New ${it.episode.label}" })
                    row.value = fresh.takeIf { it.isNotEmpty() }?.let { list ->
                        FeatureRows.row(KEY, "New episodes", "", list.map { n ->
                            MediaItem(n.seriesId, "series", n.name, n.poster, payload = JsonObject(mapOf("name" to JsonPrimitive(n.name))))
                        }, seeAllPane = UpcomingPage.id)
                    }
                    active.value = row.value != null
                }
            }
        }

        private fun publish(profile: String, value: ScheduleCache) {
            cache.value = value
            UpcomingEpisodes.state.value = UpcomingEpisodes.Snapshot(profile, value, { library.value }, clock, zone)
        }

        private suspend fun refreshLater(profile: String, store: UpcomingStore, cached: ScheduleCache) {
            withTimeoutOrNull(homeWaitMs) { env.core.state.first { s -> s.catalogRows.isNotEmpty() && s.catalogRows.none { it.loading } } }
            delay(settleMs)
            val now = clock()
            val followed = UpcomingSchedule.followed(library.value, now)
            val due = UpcomingSchedule.due(followed, cached, now)
            if (due.isEmpty()) return
            val meta = source(env) ?: return
            var next = cached.series.filterKeys { id -> followed.any { it.id == id } }
            withTimeoutOrNull(60_000) {
                for (entry in due) {
                    val json = withTimeoutOrNull(8_000) { meta.meta(entry.id) } ?: continue
                    val built = withContext(Dispatchers.Default) { UpcomingSchedule.build(json, now, zone()) } ?: continue
                    next = next + (entry.id to built)
                }
            }
            val updated = ScheduleCache(next)
            withContext(Dispatchers.IO) { store.write(profile, updated) }
            publish(profile, updated)
        }

        override fun apply(rows: List<CatalogRow>): List<CatalogRow> {
            val mine = row.value ?: return rows
            if (rows.any { it.key == mine.key }) return rows
            // Just under Continue watching: the first of Home's rows.
            return listOf(mine) + rows
        }
    }

    companion object {
        const val KEY = "upcoming-new-episodes"
        const val SOURCE = "Your series"
    }
}

/** The app's "New episodes" row. */
internal val UpcomingRows: HomeRowsTransform = UpcomingRowsTransform()

/** "Upcoming": what airs next for the followed series, by day, and what aired in the last week. */
internal object UpcomingPage : FeaturePane {
    override val id = "upcoming"

    @Composable override fun Content(env: FeaturePaneEnv) {
        val snapshot by UpcomingEpisodes.state.collectAsState()
        val library = env.state.library
        val now = remember { System.currentTimeMillis() }
        val zone = remember { ZoneId.systemDefault() }
        val entries = remember(snapshot, library) {
            snapshot?.let { UpcomingSchedule.calendar(it.cache, it.library(), it.clock(), it.zone()) }.orEmpty()
        }
        val today = Instant.ofEpochMilli(snapshot?.clock?.invoke() ?: now).atZone(snapshot?.zone?.invoke() ?: zone).toLocalDate()
        var focus by rememberSaveable { mutableStateOf("") }
        val locale = Locale.getDefault()
        FeaturePaneScaffold("Upcoming episodes", env) {
            if (entries.isEmpty()) item(key = "empty") {
                CinemaText("Series you save or watch will show their next episodes here.", style = CinemaStyle.BodyM)
            }
            val recent = entries.filter { it.day < today }
            val ahead = entries.filter { it.day >= today }
            val firstKey = (ahead + recent).firstOrNull()?.let { "ep:" + it.seriesId + ":" + it.episode.season + ":" + it.episode.episode }
            fun section(list: List<CalendarEntry>, title: String?) {
                if (list.isEmpty()) return
                if (title != null) item(key = "section:$title") { CinemaText(title, style = CinemaStyle.TitleS) }
                list.groupBy { it.day }.forEach { (day, onDay) ->
                    item(key = "day:$day") { CinemaText(UpcomingSchedule.heading(day, today, locale), style = CinemaStyle.Caption, muted = true) }
                    items(onDay, key = { "ep:" + it.seriesId + ":" + it.episode.season + ":" + it.episode.episode }) { e ->
                        val key = "ep:" + e.seriesId + ":" + e.episode.season + ":" + e.episode.episode
                        val isFirst = key == firstKey
                        CinemaListRow(e.name, restorationFocus(key, { focus }) { focus = it }
                            .then(if (isFirst && env.television) rememberFocusOnAppear(focus.isEmpty()) else Modifier),
                            supporting = e.episode.label + (if (e.episode.title.isNotBlank()) " · " + e.episode.title else ""),
                            leading = { CinemaArtwork(e.poster, e.name, Modifier.size(width = 40.dp, height = 60.dp), showName = false) },
                            onClick = { env.openTitle("series", e.seriesId) })
                    }
                }
            }
            section(ahead, if (recent.isNotEmpty()) "Coming up" else null)
            section(recent, "Recently aired")
        }
    }
}
