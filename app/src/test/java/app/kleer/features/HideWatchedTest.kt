package app.kleer.features

import app.kleer.browse.BrowseViewModel
import app.kleer.core.CatalogRow
import app.kleer.core.CoreSnapshot
import app.kleer.core.LibraryEntry
import app.kleer.core.MediaItem
import app.kleer.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** "Hide watched titles": what counts as finished, the prepared set, and the filter at the browse model. */
@OptIn(ExperimentalCoroutinesApi::class)
class HideWatchedTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    @After fun stop() { scope.cancel(); SeriesNews.resetForTests() }

    private fun entry(id: String, type: String = "movie", watched: Boolean = false, position: Long = 0, inLibrary: Boolean = true) =
        LibraryEntry(id, type, "Title $id", null, inLibrary, watched, null, position, 50 * 60_000L)
    private fun title(id: String, type: String = "movie") = MediaItem(id, type, "Title $id", payload = buildJsonObject { put("id", id) })
    private fun row(key: String, vararg ids: String) = CatalogRow(key, "addon", "movie", key, key, ids.map { title(it) }, false)

    // ---- finished ----

    @Test fun aFilmIsFinishedWithItsWatchedMarkUnlessItIsBeingWatchedAgain() {
        assertTrue(WatchedTitles.isFinished(entry("a", watched = true)))
        assertFalse(WatchedTitles.isFinished(entry("a")))
        assertFalse(WatchedTitles.isFinished(entry("a", position = 60_000)))
        assertFalse("watched before, being watched again", WatchedTitles.isFinished(entry("a", watched = true, position = 60_000)))
    }

    @Test fun aSeriesWithAnEpisodeWaitingIsNotFinished() {
        // The core parks a series at the first millisecond of the episode after one that ended.
        assertFalse(WatchedTitles.isFinished(entry("s", "series", watched = true, position = 1)))
        assertFalse(WatchedTitles.isFinished(entry("s", "series", watched = true, position = 5 * 60_000)))
        // Marked watched, or its last episode ended: nothing to continue.
        assertTrue(WatchedTitles.isFinished(entry("s", "series", watched = true)))
    }

    @Test fun theSetHoldsFinishedTitlesAlsoOnesOnlyInTheWatchHistory() {
        val library = listOf(entry("a", watched = true), entry("b"), entry("c", watched = true, inLibrary = false),
            entry("s", "series", watched = true, position = 1))
        assertEquals(setOf("a", "c"), WatchedTitles.finishedIds(library))
        // A series with its mark is shown on Home until something knows it has nothing new.
        assertTrue(WatchedTitles.finishedIds(listOf(entry("s", "series", watched = true))).isEmpty())
        assertTrue(WatchedTitles.finishedIds(listOf(entry("b"))).isEmpty())
    }

    @Test fun browseHidesAFinishedSeriesOnlyWhenNoReleasedEpisodeIsUnwatched() {
        val series = entry("s", "series", watched = true)
        // Unknown (no feature answers yet): shown.
        assertFalse(WatchedTitles.hiddenFromBrowse(series))
        assertTrue(WatchedTitles.finishedIds(listOf(series, entry("a", watched = true))) == setOf("a"))
        SeriesNews.query = { if (it == "s") false else true }
        assertTrue(WatchedTitles.hiddenFromBrowse(series))
        // A new episode aired: back.
        SeriesNews.query = { true }
        assertFalse(WatchedTitles.hiddenFromBrowse(series))
        // Never hidden while something waits to be resumed, whatever the answer.
        SeriesNews.query = { false }
        assertFalse(WatchedTitles.hiddenFromBrowse(entry("s", "series", watched = true, position = 1)))
        assertFalse(WatchedTitles.hiddenFromBrowse(entry("s", "series")))
        // The Library's own meaning is unchanged.
        SeriesNews.query = { true }
        assertTrue(WatchedTitles.isFinished(series))
    }

    @Test fun aNewAnswerFromSeriesNewsRefiltersAtOnce() {
        val live = Live(scope, library = listOf(entry("s", "series", watched = true)), news = true)
        assertFalse(live.filter.hides(title("s", "series")))
        SeriesNews.query = { false }
        assertTrue(live.filter.hides(title("s", "series")))
        SeriesNews.query = { true }
        assertFalse(live.filter.hides(title("s", "series")))
    }

    // ---- the filter ----

    private class Live(scope: CoroutineScope, on: Boolean = true, library: List<LibraryEntry> = emptyList(), news: Boolean = false) {
        val switch = MutableStateFlow(on)
        val library = MutableStateFlow(library)
        val filter = if (news) HideWatchedFilter(scope, switch, this.library, SeriesNews.changes, Dispatchers.Unconfined)
            else HideWatchedFilter(scope, switch, this.library, work = Dispatchers.Unconfined)
        var changes = 0
        init { scope.launch { filter.changes.collect { changes++ } } }
    }

    @Test fun theSetIsRebuiltOnlyWhenTheLibraryChangesAndChangesFiresOnlyWhenTheSetDoes() {
        val live = Live(scope, library = listOf(entry("a", watched = true), entry("b")))
        assertTrue(live.filter.active.value)
        assertTrue(live.filter.hides(title("a")))
        assertFalse(live.filter.hides(title("b")))
        val before = live.changes
        // Progress on an unfinished title: a new library, the same set.
        live.library.value = listOf(entry("a", watched = true), entry("b", position = 60_000))
        assertEquals(before, live.changes)
        // Marked watched on its page: gone at once.
        live.library.value = listOf(entry("a", watched = true), entry("b", watched = true))
        assertEquals(before + 1, live.changes)
        assertTrue(live.filter.hides(title("b")))
        // Undo brings it back.
        live.library.value = listOf(entry("a", watched = true), entry("b"))
        assertEquals(before + 2, live.changes)
        assertFalse(live.filter.hides(title("b")))
    }

    @Test fun offIsInactiveAndWorksNothingOut() {
        val live = Live(scope, on = false, library = listOf(entry("a", watched = true)))
        assertFalse(live.filter.active.value)
        assertTrue(live.filter.finishedIds.isEmpty())
        live.switch.value = true
        assertTrue(live.filter.active.value)
        assertEquals(setOf("a"), live.filter.finishedIds)
        live.switch.value = false
        assertFalse(live.filter.active.value)
        assertTrue(live.filter.finishedIds.isEmpty())
    }

    @Test fun theSettingAndTheSetFollowAProfileSwitchAtOnce() {
        val settings = AppSettings.inMemory(scope)
        settings.set(hideWatchedKey("p1"), true)
        val profile = MutableStateFlow("p1")
        val library = MutableStateFlow(listOf(entry("a", watched = true)))
        val filter = HideWatchedFilter(scope, profile.flatMapLatest { settings.flow(hideWatchedKey(it), false) }, library, work = Dispatchers.Unconfined)
        assertTrue(filter.active.value)
        assertTrue(filter.hides(title("a")))
        // The other profile has it off.
        profile.value = "p2"
        library.value = listOf(entry("b", watched = true))
        assertFalse(filter.active.value)
        settings.set(hideWatchedKey("p2"), true)
        assertTrue(filter.active.value)
        assertEquals(setOf("b"), filter.finishedIds)
        profile.value = "p1"
        assertTrue(filter.active.value)
    }

    // ---- at the browse model ----

    private class Model(filter: LiveContentFilter) {
        val source = MutableStateFlow(CoreSnapshot())
        val model = BrowseViewModel(source, { }, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            contentFilters = BrowseFilters(listOf(filter)))
        val state get() = model.state.value
    }

    private fun ids(rows: List<CatalogRow>) = rows.map { r -> r.key to r.items.map { it.id } }

    @Test fun aHomeRowLosesAFinishedTitleAndARowItEmptiesIsLeftOut() {
        val live = Live(scope, library = listOf(entry("b", watched = true), entry("c", watched = true)))
        val m = Model(live.filter)
        m.model.openHome()
        val rows = listOf(row("top", "a", "b"), row("new", "c"))
        m.source.value = CoreSnapshot(catalogRows = rows)
        assertEquals(listOf("top" to listOf("a")), ids(m.state.catalogRows))
        // Unwatched again (Undo): back without a new snapshot from the core.
        live.library.value = listOf(entry("b", watched = true))
        assertEquals(listOf("top" to listOf("a"), "new" to listOf("c")), ids(m.state.catalogRows))
    }

    @Test fun offTheRowsAreTheCoresOwn() {
        val live = Live(scope, on = false, library = listOf(entry("b", watched = true)))
        val m = Model(live.filter)
        m.model.openHome()
        val rows = listOf(row("top", "a", "b"))
        m.source.value = CoreSnapshot(catalogRows = rows)
        assertSame(rows, m.state.catalogRows)
    }

    @Test fun searchResultsAndTrendingAreUnaffected() {
        val live = Live(scope, library = listOf(entry("b", watched = true)))
        val m = Model(live.filter)
        m.model.openHome()
        val rows = listOf(row("top", "a", "b"))
        m.source.value = CoreSnapshot(catalogRows = rows)
        assertEquals(listOf("top" to listOf("a")), ids(m.state.catalogRows))
        // Search's trending suggestions still see the finished title.
        assertSame(rows, m.state.searchTrendingRows)
        m.model.search("query")
        val results = listOf(row("results", "b", "a"))
        m.source.value = CoreSnapshot(catalogRows = rows, searchQuery = "query", searchRows = results)
        assertSame(results, m.state.searchRows)
    }

    @Test fun theLibraryAndContinueWatchingAreNotFiltered() {
        val library = listOf(entry("b", watched = true), entry("c", position = 60_000))
        val live = Live(scope, library = library)
        val m = Model(live.filter)
        m.model.openHome()
        m.source.value = CoreSnapshot(catalogRows = listOf(row("top", "a", "b")), library = library)
        assertEquals(listOf("b", "c"), m.state.library.map { it.id })
    }

    // ---- the Library's "Unwatched" view ----

    @Test fun theLibrarysUnwatchedViewLeavesOutFinishedTitlesOnly() {
        val titles = listOf(entry("a", watched = true), entry("b"), entry("s", "series", watched = true, position = 1))
        assertEquals(listOf("b", "s"), libraryUnwatchedView(titles, true).map { it.id })
        assertSame(titles, libraryUnwatchedView(titles, false))
    }
}
