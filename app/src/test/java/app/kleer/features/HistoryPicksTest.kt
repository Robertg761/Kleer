package app.kleer.features

import app.kleer.core.CatalogRow
import app.kleer.core.LibraryEntry
import app.kleer.core.MediaItem
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

/** History rows' pure rules, on recorded Cinemeta answers (trimmed): seeds, ranking, exclusions, headings, cache. */
class HistoryPicksTest {
    companion object {
        private fun fixture(name: String) = Json.parseToJsonElement(
            HistoryPicksTest::class.java.classLoader!!.getResource("history/$name")!!.readText()) as JsonObject
        private fun item(json: JsonObject) = MediaItem((json["id"] as JsonPrimitive).content, (json["type"] as JsonPrimitive).content,
            (json["name"] as JsonPrimitive).content, (json["poster"] as? JsonPrimitive)?.contentOrNull, payload = json)
        val sciFi = (fixture("cinemeta-movie-top-scifi.json")["metas"] as JsonArray).map { item(it as JsonObject) }
        val action = (fixture("cinemeta-movie-top-action.json")["metas"] as JsonArray).map { item(it as JsonObject) }
        val matrix = item(fixture("cinemeta-meta-matrix.json")["meta"] as JsonObject)

        fun meta(id: String, type: String, name: String, vararg genres: String) = MediaItem(id, type, name, "https://p/$id.jpg",
            payload = buildJsonObject { put("id", id); put("type", type); put("name", name)
                put("genres", buildJsonArray { genres.forEach { add(JsonPrimitive(it)) } }) })
        fun shows(prefix: String, count: Int, vararg genres: String) = (1..count).map { meta("tt9$prefix%05d".format(it), "series", "Show $it", *genres) }
        fun entry(id: String, type: String, at: Long, watched: Boolean = false, position: Long = 0, duration: Long = 100, video: String? = null) =
            LibraryEntry(id, type, id, null, inLibrary = false, watched = watched, videoId = video, positionMs = position, durationMs = duration, modifiedAt = at)
    }

    /** Answers from the fixtures; counts every request. */
    class FixtureSource(private val metas: Map<String, MediaItem>, private val catalogs: Map<Pair<String, String>, List<MediaItem>>) : PickSource {
        var requests = 0
        override fun knows(id: String) = id.startsWith("tt")
        override suspend fun describe(type: String, id: String): MediaItem? { requests++; return metas[id] }
        override suspend fun popular(type: String, genre: String): List<MediaItem> { requests++; return catalogs[type to genre].orEmpty() }
    }

    @Test fun seedsAreTheNewestWellWatchedTitlesTheSourceKnows() {
        val library = listOf(
            entry("tt1", "movie", 10, watched = true),
            entry("tt2", "movie", 50, position = 20, duration = 100),          // a fifth in: not yet
            entry("tt3", "movie", 40, position = 70, duration = 100),          // past halfway
            entry("tt4", "series", 30, position = 5, video = "tt4:1:2"),        // an episode under way
            entry("local", "movie", 60, watched = true),                         // the source cannot describe it
            entry("tt5", "movie", 1, watched = true), entry("tt6", "movie", 2, watched = true))
        assertEquals(listOf("tt3", "tt4", "tt1", "tt6"), HistoryPicks.seeds(library) { it.startsWith("tt") }.map { it.id })
    }

    @Test fun rankingSharesGenresWithTheSeedLeavesOutItAndTheHistoryAndKeepsPopularityOrder() {
        val candidates = (sciFi + action)
        val picks = HistoryPicks.rank(matrix, candidates, excluded = setOf(sciFi.first { "Action" in it.genres }.id))
        assertTrue(picks.size >= HistoryPicks.MIN_TITLES)
        assertTrue(picks.size <= HistoryPicks.MAX_TITLES)
        assertTrue(picks.all { "Action" in it.genres && "Sci-Fi" in it.genres && it.type == "movie" })
        assertFalse(picks.any { it.id == matrix.id })
        assertFalse(picks.any { it.id == sciFi.first { t -> "Action" in t.genres }.id })
        assertEquals(picks.size, picks.distinctBy { it.id }.size)
        assertTrue(picks.all { it.rating == null || it.rating!! >= 5.5f })
    }

    @Test fun aSharedDirectorRanksAboveAnEquallyMatchedPopularTitle() {
        val seed = MediaItem("tt0", "movie", "Seed", "https://p", payload = buildJsonObject { put("id", "tt0"); put("type", "movie"); put("name", "Seed")
            put("genres", buildJsonArray { add(JsonPrimitive("Drama")) }); put("director", buildJsonArray { add(JsonPrimitive("Ann")) }) })
        val popular = meta("tt1", "movie", "Popular", "Drama")
        val same = MediaItem("tt2", "movie", "Same director", "https://p", payload = buildJsonObject { put("id", "tt2"); put("type", "movie"); put("name", "x")
            put("genres", buildJsonArray { add(JsonPrimitive("Drama")) }); put("director", buildJsonArray { add(JsonPrimitive("Ann")) }) })
        val series = meta("tt3", "series", "A series", "Drama")
        assertEquals(listOf("tt2", "tt1"), HistoryPicks.rank(seed, listOf(popular, same, series), emptySet()).map { it.id })
    }

