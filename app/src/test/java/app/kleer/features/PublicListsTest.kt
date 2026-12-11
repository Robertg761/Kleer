package app.kleer.features

import app.kleer.browse.BrowseViewModel
import app.kleer.core.CatalogRow
import app.kleer.core.CoreSnapshot
import app.kleer.features.keys.KeyCheck
import app.kleer.features.keys.Service
import app.kleer.features.keys.ServiceAnswer
import app.kleer.features.keys.ServiceHttp
import app.kleer.features.keys.ServiceKeys
import app.kleer.features.keys.serviceKeys
import app.kleer.settings.AppSettings
import app.kleer.ui.TvShellDriver
import java.nio.file.Files
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Stand-in MDBList and TMDB for the list tests: answers from test resources, counts what was asked. */
internal class ListsStandIn(var online: Boolean = true) : ServiceHttp {
    val asked: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private fun file(name: String) = ListsStandIn::class.java.getResource("/public-lists/$name")!!.readText()
    override suspend fun get(url: String, headers: Map<String, String>): ServiceAnswer {
        asked += url
        if (!online) return ServiceAnswer(0, null)
        return when {
            url.startsWith("https://mdblist.com/lists/linaspurinis/top-watched-movies-of-the-week/json") -> ServiceAnswer(200, file("mdblist-items.json"))
            url.startsWith("https://mdblist.com/lists/someone/empty-list/json") -> ServiceAnswer(200, "[]")
            url.startsWith("https://mdblist.com/") -> ServiceAnswer(404, "<!DOCTYPE html><title>Page Not Found</title>")
            url.contains("api_key=refused") -> ServiceAnswer(401, """{"status_code":7}""")
            url.startsWith("https://api.themoviedb.org/3/list/28?") -> ServiceAnswer(200, file("tmdb-list.json"))
            url.startsWith("https://api.themoviedb.org/3/list/") -> ServiceAnswer(404, file("tmdb-not-found.json"))
            url.startsWith("https://api.themoviedb.org/3/movie/545611/external_ids") -> ServiceAnswer(200, file("tmdb-external-545611.json"))
            url.startsWith("https://api.themoviedb.org/3/movie/872585/external_ids") -> ServiceAnswer(200, file("tmdb-external-872585.json"))
            url.startsWith("https://api.themoviedb.org/3/tv/1396/external_ids") -> ServiceAnswer(200, file("tmdb-external-1396.json"))
            else -> ServiceAnswer(404, null)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PublicListsTest {
    private val dir = Files.createTempDirectory("public-lists").toFile()
    private val http = ListsStandIn()
    private val scopes = mutableListOf<CoroutineScope>()

    @Before fun install() { PublicListsStore.resetForTests(dir); PublicListsStore.http = http }
    @After fun tearDown() { scopes.forEach { it.cancel() }; PublicListsStore.resetForTests(); dir.deleteRecursively() }

    // Links ---------------------------------------------------------------------------------------------------------

    @Test fun readsMdbListAndTmdbLinksInTheFormsPeoplePaste() {
        val mdb = ListRef(ListSource.MdbList, "linaspurinis/top-watched-movies-of-the-week")
        assertEquals(mdb, PublicLists.parse("https://mdblist.com/lists/linaspurinis/top-watched-movies-of-the-week"))
        assertEquals(mdb, PublicLists.parse(" mdblist.com/lists/linaspurinis/top-watched-movies-of-the-week/ "))
        assertEquals(mdb, PublicLists.parse("https://www.mdblist.com/lists/linaspurinis/top-watched-movies-of-the-week/json?x=1"))
        val tmdb = ListRef(ListSource.Tmdb, "28")
        assertEquals(tmdb, PublicLists.parse("https://www.themoviedb.org/list/28"))
        assertEquals(tmdb, PublicLists.parse("themoviedb.org/list/28-oscar-winners?language=en-GB"))
        assertEquals(tmdb, PublicLists.parse("https://www.themoviedb.org/en/list/28"))
        assertEquals("public-list-tmdb-28", tmdb.rowKey)
        assertEquals("mdblist-linaspurinis-top-watched-movies-of-the-week", mdb.id)
    }

    @Test fun refusesLinksThatAreNotAList() {
        listOf("", "hello", "https://mdblist.com/lists/linaspurinis", "https://mdblist.com/movie/tt0111161",
            "https://www.themoviedb.org/movie/550", "https://www.themoviedb.org/list/abc", "https://trakt.tv/users/x/lists/y",
            "ftp://mdblist.com/lists/a/b", "https://evilmdblist.com/lists/a/b", "https://mdblist.com.evil.io/lists/a/b")
            .forEach { assertNull(it, PublicLists.parse(it)) }
    }

    // Answers -------------------------------------------------------------------------------------------------------

    @Test fun readsMdbListsExportKeepingFilmsAndSeriesWithAnImdbId() {
        val titles = PublicLists.mdbListTitles(javaClass.getResource("/public-lists/mdblist-items.json")!!.readText())!!
        assertEquals(5, titles.size)
        assertEquals(ListTitle("tt9362722", "movie", "Spider-Man: Across the Spider-Verse", "https://images.metahub.space/poster/medium/tt9362722/img"), titles[0])
        assertEquals("series", titles.single { it.imdb == "tt11280740" }.type)
        assertNull(PublicLists.mdbListTitles("<!DOCTYPE html>"))
        assertEquals("Top watched movies of the week", PublicLists.nameFromSlug("top-watched-movies-of-the-week"))
    }

    @Test fun readsTmdbsListLeavingPeopleOut() {
        val (name, entries) = PublicLists.tmdbList(javaClass.getResource("/public-lists/tmdb-list.json")!!.readText())!!
        assertEquals("Oscar winners", name)
        assertEquals(listOf(545611L, 872585L, 1396L), entries.map { it.tmdbId })
        assertEquals(listOf("movie", "movie", "series"), entries.map { it.type })
        assertEquals("https://image.tmdb.org/t/p/w342/w3LxiVYdWWRvEVdn5RYq6jIqkb1.jpg", entries[0].poster)
        assertNull(PublicLists.tmdbList("""{"status_code":34}"""))
        assertEquals("tt0903747", PublicLists.imdbOf("""{"imdb_id":"tt0903747"}"""))
        assertNull(PublicLists.imdbOf("""{"imdb_id":""}"""))
    }

    @Test fun savedListsAndCachedListsSurviveTheirStoredForm() {
        val saved = listOf(SavedList(ListRef(ListSource.Tmdb, "28"), "Oscar winners"), SavedList(ListRef(ListSource.MdbList, "a/b"), "B"))
        assertEquals(saved, PublicLists.decodeSaved(PublicLists.encodeSaved(saved)))
        assertEquals(emptyList<SavedList>(), PublicLists.decodeSaved("not json"))
        assertEquals("", PublicLists.encodeSaved(emptyList()))
        val cached = CachedList(5, "Oscar winners", listOf(ListTitle("tt0903747", "series", "Breaking Bad", null, 1396)))
        assertEquals(cached, PublicLists.decodeCached(PublicLists.encodeCached(cached)))
        assertTrue(PublicLists.stale(null, 0))
        assertFalse(PublicLists.stale(cached, 5 + PublicLists.RefreshMs - 1))
        assertTrue(PublicLists.stale(cached, 5 + PublicLists.RefreshMs))
    }

    // Adding ----------------------------------------------------------------------------------------------------------

    private val settings = AppSettings.inMemory()
    private val keys = ServiceKeys(app.kleer.features.SecretStore.inMemory())
    private fun add(link: String, profile: String = "p1") = runBlocking { addPublicList(link, profile, settings, keys) }
    private fun saved(profile: String = "p1") = PublicLists.decodeSaved(settings.get(publicListsKey(profile)))

    @Test fun addsAnMdbListWithoutAKeyAndKeepsItPerProfile() = runBlocking {
        settings.awaitLoaded()
        val (ok, words) = add("https://mdblist.com/lists/linaspurinis/top-watched-movies-of-the-week")
        assertTrue(words, ok)
        assertEquals("Added “Top watched movies of the week”. It shows as a row on Home.", words)
        assertEquals(listOf("Top watched movies of the week"), saved().map { it.name })
        assertEquals(emptyList<SavedList>(), saved("p2"))
        assertTrue(http.asked.single().endsWith("/json?limit=40"))
        assertEquals(5, PublicListsStore.cached.value.values.single().titles.size)
        // Kept on disk for the next start.
        assertTrue(dir.listFiles()!!.any { it.name == "mdblist-linaspurinis-top-watched-movies-of-the-week.json" })
        assertEquals(false to PublicListsCopy.Already, add("mdblist.com/lists/linaspurinis/top-watched-movies-of-the-week"))
        // Removing leaves the other profile alone.
        assertNotNull(removePublicList(saved().single().list, "p1", settings))
        assertEquals(emptyList<SavedList>(), saved())
    }

    @Test fun saysWhatIsWrongAndSavesNothing() = runBlocking {
        settings.awaitLoaded()
        assertEquals(false to PublicListsCopy.BadLink, add("https://www.imdb.com/list/ls000000001"))
        assertEquals(false to PublicListsCopy.notFound(ListSource.MdbList), add("https://mdblist.com/lists/nobody/nothing"))
        assertEquals(false to PublicListsCopy.Empty, add("https://mdblist.com/lists/someone/empty-list"))
        http.online = false
        assertEquals(false to PublicListsCopy.unreachable(ListSource.MdbList), add("https://mdblist.com/lists/linaspurinis/top-watched-movies-of-the-week"))
        http.online = true
        // TMDB without a key: nothing is asked.
        val before = http.asked.size
        assertEquals(false to PublicListsCopy.NeedsKey, add("https://www.themoviedb.org/list/28"))
        assertEquals(before, http.asked.size)
        assertEquals(emptyList<SavedList>(), saved())
    }

    @Test fun addsATmdbListWithTheKeyAndLooksUpEachImdbIdOnce() = runBlocking {
        settings.awaitLoaded()
        keys.set(Service.Tmdb, "0123456789abcdef0123456789abcdef")
        val (ok, words) = add("https://www.themoviedb.org/list/28-oscar-winners")
        assertTrue(words, ok)
        assertEquals("Oscar winners", saved().single().name)
        val titles = PublicListsStore.cached.value.getValue("tmdb-28").titles
        assertEquals(listOf("tt6710474", "tt15398776", "tt0903747"), titles.map { it.imdb })
        assertEquals("series", titles[2].type)
        assertEquals(KeyCheck.Accepted, keys.state(Service.Tmdb).filterNotNull().first().check)
        assertEquals(4, http.asked.size)   // the list, then three external ids
        // A refresh asks for the list only: the IMDb ids are known.
        PublicListsStore.fetch(ListRef(ListSource.Tmdb, "28"), keys)
        assertEquals(5, http.asked.size)
        assertEquals(false to PublicListsCopy.notFound(ListSource.Tmdb), add("https://www.themoviedb.org/list/999"))
    }

    @Test fun aRefusedTmdbKeyIsSaidAndMarked() = runBlocking {
        settings.awaitLoaded()
        keys.set(Service.Tmdb, "refused")
        assertEquals(false to PublicListsCopy.KeyRefused, add("https://www.themoviedb.org/list/28"))
        assertEquals(KeyCheck.NotAccepted, keys.state(Service.Tmdb).filterNotNull().first().check)
        assertEquals(false to PublicListsCopy.KeyRefused, add("https://www.themoviedb.org/list/28"))
    }

    // Home -----------------------------------------------------------------------------------------------------------

    private fun row(id: String) = CatalogRow("$id-key", "addon", "movie", id, id, listOf(HistoryPicks.title(id, "movie", "T $id", "https://p/$id.jpg")), false)

    private inner class Harness {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).also { scopes += it }
        val env = ContentFilterEnv(TvShellDriver.standInCore(), scope, null)
        val live = listOf(PublicListRowsTransform(settleMs = 0, homeWaitMs = 0), HomeRowsArrangement).map { it.create(env) }
        val snapshots = MutableStateFlow(CoreSnapshot())
        val model = BrowseViewModel(snapshots, { }, scope, contentFilters = BrowseFilters(emptyList(), live))
        val rows get() = model.state.value.catalogRows
        init { runBlocking { env.settings.awaitLoaded() }; model.openHome(); snapshots.value = CoreSnapshot(catalogRows = listOf(row("a"), row("b"))) }
        fun names() = rows.map { it.name }
        fun await(what: String, check: () -> Boolean) {
            val deadline = System.currentTimeMillis() + 5_000
            while (!check() && System.currentTimeMillis() < deadline) { org.robolectric.shadows.ShadowLooper.idleMainLooper(); Thread.sleep(20) }
            assertTrue(what + ": " + names(), check())
        }
    }

    @Test fun aSavedListIsAHomeRowFromDiskWithoutTheNetworkAndCanBeHidden() {
        // Last run read the list and kept it.
        val list = ListRef(ListSource.MdbList, "linaspurinis/top-watched-movies-of-the-week")
        java.io.File(dir, list.id + ".json").writeText(PublicLists.encodeCached(CachedList(System.currentTimeMillis(), "Top watched",
            listOf(ListTitle("tt9362722", "movie", "Spider-Verse", null), ListTitle("tt0903747", "series", "Breaking Bad", null)))))
        http.online = false
        val h = Harness()
        val profile = h.env.profileId()
        h.env.settings.set(publicListsKey(profile), PublicLists.encodeSaved(listOf(SavedList(list, "Top watched"))))
        h.await("the list is the first row") { h.names() == listOf("Top watched", "a", "b") }
        val mine = h.rows[0]
        assertEquals("kleer-feature:" + list.rowKey, mine.key)
        assertEquals(listOf("tt9362722", "tt0903747"), mine.items.map { it.id })
        assertEquals(listOf("movie", "series"), mine.items.map { it.type })
        assertEquals("", mine.type)   // the heading shows as it is
        assertNotNull(FeatureRows.seeAll(mine))
        assertEquals("MDBList list", HomeRowLabels.source(mine.key))
        // Fresh (under 12 hours): not read again.
        assertTrue(http.asked.toString(), http.asked.isEmpty())
        // Hidden on the Home rows page.
        h.env.settings.set(homeRowsKey(profile), HomeRowLayout.encode(listOf(HomeRowChoice(HomeRowLayout.idOf(mine), true))))
        h.await("hidden") { h.names() == listOf("a", "b") }
        // Removed: gone from Home.
        h.env.settings.set(homeRowsKey(profile), null)
        h.await("back") { h.names().first() == "Top watched" }
        removePublicList(list, profile, h.env.settings)
        h.await("removed") { h.names() == listOf("a", "b") }
    }

    @Test fun aStaleListIsReadAgainAfterHomeAndATmdbListWaitsForItsKey() {
        val mdb = ListRef(ListSource.MdbList, "linaspurinis/top-watched-movies-of-the-week")
        val tmdb = ListRef(ListSource.Tmdb, "28")
        java.io.File(dir, tmdb.id + ".json").writeText(PublicLists.encodeCached(CachedList(System.currentTimeMillis(), "Oscar winners",
            listOf(ListTitle("tt0903747", "series", "Breaking Bad", null, 1396)))))
        val h = Harness()
        h.env.settings.set(publicListsKey(h.env.profileId()), PublicLists.encodeSaved(listOf(SavedList(mdb, "Top watched"), SavedList(tmdb, "Oscar winners"))))
        // The row shows (loading) before its titles arrive: wait for them too.
        h.await("the MDBList list is read and shows; the TMDB one waits for a key") { h.names() == listOf("Top watched", "a", "b") && h.rows[0].items.size == 5 }
        assertEquals(5, h.rows[0].items.size)
        runBlocking { h.env.serviceKeys.set(Service.Tmdb, "0123456789abcdef0123456789abcdef") }
        h.await("with a key the TMDB list shows") { h.names() == listOf("Top watched", "Oscar winners", "a", "b") }
    }
}
