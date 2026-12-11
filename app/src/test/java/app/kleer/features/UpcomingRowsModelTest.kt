package app.kleer.features

import app.kleer.browse.BrowseViewModel
import app.kleer.core.CatalogRow
import app.kleer.core.CoreSnapshot
import app.kleer.core.LibraryEntry
import app.kleer.ui.TvShellDriver
import java.nio.file.Files
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The "New episodes" row through the browse model: from the cache, per profile, gone once watched, on the Home rows page. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpcomingRowsModelTest {
    private val dir = Files.createTempDirectory("upcoming").toFile()
    private val store = UpcomingStore(dir)
    private val scopes = mutableListOf<CoroutineScope>()
    private val zone: ZoneId = ZoneId.of("Europe/London")
    private val now = ZonedDateTime.of(2026, 12, 10, 12, 0, 0, 0, zone).toInstant().toEpochMilli()

    @Before fun install() { UpcomingStore.installed.value = store }
    @After fun tearDown() {
        scopes.forEach { it.cancel() }; UpcomingStore.installed.value = null; UpcomingEpisodes.state.value = null; dir.deleteRecursively()
    }

    private fun row(id: String) = CatalogRow("$id-key", "addon", "movie", id, id, listOf(HistoryPicks.title(id, "movie", "T $id", "https://p/$id.jpg")), false)
    private val home = listOf(row("a"), row("b"))

    private fun schedule(id: String, name: String, released: String, checkedAt: Long = now) =
        SeriesSchedule(id, name, "https://p/$id.jpg", checkedAt, false, listOf(ScheduledEpisode(2, 5, "Ep", released)))

    private fun watching(id: String, videoId: String) = LibraryEntry(id, "series", "N", null, false, false, videoId, 1, 0, now - 1000)

    private inner class Harness(profile: MutableStateFlow<String>, val library: MutableStateFlow<List<LibraryEntry>>,
        source: SeriesMetaSource? = null, arranged: Boolean = false, zone: () -> ZoneId = { this@UpcomingRowsModelTest.zone }) {
        // The main looper, as in the app (a browse model's scope): with Unconfined the rows' collectors resume on the
        // background thread their flowOn used and race the main thread over Home's rows.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scopes += it }
        val env = ContentFilterEnv(TvShellDriver.standInCore(), scope, null)
        val upcoming = UpcomingRowsTransform(source = { source }, clock = { now }, zone = zone, settleMs = 0, homeWaitMs = 0,
            profiles = { profile }, libraries = { library })
        val live = (listOf<HomeRowsTransform>(upcoming) + if (arranged) listOf(HomeRowsArrangement) else emptyList()).map { it.create(env) }
        val snapshots = MutableStateFlow(CoreSnapshot())
        val model = BrowseViewModel(snapshots, { }, scope, contentFilters = BrowseFilters(emptyList(), live))
        val rows get() = model.state.value.catalogRows
        init {
            val deadline = System.currentTimeMillis() + 5_000
            while (!env.settings.loaded.value && System.currentTimeMillis() < deadline) { org.robolectric.shadows.ShadowLooper.idleMainLooper(50, java.util.concurrent.TimeUnit.MILLISECONDS); Thread.sleep(5) }
            model.openHome(); snapshots.value = CoreSnapshot(catalogRows = home) }
        fun names() = rows.map { it.name }
        fun await(what: String, check: () -> Boolean) {
            val deadline = System.currentTimeMillis() + 5_000
            while (!check() && System.currentTimeMillis() < deadline) { org.robolectric.shadows.ShadowLooper.idleMainLooper(50, java.util.concurrent.TimeUnit.MILLISECONDS); Thread.sleep(20) }
            assertTrue(what + ": " + names(), check())
        }
    }

    @Test fun theRowGoesFirstFromTheCacheWithItsBadgeAndLeavesOnceWatched() {
        store.write("p1", ScheduleCache(mapOf("tt0000001" to schedule("tt0000001", "Severance", "2026-12-09T05:00:00.000Z"))))
        val library = MutableStateFlow(listOf(watching("tt0000001", "tt0000001:2:5")))
        val h = Harness(MutableStateFlow("p1"), library)
        h.await("the row shows first") { h.names() == listOf("New episodes", "a", "b") }
        val mine = h.rows[0]
        assertEquals("kleer-feature:" + UpcomingRowsTransform.KEY, mine.key)
        assertEquals(listOf("tt0000001"), mine.items.map { it.id })
        assertNotNull(FeatureRows.seeAll(mine))
        assertFalse(FeatureRows.feedsHero(mine))
        assertEquals("New S2 E5", HomeCardBadges.of(mine.key, "tt0000001"))
        assertSame(home[0], h.rows[1])
        // Watched: the core moved on to the next episode.
        library.value = listOf(watching("tt0000001", "tt0000001:2:6"))
        h.await("the row goes") { h.names() == listOf("a", "b") }
        assertNull(HomeCardBadges.of(mine.key, "tt0000001"))
    }

    @Test fun theNewEpisodesAreWorkedOutOffTheMainThread() {
        store.write("p1", ScheduleCache(mapOf("tt0000001" to schedule("tt0000001", "Severance", "2026-12-09"))))
        val main = android.os.Looper.getMainLooper().thread
        val onMain = java.util.concurrent.atomic.AtomicInteger()
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val library = MutableStateFlow(listOf(watching("tt0000001", "tt0000001:2:5")))
        val h = Harness(MutableStateFlow("p1"), library, zone = { calls.incrementAndGet(); if (Thread.currentThread() == main) onMain.incrementAndGet(); zone })
        h.await("the row shows") { h.names() == listOf("New episodes", "a", "b") }
        // Playback moves the library on, many times.
        repeat(5) { i -> library.value = listOf(watching("tt0000001", "tt0000001:2:5").copy(positionMs = i + 1L)) }
        h.await("the row goes once watched") { library.value = listOf(watching("tt0000001", "tt0000001:2:6")); h.names() == listOf("a", "b") }
        assertTrue(calls.get() > 0)
        assertEquals("work done on the main thread", 0, onMain.get())
    }

    @Test fun aProfileSwitchShowsTheOtherPersonsScheduleOrNone() {
        store.write("p1", ScheduleCache(mapOf("tt0000001" to schedule("tt0000001", "Severance", "2026-12-09"))))
        store.write("p2", ScheduleCache(mapOf("tt0000002" to schedule("tt0000002", "Bluey", "2026-12-10"))))
        val library = MutableStateFlow(listOf(watching("tt0000001", "tt0000001:2:5"), watching("tt0000002", "tt0000002:2:5")))
        val profile = MutableStateFlow("p1")
        val h = Harness(profile, library)
        h.await("p1's row") { h.rows.firstOrNull()?.items?.map { it.id } == listOf("tt0000001") }
        assertTrue(UpcomingEpisodes.hasUnwatchedRelease("tt0000001")); assertFalse(UpcomingEpisodes.hasUnwatchedRelease("tt0000002"))
        profile.value = "p2"
        h.await("p2's row") { h.rows.firstOrNull()?.items?.map { it.id } == listOf("tt0000002") }
        assertFalse(UpcomingEpisodes.hasUnwatchedRelease("tt0000001"))
        profile.value = "p3"
        h.await("no row") { h.names() == listOf("a", "b") }
        assertFalse(UpcomingEpisodes.hasUnwatchedRelease("tt0000002"))
    }

    @Test fun theRefreshReadsDueSeriesWithinItsBudgetAndSavesThem() {
        val metas = mutableListOf<String>()
        val source = SeriesMetaSource { id -> metas += id
            buildJsonObject { put("id", id); put("name", "Show $id"); put("videos", buildJsonArray { add(buildJsonObject {
                put("season", 1); put("episode", 1); put("released", "2026-12-08T05:00:00.000Z") }) }) } }
        val library = MutableStateFlow((1..14).map { LibraryEntry("tt00000%02d".format(it), "series", "N", null, true, false, null, 0, 0, now - it * 1000L) })
        val h = Harness(MutableStateFlow("p1"), library, source)
        h.await("the saved schedule") { store.read("p1")?.series?.size == 10 }
        assertEquals((1..10).map { "tt00000%02d".format(it) }, metas)
        h.await("the row from the new schedule") { h.rows.firstOrNull()?.items?.size == 10 }
    }

    @Test fun theHomeRowsPageListsAndHidesTheRow() {
        store.write("p1", ScheduleCache(mapOf("tt0000001" to schedule("tt0000001", "Severance", "2026-12-09"))))
        val h = Harness(MutableStateFlow("p1"), MutableStateFlow(listOf(watching("tt0000001", "tt0000001:2:5"))), arranged = true)
        h.await("the row") { h.names().firstOrNull() == "New episodes" }
        assertEquals("Your series", HomeRowLabels.source("kleer-feature:" + UpcomingRowsTransform.KEY))
        val id = HomeRowLayout.idOf(h.rows[0])
        h.env.settings.set(homeRowsKey(h.env.profileId()), HomeRowLayout.encode(listOf(HomeRowChoice(id, true))))
        h.await("hidden by the page") { "New episodes" !in h.names() }
    }
}

