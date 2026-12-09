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
    private class HideIds : ContentFilter, LiveContentFilter {
        override fun create(env: ContentFilterEnv) = this
        override val active = MutableStateFlow(true)
        val changed = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        override val changes: Flow<Unit> = changed
        var hidden = setOf("b")
        var asked = 0
        override fun hides(item: MediaItem): Boolean { asked++; return item.id in hidden }
    }

    private class Harness(filter: LiveContentFilter?) {
        val source = MutableStateFlow(CoreSnapshot())
        val model = BrowseViewModel(source, { }, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            contentFilters = if (filter == null) BrowseFilters.None else BrowseFilters(listOf(filter)))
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

    @Test fun aRowWhoseTitlesAreAllHiddenIsAnEmptyRow() {
        val filter = HideIds().apply { hidden = setOf("c") }
        val h = Harness(filter)
        h.model.openHome()
        h.source.value = CoreSnapshot(catalogRows = home)
        val emptied = h.state.catalogRows[1]
        assertTrue(emptied.items.isEmpty())
        assertFalse(emptied.loading)
        assertNull(emptied.error)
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
}
