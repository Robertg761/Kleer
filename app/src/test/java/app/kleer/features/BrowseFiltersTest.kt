package app.kleer.features

import app.kleer.browse.BrowseViewModel
import app.kleer.browse.similarTitles
import app.kleer.core.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

/** A module's browse filter at the projection: the lists Home, catalog pages, Search and More like this are drawn from. */
class BrowseFiltersTest {
    private fun title(id: String) = MediaItem(id, "movie", "Title $id", payload = buildJsonObject {
        put("id", id); put("links", buildJsonArray { add(buildJsonObject { put("name", "Drama"); put("category", "Genres") }) })
    })
    private val a = title("a"); private val b = title("b"); private val c = title("c")
    private val home = listOf(CatalogRow("top", "addon", "movie", "top", "Popular", listOf(a, b, c), false),
        CatalogRow("new", "addon", "movie", "new", "New", listOf(c), false))

    /** Hides the titles whose ids are in [hidden], while [active]. */
    private class HideIds(override val appliesToSearch: Boolean = true) : ContentFilter, LiveContentFilter {
        override fun create(env: ContentFilterEnv) = this
        override val active = MutableStateFlow(true)
        val changed = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        override val changes: Flow<Unit> = changed
        var hidden = setOf("b")
        var asked = 0
        override fun hides(item: MediaItem): Boolean { asked++; return item.id in hidden }
    }

    private class Harness(filters: List<LiveContentFilter>) {
        constructor(filter: LiveContentFilter?) : this(listOfNotNull(filter))
        val source = MutableStateFlow(CoreSnapshot())
        val model = BrowseViewModel(source, { }, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            contentFilters = if (filters.isEmpty()) BrowseFilters.None else BrowseFilters(filters))
        val state get() = model.state.value
    }

    private fun ids(rows: List<CatalogRow>) = rows.map { row -> row.items.map { it.id } }

    @Test fun aFilterHidesATitleFromHomeSearchAndMoreLikeThisAndTurningItOffBringsItBack() {
        val filter = HideIds()
        val h = Harness(filter)
        h.model.openHome()
        h.source.value = CoreSnapshot(catalogRows = home)
        assertEquals(listOf(listOf("a", "c"), listOf("c")), ids(h.state.catalogRows))
        // The row that lost nothing is the core's own row.
        assertSame(home[1], h.state.catalogRows[1])
        assertEquals(listOf("c"), similarTitles(a, h.state.catalogRows).map { it.id })

        h.model.search("query")
        h.source.value = CoreSnapshot(catalogRows = home, searchQuery = "query",
            searchRows = listOf(CatalogRow("s", "addon", "movie", "search", "Results", listOf(b, a), false)))
        assertEquals(listOf(listOf("a")), ids(h.state.searchRows))

        filter.active.value = false
        assertSame(home, h.state.catalogRows)
        assertEquals(listOf(listOf("b", "a")), ids(h.state.searchRows))
        assertEquals(listOf("b", "c"), similarTitles(a, h.state.catalogRows).map { it.id })

        // Active again, and its answer changes (a title marked watched): the lists follow without a new snapshot.
        filter.active.value = true
        filter.hidden = setOf("a")
        filter.changed.tryEmit(Unit)
        assertEquals(listOf(listOf("b", "c"), listOf("c")), ids(h.state.catalogRows))
        assertEquals(listOf(listOf("b")), ids(h.state.searchRows))
    }

    /** Search's trending suggestions as the Search screen draws them. */
    private fun trending(h: Harness) = h.state.searchTrendingRows ?: h.state.catalogRows

    @Test fun aFilterThatStaysOutOfSearchLeavesSearchResultsAndTrendingUntouched() {
        val filter = HideIds(appliesToSearch = false)
        val h = Harness(filter)
        h.model.openHome()
        h.source.value = CoreSnapshot(catalogRows = home)
        // Home is still filtered; trending is Home's rows as the core gave them.
        assertEquals(listOf(listOf("a", "c"), listOf("c")), ids(h.state.catalogRows))
        assertEquals(listOf(listOf("a", "b", "c"), listOf("c")), ids(trending(h)))

        h.model.search("query")
        val results = listOf(CatalogRow("s", "addon", "movie", "search", "Results", listOf(b, a), false))
        h.source.value = CoreSnapshot(catalogRows = home, searchQuery = "query", searchRows = results)
        assertSame(results, h.state.searchRows)

        // A change of its answers still leaves Search alone.
        filter.hidden = setOf("a", "b")
        filter.changed.tryEmit(Unit)
        assertSame(results, h.state.searchRows)
        assertEquals(listOf(listOf("a", "b", "c"), listOf("c")), ids(trending(h)))
        assertEquals(listOf(listOf("c"), listOf("c")), ids(h.state.catalogRows))
    }

