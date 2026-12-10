package app.kleer.platform

import android.app.SearchManager
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.CancellationSignal
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/** The TV's own search asking Kleer for titles, answered from recorded Cinemeta answers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SearchSuggestionsProviderTest {
    private val requests = mutableListOf<String>()
    private lateinit var provider: SearchSuggestionsProvider

    private fun fixture(name: String) = javaClass.classLoader!!.getResource("cinemeta/$name")!!.readText()

    /** Cinemeta as recorded: "the matrix" and "breaking bad" are known; anything else finds nothing. */
    private val recorded: suspend (String) -> String? = { url ->
        synchronized(requests) { requests += url }
        when {
            url.lowercase().endsWith("/catalog/movie/top/search=the%20matrix.json") -> fixture("movie-the-matrix.json")
            url.lowercase().endsWith("/catalog/series/top/search=the%20matrix.json") -> fixture("series-the-matrix.json")
            url.lowercase().endsWith("/catalog/movie/top/search=breaking%20bad.json") -> fixture("movie-breaking-bad.json")
            url.lowercase().endsWith("/catalog/series/top/search=breaking%20bad.json") -> fixture("series-breaking-bad.json")
            else -> """{"metas":[],"cacheMaxAge":86400}"""
        }
    }

    @Before fun setUp() {
        provider = Robolectric.buildContentProvider(SearchSuggestionsProvider::class.java).create("app.kleer.search").get()
        SearchSuggestionsProvider.search = TitleSearch(recorded)
        SearchSuggestionsProvider.budgetMs = 3_000
    }
    @After fun tearDown() {
        SearchSuggestionsProvider.search = TitleSearch.shared
        SearchSuggestionsProvider.budgetMs = 3_000
    }

    private fun suggest(text: String, limit: Int? = null, signal: CancellationSignal? = null): Cursor {
        val uri = Uri.parse("content://app.kleer.search/${SearchManager.SUGGEST_URI_PATH_QUERY}/" + Uri.encode(text) +
            (limit?.let { "?${SearchManager.SUGGEST_PARAMETER_LIMIT}=$it" } ?: ""))
        return provider.query(uri, null, null, null, null, signal)
    }

    private fun Cursor.rows(): List<Map<String, Any?>> = buildList {
        moveToPosition(-1)
        while (moveToNext()) add(columnNames.associateWith { name ->
            val index = getColumnIndexOrThrow(name)
            when (getType(index)) { Cursor.FIELD_TYPE_NULL -> null; Cursor.FIELD_TYPE_INTEGER -> getLong(index); else -> getString(index) }
        })
    }

    @Test fun answersWithTheTvColumnsBestMatchFirst() {
        val rows = suggest("the matrix").rows()
        assertEquals("The Matrix", rows[0][SearchManager.SUGGEST_COLUMN_TEXT_1])
        assertEquals("Movie · 1999", rows[0][SearchManager.SUGGEST_COLUMN_TEXT_2])
        assertEquals("https://images.metahub.space/poster/small/tt0133093/img", rows[0][SearchManager.SUGGEST_COLUMN_RESULT_CARD_IMAGE])
        assertEquals(1999L, rows[0][SearchManager.SUGGEST_COLUMN_PRODUCTION_YEAR])
        assertEquals(0L, rows[0][SearchManager.SUGGEST_COLUMN_DURATION])
        assertEquals("video/*", rows[0][SearchManager.SUGGEST_COLUMN_CONTENT_TYPE])
        assertEquals(Intent.ACTION_VIEW, rows[0][SearchManager.SUGGEST_COLUMN_INTENT_ACTION])
        assertEquals("kleer://title", rows[0][SearchManager.SUGGEST_COLUMN_INTENT_DATA])
        assertEquals("movie:tt0133093", rows[0][SearchManager.SUGGEST_COLUMN_INTENT_DATA_ID])
        // Then titles starting with the words (Cinemeta's order, movies and series in turn), then those only carrying them.
        assertEquals(listOf("The Matrix", "The Matrix Resurrections", "The Matrixx and Rhodes Show", "The Matrix Reloaded",
            "The Matrix Revolutions", "The Approval Matrix", "The Approval Matrix"), rows.map { it[SearchManager.SUGGEST_COLUMN_TEXT_1] })
        assertEquals(7, rows.size)
        assertEquals(rows.indices.map { it.toLong() }, rows.map { it["_id"] })
    }

    @Test fun aSeriesIsAnsweredAsASeriesAndOpensAsOne() {
        val rows = suggest("Breaking Bad").rows()
        assertEquals("Breaking Bad", rows[0][SearchManager.SUGGEST_COLUMN_TEXT_1])
        assertEquals("Series · 2008", rows[0][SearchManager.SUGGEST_COLUMN_TEXT_2])
        // What the framework sends back when it is chosen: the link and its id joined, read as that title.
        val data = Uri.withAppendedPath(Uri.parse(rows[0][SearchManager.SUGGEST_COLUMN_INTENT_DATA] as String),
            rows[0][SearchManager.SUGGEST_COLUMN_INTENT_DATA_ID] as String)
        assertEquals(PlatformRequest.OpenTitle("series", "tt0903747"), SearchIntents.read(Intent(Intent.ACTION_VIEW, data)))
    }

    @Test fun theTypedTextMayComeAsTheSelectionsArgument() {
        val uri = Uri.parse("content://app.kleer.search/${SearchManager.SUGGEST_URI_PATH_QUERY}")
        val cursor = provider.query(uri, null, " ?", arrayOf("the matrix"), null)
        assertEquals("The Matrix", cursor.rows().first()[SearchManager.SUGGEST_COLUMN_TEXT_1])
    }

    @Test fun answersNoMoreThanAskedAndNeverMoreThanEight() {
        assertEquals(2, suggest("the matrix", limit = 2).count)
        assertEquals(7, suggest("the matrix", limit = 50).count)
        val many = TitleSearch({ url -> """{"metas":[${(1..20).joinToString(",") { """{"id":"tt${1000000 + it}","type":"${if ("movie" in url) "movie" else "series"}","name":"Title $it"}""" }}]}""" })
        SearchSuggestionsProvider.search = many
        assertEquals(8, suggest("title").count)
    }

    @Test fun aQueryTooShortAsksNothing() {
        assertEquals(0, suggest("t").count)
        assertEquals(0, suggest("  ").count)
        assertTrue(requests.isEmpty())
    }

    @Test fun anotherPathOrAnEmptyAnswerIsAnEmptyList() {
        assertEquals(0, provider.query(Uri.parse("content://app.kleer.search/other/the%20matrix"), null, null, null, null).count)
        assertEquals(0, suggest("zzqxqzzq").count)
        assertEquals(SearchManager.SUGGEST_MIME_TYPE, provider.getType(Uri.parse("content://app.kleer.search/search_suggest_query/x")))
    }

    @Test fun badDataIsNoTitlesNeverACrash() {
        SearchSuggestionsProvider.search = TitleSearch({ url ->
            if ("movie" in url) "{not json" else
                """{"metas":[{"id":"tt1","type":"series"},{"name":"No id"},{"id":"bad id!","name":"Spaces"},42,""" +
                """{"id":"tt2","type":"series","name":"Kept","releaseInfo":"2010–2015","poster":"http://plain.test/p.jpg"},""" +
                """{"id":"tt3","type":"movie","name":"Wrong type"}]}"""
        })
        val rows = suggest("kept").rows()
        assertEquals(listOf("Kept"), rows.map { it[SearchManager.SUGGEST_COLUMN_TEXT_1] })
        assertEquals(2010L, rows[0][SearchManager.SUGGEST_COLUMN_PRODUCTION_YEAR])
        // HTTPS artwork only.
        assertNull(rows[0][SearchManager.SUGGEST_COLUMN_RESULT_CARD_IMAGE])
        SearchSuggestionsProvider.search = TitleSearch({ throw IllegalStateException("boom") })
        assertEquals(0, suggest("anything").count)
        SearchSuggestionsProvider.search = TitleSearch({ "[]" })
        assertEquals(0, suggest("anything").count)
    }

    @Test fun aSlowCinemetaIsGivenUpOnInTime() {
        SearchSuggestionsProvider.search = TitleSearch({ awaitCancellation() })
        SearchSuggestionsProvider.budgetMs = 300
        val started = System.nanoTime()
        assertEquals(0, suggest("the matrix").count)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000)
    }

    @Test fun aCancelledQueryStopsWaiting() {
        val signal = CancellationSignal()
        SearchSuggestionsProvider.search = TitleSearch({ signal.cancel(); awaitCancellation() })
        val started = System.nanoTime()
        assertEquals(0, suggest("the matrix", signal = signal).count)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000)
        assertEquals(0, CancellationSignal().also { it.cancel() }.let { suggest("the matrix", signal = it).count })
    }

    @Test fun answersAreRememberedForAMoment() {
        var clock = 0L
        val calls = AtomicInteger()
        val search = TitleSearch({ calls.incrementAndGet(); recorded(it) }, now = { clock })
        runBlocking {
            search.find("the matrix"); search.find("The Matrix "); assertEquals(2, calls.get())
            clock += 3 * 60_000L
            search.find("the matrix"); assertEquals(4, calls.get())
        }
        // An unreachable Cinemeta is not remembered.
        val offline = AtomicInteger()
        val down = TitleSearch({ offline.incrementAndGet(); null })
        runBlocking { down.find("the matrix"); down.find("the matrix") }
        assertEquals(4, offline.get())
    }

    @Test fun onlyHttpsCinemetaIsAsked() {
        suggest("the matrix")
        assertEquals(2, requests.size)
        assertTrue(requests.all { it.startsWith("https://v3-cinemeta.strem.io/catalog/") })
    }

    @Test fun aYearSaidAfterTheTitlePicksThatOne() {
        val items = listOf(TitleMatch("movie", "a", "Dune", 1984, null), TitleMatch("movie", "b", "Dune", 2021, null))
        assertEquals("b", TitleSearch.rank("dune 2021", items, emptyList()).first().id)
        assertEquals("1917" to null, TitleSearch.splitYear("1917"))
        // A number that is part of the title still finds that title first.
        val blade = listOf(TitleMatch("movie", "c", "Blade Runner", 1982, null), TitleMatch("movie", "d", "Blade Runner 2049", 2017, null))
        assertEquals("d", TitleSearch.rank("blade runner 2049", blade, emptyList()).first().id)
        assertEquals("Blade Runner" to 2049, TitleSearch.splitYear("Blade Runner 2049"))
    }
}
