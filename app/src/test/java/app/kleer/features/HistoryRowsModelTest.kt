package app.kleer.features

import app.kleer.browse.BrowseViewModel
import app.kleer.core.CatalogRow
import app.kleer.core.CoreSnapshot
import app.kleer.core.MediaItem
import app.kleer.ui.TvShellDriver
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** History rows through the browse model: from the cache, per profile, obeying the Home rows page, never moving Home. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HistoryRowsModelTest {
    private val dir = Files.createTempDirectory("history-rows").toFile()
    private val store = HistoryRowsStore(dir)
    private val scopes = mutableListOf<CoroutineScope>()

    @Before fun install() { HistoryRowsStore.installed.value = store }
    @After fun tearDown() { scopes.forEach { it.cancel() }; HistoryRowsStore.installed.value = null; dir.deleteRecursively() }

    private fun row(id: String) = CatalogRow("$id-key", "addon", "movie", id, id, listOf(item(id)), false)
    private fun item(id: String, type: String = "movie") = HistoryPicks.title(id, type, "T $id", "https://p/$id.jpg")
    private val home = listOf(row("a"), row("b"), row("c"))
    private fun cached(name: String, prefix: String) = HistoryCache(System.currentTimeMillis(), "unchanged",
        listOf(HistoryRow(HistoryPicks.Keys[0], name, "", (1..10).map { item("$prefix$it") })))

    /** Builds a different row each time, and counts builds. */
    private class Source(val offline: Boolean = false) : PickSource {
        @Volatile var described = 0
        override fun knows(id: String) = true
        override suspend fun describe(type: String, id: String): MediaItem? { described++
            if (offline) return null
            return MediaItem(id, type, "Seed $id", "https://p", payload = kotlinx.serialization.json.buildJsonObject {
                put("id", kotlinx.serialization.json.JsonPrimitive(id)); put("genres", kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("Drama")) }) }) }
        override suspend fun popular(type: String, genre: String) = if (offline) emptyList() else (1..12).map { i ->
            MediaItem("new-$type-$i", type, "New $i", "https://p/$i", payload = kotlinx.serialization.json.buildJsonObject {
                put("genres", kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("Drama")) }) }) }
    }

    private inner class Harness(profile: MutableStateFlow<String>, val source: Source = Source(), arranged: Boolean = false) {
        // The main looper, as in the app (a browse model's scope): with Unconfined the rows' collectors resume on whatever
        // background thread finished their work and race the main thread over Home's rows.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scopes += it }
        val core = TvShellDriver.standInCore()
        val env = ContentFilterEnv(core, scope, null)
        val history = HistoryRowsTransform(source = { source }, settleMs = 0, homeWaitMs = 0, profiles = { profile })
        val live = (listOf<HomeRowsTransform>(history) + if (arranged) listOf(HomeRowsArrangement) else emptyList()).map { it.create(env) }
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

    @Test fun cachedRowsGoInAfterTheFirstRowAndNeverFeedTheBillboard() {
        store.write("p1", cached("Because you watched Dune", "x"))
        val h = Harness(MutableStateFlow("p1"))
        h.await("the cached row shows") { h.names() == listOf("a", "Because you watched Dune", "b", "c") }
        assertFalse(FeatureRows.feedsHero(h.rows[1]))
        assertNull(FeatureRows.seeAll(h.rows[1]))
        // Pass-through rows keep their instances.
        assertSame(home[0], h.rows[0])
    }

    @Test fun aProfileSwitchShowsTheOtherPersonsRowsOrNoneAtOnce() {
        store.write("p1", cached("Because you watched Dune", "x"))
        store.write("p2", cached("Because you watched Bluey", "y"))
        val profile = MutableStateFlow("p1")
        val h = Harness(profile)
        h.await("p1's row") { "Because you watched Dune" in h.names() }
        profile.value = "p2"
        h.await("p2's row") { "Because you watched Bluey" in h.names() }
        assertFalse("Because you watched Dune" in h.names())
        profile.value = "p3"
        h.await("no rows for a profile without history") { h.names() == listOf("a", "b", "c") }
        profile.value = app.kleer.settings.GuestProfileId
        h.await("no rows for a guest") { h.names() == listOf("a", "b", "c") }
    }

    @Test fun rowsBuiltWhileHomeShowsWaitForTheNextVisitSoNothingMoves() {
        store.write("p1", cached("Because you watched Dune", "x").copy(builtAt = 0))   // stale: rebuilt in the background
        val h = Harness(MutableStateFlow("p1"))
        h.await("the cached row shows") { "Because you watched Dune" in h.names() }
        val shown = h.rows
        val deadline = System.currentTimeMillis() + 5_000
        while (store.read("p1")?.builtAt == 0L && System.currentTimeMillis() < deadline) { org.robolectric.shadows.ShadowLooper.idleMainLooper(50, java.util.concurrent.TimeUnit.MILLISECONDS); Thread.sleep(20) }
        val rebuilt = store.read("p1")!!
        assertNotEquals(0L, rebuilt.builtAt)
        assertTrue(rebuilt.rows.isNotEmpty())
        Thread.sleep(200); org.robolectric.shadows.ShadowLooper.idleMainLooper(50, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertEquals("Home is unchanged while it shows", shown.map { it.name }, h.names())
        // The next visit (a new browse model, as after the app restarts) shows the new rows from the cache.
        val next = Harness(MutableStateFlow("p1"))
        next.await("the rebuilt rows show") { next.names().any { it.startsWith("Because you watched Seed") } }
        // A fresh cache is not rebuilt again.
        repeat(15) { org.robolectric.shadows.ShadowLooper.idleMainLooper(50, java.util.concurrent.TimeUnit.MILLISECONDS); Thread.sleep(20) }
        assertEquals(0, next.source.described)
    }

    @Test fun offlineTheSavedRowsStayAndAreTriedAgainNextStart() {
        store.write("p1", cached("Because you watched Dune", "x").copy(builtAt = 0))   // stale: rebuilt in the background
        val h = Harness(MutableStateFlow("p1"), Source(offline = true))
        h.await("the cached row shows") { "Because you watched Dune" in h.names() }
        val deadline = System.currentTimeMillis() + 5_000
        while (h.source.described == 0 && System.currentTimeMillis() < deadline) { org.robolectric.shadows.ShadowLooper.idleMainLooper(50, java.util.concurrent.TimeUnit.MILLISECONDS); Thread.sleep(20) }
        assertTrue("the rebuild was tried", h.source.described > 0)
        Thread.sleep(500)
        val kept = store.read("p1")!!
        assertEquals("nothing answered: the old cache is not replaced", 0L, kept.builtAt)
        assertEquals(listOf("Because you watched Dune"), kept.rows.map { it.name })
        // Back online at the next start: rebuilt then.
        val next = Harness(MutableStateFlow("p1"))
        next.await("the rebuilt cache") { store.read("p1")?.builtAt != 0L }
        assertTrue(store.read("p1")!!.rows.isNotEmpty())
    }

    @Test fun theHomeRowsPageOrdersAndHidesHistoryRows() {
        store.write("p1", cached("Because you watched Dune", "x"))
        val h = Harness(MutableStateFlow("p1"), arranged = true)
        h.await("the cached row shows") { "Because you watched Dune" in h.names() }
        val historyId = HomeRowLayout.idOf(h.rows[1])
        assertEquals(HistoryPicks.SOURCE, HomeRowLabels.source(h.rows[1].key))
        val key = homeRowsKey(h.env.profileId())
        h.env.settings.set(key, HomeRowLayout.encode(listOf(HomeRowChoice(historyId, false), HomeRowChoice(HomeRowLayout.idOf(home[0]), false))))
        h.await("moved to the top") { h.names().first() == "Because you watched Dune" }
        h.env.settings.set(key, HomeRowLayout.encode(listOf(HomeRowChoice(historyId, true))))
        h.await("hidden") { h.names() == listOf("a", "b", "c") }
    }

    @Test fun onACustomisedProfileTheHomeRowsPageListsTheHistoryRow() {
        store.write("p1", cached("Because you watched Dune", "x"))
        val h = Harness(MutableStateFlow("p1"), arranged = true)
        // The profile was customised before (one addon row hidden).
        h.env.settings.set(homeRowsKey(h.env.profileId()), HomeRowLayout.encode(listOf(HomeRowChoice(HomeRowLayout.idOf(home[2]), true))))
        h.await("the cached row shows") { h.names() == listOf("a", "Because you watched Dune", "b") }
        HomeRowsSession.offered.value = null
        HomeRowsSession.watching.value = 1
        try {
            h.await("the page is given the history row") { HomeRowsSession.offered.value?.any { it.name == "Because you watched Dune" } == true }
        } finally { HomeRowsSession.watching.value = 0; HomeRowsSession.offered.value = null }
    }

    @Test fun aHistoryRowNeverHoldsATitleTwiceAndItsKeysAreUniqueAndPrefixed() {
        val twice = (1..10).map { item("x$it") } + item("x1") + item("x2")
        store.write("p1", HistoryCache(System.currentTimeMillis(), "unchanged", listOf(
            HistoryRow(HistoryPicks.Keys[0], "Because you watched Dune", "", twice),
            HistoryRow(HistoryPicks.Keys[0], "Because you watched Dune again", "", (1..10).map { item("y$it") }))))
        val h = Harness(MutableStateFlow("p1"))
        h.await("the cached row shows") { "Because you watched Dune" in h.names() }
        val mine = h.rows.filter { FeatureRows.isFeatureRow(it) }
        assertEquals(1, mine.size)
        assertEquals(mine[0].items.size, mine[0].items.distinctBy { it.type + it.id }.size)
        assertEquals(h.rows.size, h.rows.distinctBy { it.key }.size)
        assertTrue(mine.all { it.key.startsWith(FeatureRows.AddonKey + ":history-") })
    }
}