    @Test fun aFilterThatAppliesToSearchStillFiltersItBesideOneThatStaysOut() {
        val stays = HideIds(appliesToSearch = false).apply { hidden = setOf("a") }
        val covers = HideIds().apply { hidden = setOf("b") }
        val h = Harness(listOf(stays, covers))
        h.model.openHome()
        h.source.value = CoreSnapshot(catalogRows = home)
        assertEquals(listOf(listOf("c"), listOf("c")), ids(h.state.catalogRows))
        assertEquals(listOf(listOf("a", "c"), listOf("c")), ids(trending(h)))

        h.model.search("query")
        h.source.value = CoreSnapshot(catalogRows = home, searchQuery = "query",
            searchRows = listOf(CatalogRow("s", "addon", "movie", "search", "Results", listOf(b, a, c), false)))
        assertEquals(listOf(listOf("a", "c")), ids(h.state.searchRows))

        // With only the default filter, trending is Home's own (filtered) rows: no second list is kept.
        stays.active.value = false
        assertNull(h.state.searchTrendingRows)
    }

    @Test fun onHomeARowWhoseTitlesAreAllHiddenIsLeftOut() {
        val filter = HideIds().apply { hidden = setOf("c") }
        val h = Harness(filter)
        h.model.openHome()
        h.source.value = CoreSnapshot(catalogRows = home)
        assertEquals(listOf("top"), h.state.catalogRows.map { it.key })
        // A row still loading, or one that failed, stays as it is.
        val loading = CatalogRow("new", "addon", "movie", "new", "New", listOf(c), true)
        h.source.value = CoreSnapshot(catalogRows = listOf(home[0], loading))
        assertEquals(listOf("top", "new"), h.state.catalogRows.map { it.key })
        assertTrue(h.state.catalogRows[1].items.isEmpty())
    }

    @Test fun onACatalogPageAnEmptiedRowStays() {
        val h = Harness(HideIds().apply { hidden = setOf("a", "b", "c") })
        val addon = AddonInfo("addon", "fixture", "Fixture", listOf("movie"), listOf(AddonCatalog("top", "movie", "Popular")))
        h.source.value = CoreSnapshot(addons = listOf(addon))
        h.model.openCatalog("addon", "movie", "top", emptyMap())
        h.source.value = CoreSnapshot(addons = listOf(addon), selectedCatalog = h.state.selectedCatalog, catalogRows = home.take(1))
        assertEquals(listOf(emptyList<String>()), ids(h.state.catalogRows))
    }

    @Test fun aCatalogPageIsFilteredToo() {
        val h = Harness(HideIds())
        val addon = AddonInfo("addon", "fixture", "Fixture", listOf("movie"), listOf(AddonCatalog("top", "movie", "Popular")))
        h.source.value = CoreSnapshot(addons = listOf(addon))
        h.model.openCatalog("addon", "movie", "top", emptyMap())
        val selection = h.state.selectedCatalog!!
        h.source.value = CoreSnapshot(addons = listOf(addon), selectedCatalog = selection, catalogRows = home.take(1))
        assertEquals(listOf(listOf("a", "c")), ids(h.state.catalogRows))
    }

    @Test fun withNoFiltersTheListsAreTheCoresOwn() {
        val h = Harness(null)
        h.model.openHome()
        h.source.value = CoreSnapshot(catalogRows = home)
        assertSame(home, h.state.catalogRows)
        h.model.search("query")
        val results = listOf(CatalogRow("s", "addon", "movie", "search", "Results", listOf(b), false))
        h.source.value = CoreSnapshot(searchQuery = "query", searchRows = results)
        assertSame(results, h.state.searchRows)
    }

    @Test fun anInactiveFilterIsNeverAskedAndChangesNothing() {
        val filter = HideIds().apply { active.value = false }
        val h = Harness(filter)
        h.model.openHome()
        h.source.value = CoreSnapshot(catalogRows = home)
        assertSame(home, h.state.catalogRows)
        assertEquals(0, filter.asked)
    }