    @Test fun buildMakesAFilmRowASeriesRowAndAGenreRowWithEveryTitleOnce() = runBlocking {
        val crime = shows("1", 30, "Crime", "Drama")
        val library = listOf(entry(matrix.id, "movie", 100, watched = true), entry("tt7000001", "series", 90, watched = true),
            entry("tt7000002", "movie", 80, watched = true), entry(sciFi[5].id, "movie", 70, watched = true))
        val source = FixtureSource(
            metas = mapOf(matrix.id to matrix, "tt7000001" to meta("tt7000001", "series", "A very long series name: the return of it", "Crime", "Drama"),
                "tt7000002" to meta("tt7000002", "movie", "Another", "Sci-Fi", "Thriller")),
            catalogs = mapOf(("movie" to "Action") to action, ("movie" to "Sci-Fi") to sciFi, ("series" to "Crime") to crime, ("series" to "Drama") to crime))
        val rows = HistoryPicks.build(library, source)
        assertEquals(listOf("Because you watched The Matrix", "Because you watched A very long series name", "More Sci-Fi"), rows.map { it.name })
        assertEquals(listOf("", "", "movie"), rows.map { it.type })
        assertEquals(HistoryPicks.Keys, rows.map { it.key })
        val all = rows.flatMap { it.items }.map { it.id }
        assertEquals(all.size, all.toSet().size)
        assertTrue(rows.all { it.items.size >= HistoryPicks.MIN_TITLES })
        assertTrue(library.none { it.id in all })
        assertTrue("a bounded number of requests, not ${source.requests}", source.requests <= HistoryPicks.MAX_SEEDS + HistoryPicks.MAX_CATALOGS)
    }

    @Test fun tooLittleHistoryOrTooFewMatchesGivesNoRows() = runBlocking {
        val source = FixtureSource(mapOf("tt1" to meta("tt1", "movie", "One", "Western")), mapOf(("movie" to "Western") to shows("2", 5, "Western")))
        assertEquals(emptyList<HistoryRow>(), HistoryPicks.build(emptyList(), source))
        assertEquals(emptyList<HistoryRow>(), HistoryPicks.build(listOf(entry("tt1", "movie", 1, watched = true)), source))
    }

    @Test fun headingsShortenLongNamesSensibly() {
        assertEquals("Because you watched Dune", HistoryPicks.heading("Dune"))
        assertEquals("Because you watched Star Wars", HistoryPicks.heading("Star Wars: Episode V - The Empire Strikes Back"))
        assertEquals("Because you watched The Assassination of Jesse…", HistoryPicks.heading("The Assassination of Jesse James by the Coward Robert Ford"))
    }

    @Test fun titlesKnownSinceTheBuildAreLeftOutAndAThinnedRowGoes() {
        val row = HistoryRow("history-watched-1", "x", "", shows("3", 9, "Drama"))
        assertEquals(1, HistoryPicks.fresh(listOf(row), emptySet()).size)
        assertEquals(0, HistoryPicks.fresh(listOf(row), setOf(row.items[0].id, row.items[1].id)).size)
    }

    @Test fun rowsGoAfterTheFirstAddonRowAndAreSpreadOut() {
        fun r(name: String) = CatalogRow(name, "a", "movie", name, name, emptyList(), false)
        val home = (1..6).map { r("a$it") }; val h = (1..3).map { r("h$it") }
        assertEquals(listOf("a1", "h1", "a2", "a3", "h2", "a4", "a5", "h3", "a6"), HistoryPicks.place(home, h).map { it.key })
        assertEquals(listOf("a1", "h1", "h2"), HistoryPicks.place(listOf(r("a1")), h.take(2)).map { it.key })
        assertSame(home, HistoryPicks.place(home, emptyList()))
        assertEquals(emptyList<CatalogRow>(), HistoryPicks.place(emptyList(), h))
    }

    @Test fun cacheRoundTripsExpiresAndIsKeptPerProfile() {
        val cache = HistoryCache(1_000, "a+,b", listOf(HistoryRow("history-genre", "More Drama", "movie", shows("4", 8, "Drama"))))
        val back = HistoryCache.decode(cache.encode())!!
        assertEquals(cache.builtAt, back.builtAt); assertEquals(cache.signature, back.signature)
        assertEquals(cache.rows.single().items.map { it.id to it.poster }, back.rows.single().items.map { it.id to it.poster })
        assertFalse(cache.stale(1_000 + HistoryPicks.REFRESH_MS - 1, "a+,b"))
        assertTrue(cache.stale(1_000 + HistoryPicks.REFRESH_MS, "a+,b"))
        assertTrue("a newly finished title refreshes", cache.stale(2_000, "a+,b+"))
        assertTrue("a clock set back refreshes", cache.stale(10, "a+,b"))
        assertNull(HistoryCache.decode("not json"))
        val dir = Files.createTempDirectory("history").toFile()
        try {
            val store = HistoryRowsStore(dir)
            store.write("profile-a", cache)
            assertEquals("More Drama", store.read("profile-a")!!.rows.single().name)
            assertNull(store.read("profile-b"))
            assertNull(store.read("guest"))
        } finally { dir.deleteRecursively() }
    }

    @Test fun theSignatureChangesWhenATitleIsFinished() {
        val before = listOf(entry("tt1", "movie", 2, position = 60), entry("tt2", "movie", 1, watched = true))
        val after = listOf(entry("tt1", "movie", 3, watched = true), entry("tt2", "movie", 1, watched = true))
        assertNotEquals(HistoryPicks.signature(before), HistoryPicks.signature(after))
        assertEquals(HistoryPicks.signature(after), HistoryPicks.signature(after.reversed()))
    }

}