    /** Moves the last row first and inserts a row of its own, while [active]. */
    private class Reorder : HomeRowsTransform, LiveHomeRows {
        override fun create(env: ContentFilterEnv) = this
        override val active = MutableStateFlow(true)
        val changed = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        override val changes: Flow<Unit> = changed
        var applied = 0
        var inserted = listOf(MediaItem("x", "movie", "Title x", payload = buildJsonObject { put("id", "x") }))
        override fun apply(rows: List<CatalogRow>): List<CatalogRow> { applied++
            return listOf(FeatureRows.row("mine", "My list", "movie", inserted)) + rows.reversed() }
    }

    private fun harness(transform: LiveHomeRows, filter: LiveContentFilter? = null) = Harness(null).let {
        val source = MutableStateFlow(CoreSnapshot())
        val model = BrowseViewModel(source, { }, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            contentFilters = BrowseFilters(listOfNotNull(filter), listOf(transform)))
        source to model
    }

    @Test fun aHomeRowsTransformReordersAndInsertsOnHomeOnlyBeforeTheFilters() {
        val transform = Reorder()
        val (source, model) = harness(transform, HideIds().apply { hidden = setOf("c", "x") })
        model.openHome()
        source.value = CoreSnapshot(catalogRows = home)
        // Its own row was emptied by the filter (left out); "new" lost its only title (left out); "top" lost c.
        assertEquals(listOf("top"), model.state.value.catalogRows.map { it.key })
        assertEquals(listOf("a", "b"), model.state.value.catalogRows[0].items.map { it.id })

        // Not on a catalog page.
        val addon = AddonInfo("addon", "fixture", "Fixture", listOf("movie"), listOf(AddonCatalog("top", "movie", "Popular")))
        source.value = CoreSnapshot(addons = listOf(addon))
        model.openCatalog("addon", "movie", "top", emptyMap())
        val applied = transform.applied
        source.value = CoreSnapshot(addons = listOf(addon), selectedCatalog = model.state.value.selectedCatalog, catalogRows = home.take(1))
        assertEquals(listOf("top"), model.state.value.catalogRows.map { it.key })
        assertEquals(applied, transform.applied)
    }

    @Test fun anInsertedRowHasNoSeeAllUnlessItNamesAPageAndFeedsTheHeroOnlyWhenItSaysSo() {
        val plain = FeatureRows.row("mine", "My list", "movie", listOf(a))
        assertTrue(FeatureRows.isFeatureRow(plain))
        assertNull(FeatureRows.seeAll(plain))
        assertFalse(FeatureRows.feedsHero(plain))
        assertTrue(FeatureRows.feedsHero(home[0]))
        val paged = FeatureRows.row("mine", "My list", "movie", listOf(a), seeAllPane = "lists", seeAllArgument = "watchlist", feedsHero = true)
        assertTrue(FeatureRows.feedsHero(paged))
        FeatureRows.seeAll(paged)!!.invoke()
        val request = FeatureInbox.pending.value!!
        assertEquals("lists", request.id); assertEquals("watchlist", request.argument)
        FeatureInbox.taken(request)
        assertNull(FeatureInbox.pending.value)
    }

    @Test fun anInactiveTransformIsNeverCalledAndChangesNothing() {
        val transform = Reorder().apply { active.value = false }
        val (source, model) = harness(transform)
        model.openHome()
        source.value = CoreSnapshot(catalogRows = home)
        assertSame(home, model.state.value.catalogRows)
        assertEquals(0, transform.applied)
        transform.active.value = true
        assertEquals(listOf("kleer-feature:mine", "new", "top"), model.state.value.catalogRows.map { it.key })
    }

    @Test fun aBurstOfChangesIsWorkedAFewTimesNotOncePerChange() {
        val filter = HideIds()
        val source = MutableStateFlow(CoreSnapshot())
        val main = QueueDispatcher()
        val model = BrowseViewModel(source, { }, CoroutineScope(SupervisorJob() + main), contentFilters = BrowseFilters(listOf(filter)))
        model.openHome()
        source.value = CoreSnapshot(catalogRows = home)
        main.drain()
        val before = filter.asked
        repeat(200) { filter.changed.tryEmit(Unit) }
        main.drain()
        // Each refilter asks about 6 titles; 200 separate ones would be 1200.
        assertTrue("asked ${filter.asked - before}", filter.asked - before <= 6 * 6)
        assertEquals(listOf(listOf("a", "c"), listOf("c")), ids(model.state.value.catalogRows))
    }

    @Test fun changesSpreadOverSeparateTurnsAreMergedAndTheLastOneIsKept() {
        val filter = HideIds()
        val source = MutableStateFlow(CoreSnapshot())
        val main = QueueDispatcher()
        val model = BrowseViewModel(source, { }, CoroutineScope(SupervisorJob() + main), contentFilters = BrowseFilters(listOf(filter)))
        model.openHome()
        source.value = CoreSnapshot(catalogRows = home)
        main.drain()
        fun settle() { repeat(4) { main.drain(); Thread.sleep(BrowseFilters.MergeWindowMillis + 30); main.drain() } }
        // What one re-filter costs.
        var before = filter.asked
        filter.changed.tryEmit(Unit)
        settle()
        val one = filter.asked - before
        assertTrue("one re-filter asked $one", one > 0)
        // Twenty changes, each in its own main-thread turn (as network answers arrive), well inside one window.
        before = filter.asked
        repeat(20) { i ->
            filter.hidden = setOf(if (i == 19) "a" else "b")
            filter.changed.tryEmit(Unit)
            main.drain()
        }
        settle()
        val passes = (filter.asked - before) / one
        assertTrue("re-filtered $passes times", passes in 1..3)
        // The newest answer is the one shown.
        assertEquals(listOf(listOf("b", "c"), listOf("c")), ids(model.state.value.catalogRows))
    }

    @Test fun anInsertedRowKeepsARepeatedTitleOnce() {
        val row = FeatureRows.row("history-because", "Because you watched", "movie", listOf(a, b, a, title("b")))
        assertEquals(listOf("a", "b"), row.items.map { it.id })
        // A film and a series may share an id: both stay.
        val series = MediaItem("a", "series", "Series a", payload = buildJsonObject { put("id", "a") })
        assertEquals(2, FeatureRows.row("mix", "Mixed", "", listOf(a, series)).items.size)
        val channel = MediaItem("sport", "tv", "Sport", payload = buildJsonObject { })
        val other = MediaItem("port", "tvs", "Port", payload = buildJsonObject { })
        assertEquals(listOf(channel, other), FeatureRows.row("mix", "Mixed", "", listOf(channel, other, channel)).items)
    }

    @Test fun aLaterRowWithAKeyAlreadySeenIsLeftOutOfHome() {
        val first = object : LiveHomeRows {
            override val active = MutableStateFlow(true)
            override val changes: Flow<Unit> = MutableSharedFlow()
            override fun apply(rows: List<CatalogRow>) = listOf(FeatureRows.row("upcoming", "Coming soon", "movie", listOf(a))) + rows
        }
        val second = object : LiveHomeRows {
            override val active = MutableStateFlow(true)
            override val changes: Flow<Unit> = MutableSharedFlow()
            // Inserts its row under the same key, and returns one of the core's rows twice.
            override fun apply(rows: List<CatalogRow>) = rows + FeatureRows.row("upcoming", "Upcoming", "movie", listOf(b)) + rows.first()
        }
        val source = MutableStateFlow(CoreSnapshot())
        val model = BrowseViewModel(source, { }, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            contentFilters = BrowseFilters(emptyList(), listOf(first, second)))
        model.openHome()
        source.value = CoreSnapshot(catalogRows = home)
        val rows = model.state.value.catalogRows
        assertEquals(listOf("kleer-feature:upcoming", "top", "new"), rows.map { it.key })
        assertEquals("Coming soon", rows[0].name)
        assertSame(home[0], rows[1])
    }

    @Test fun routesCarryTheArgumentAndTheVisit() {
        val route = featurePaneRoute("lists", "a b?#&\n", 2)
        assertEquals("lists", featurePaneId(route))
        assertEquals("a b?#&\n", featurePaneArgument(route))
        assertEquals(featurePaneRoute("lists", "a b?#&\n"), featurePaneBase(route))
        assertNull(featurePaneArgument(featurePaneRoute("lists")))
        assertEquals("feature:lists", featurePaneRoute("lists"))
        assertFalse('\n' in route || '\u001f' in route || '\u001e' in route)
    }

    /** Runs what is dispatched to it only when [drain]ed, like a busy main thread. */
    private class QueueDispatcher : kotlinx.coroutines.CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { queue += block }
        fun drain() { while (queue.isNotEmpty()) queue.removeFirst().run() }
    }
}
