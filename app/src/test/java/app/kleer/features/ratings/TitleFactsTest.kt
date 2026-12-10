package app.kleer.features.ratings

import app.kleer.features.SecretStore
import app.kleer.features.keys.KeyCheck
import app.kleer.features.keys.Service
import app.kleer.features.keys.ServiceAnswer
import app.kleer.features.keys.ServiceHttp
import app.kleer.features.keys.ServiceKeys
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

fun mdbFixture(name: String): String =
    requireNotNull(TitleFactsTest::class.java.getResource("/mdblist/$name")) { name }.readText()

class MdbListParserTest {
    @Test fun readsTheDocumentedAnswer() {
        val entry = MdbListParser.parse(mdbFixture("movie-jaws.json"))!!
        assertEquals(Ratings(imdb = 8.1f, tomatoes = 97, audience = 90, metacritic = 87), entry.ratings)
        assertEquals("PG", entry.certification)
        assertEquals(13, entry.ageRating)
        assertEquals(1975, entry.year)
    }

    @Test fun aTitleWithNoScoresStillHasItsCertification() {
        val entry = MdbListParser.parse(mdbFixture("movie-no-ratings.json"))!!
        assertTrue(entry.ratings.isEmpty)
        assertEquals("NR", entry.certification)
    }

    @Test fun oddValuesNullsAndUnknownSourcesAreReadDefensively() {
        val entry = MdbListParser.parse(mdbFixture("show-odd.json"))!!
        assertEquals("IMDb from its 0-100 score", 7.4f, entry.ratings.imdb)
        assertEquals("A percent in a string", 88, entry.ratings.tomatoes)
        assertEquals("A 0-10 value scaled", 72, entry.ratings.metacritic)
        assertNull(entry.ratings.audience)
        assertNull(entry.certification)
        assertNull(entry.ageRating)
        assertEquals(2024, entry.year)
    }

    @Test fun errorsAndGarbageAreNoAnswer() {
        assertNull(MdbListParser.parse(mdbFixture("error-limit.json")))
        assertNull(MdbListParser.parse("not json"))
        assertNull(MdbListParser.parse("[1,2]"))
        assertTrue(MdbListParser.parse("{\"title\":\"x\",\"ratings\":null}")!!.ratings.isEmpty)
    }

    @Test fun theLineWordsScoresPlainly() {
        val parts = ratingParts(Ratings(8.1f, 97, 90, 87), imdbShown = false)
        assertEquals("IMDb 8.1  ·  Rotten Tomatoes 97%  ·  Audience 90%  ·  Metacritic 87", ratingsText(parts))
        assertEquals("IMDb 8.1, Rotten Tomatoes critics 97 percent, Rotten Tomatoes audience 90 percent, Metacritic 87", ratingsSpoken(parts))
        assertEquals("The page's own IMDb rating is not repeated", "Rotten Tomatoes 97%", ratingsText(ratingParts(Ratings(8.1f, 97), imdbShown = true)))
    }
}

class TitleFactsTest {
    private val secrets = SecretStore.inMemory()
    private val keys = ServiceKeys(secrets)
    private val calls = AtomicInteger()
    private val urls = mutableListOf<String>()
    private var now = 1_765_000_000_000L // 2025-12-06
    private lateinit var dir: File
    private var answer: suspend (String) -> ServiceAnswer = { ServiceAnswer(200, mdbFixture("movie-jaws.json")) }

    @Before fun setUp() = runBlocking {
        dir = Files.createTempDirectory("facts").toFile()
        TitleFacts.resetForTests(dir)
        TitleFacts.clock = { now }
        TitleFacts.http = ServiceHttp { url, _ -> calls.incrementAndGet(); synchronized(urls) { urls += url }; answer(url) }
        keys.set(Service.MdbList, "test-key-0001")
        keys.state(Service.MdbList).filterNotNull().first { it.set }
        Unit
    }
    @After fun tearDown() { TitleFacts.resetForTests(); dir.deleteRecursively() }

    private fun lookup(type: String = "movie", id: String = "tt0073195") = runBlocking { TitleFacts.lookup(type, id, keys) }

    @Test fun asksWithOnlyTheIdAndTheKeyThenUsesTheCache() {
        assertEquals(97, lookup()!!.ratings.tomatoes)
        assertEquals(listOf("https://api.mdblist.com/imdb/movie/tt0073195?apikey=test-key-0001"), urls)
        assertEquals(97, lookup()!!.ratings.tomatoes)
        assertEquals(1, calls.get())
        assertEquals("PG", TitleFacts.certification("movie", "tt0073195"))
        assertEquals(KeyCheck.Accepted, keys.state(Service.MdbList).value!!.check)
    }

    @Test fun seriesAreAskedAsShowsByTheirSeriesId() {
        lookup("series", "tt0903747:1:2")
        assertEquals("https://api.mdblist.com/imdb/show/tt0903747?apikey=test-key-0001", urls.single())
        assertNull("Not an IMDb id: no lookup", lookup("movie", "kitsu:123"))
        assertEquals(1, calls.get())
    }

    @Test fun theDiskCacheOutlivesTheProcessAndExpires() {
        answer = { ServiceAnswer(200, mdbFixture("movie-jaws.json").replace("\"year\": 1975", "\"year\": 2025")) }
        lookup()
        TitleFacts.resetForTests(dir); TitleFacts.clock = { now }
        TitleFacts.http = ServiceHttp { _, _ -> calls.incrementAndGet(); answer("") }
        assertEquals("Read from disk, not asked", "PG", TitleFacts.certification("movie", "tt0073195"))
        assertEquals(97, lookup()!!.ratings.tomatoes)
        assertEquals(1, calls.get())
        now += TitleFacts.FreshMs + 1
        lookup()
        assertEquals("A week later it is asked again", 2, calls.get())
    }

    @Test fun olderTitlesAreKeptLonger() {
        lookup() // Jaws, 1975
        now += TitleFacts.FreshMs + 1
        lookup()
        assertEquals(1, calls.get())
        now += TitleFacts.OldTitleFreshMs
        lookup()
        assertEquals(2, calls.get())
    }

    @Test fun pagesOpenedTogetherShareOneLookup() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        answer = { gate.await(); ServiceAnswer(200, mdbFixture("movie-jaws.json")) }
        val first = async { TitleFacts.lookup("movie", "tt0073195", keys) }
        val second = async { TitleFacts.lookup("movie", "tt0073195", keys) }
        repeat(5) { yield() }
        gate.complete(Unit)
        assertEquals(first.await(), second.await())
        assertEquals(1, calls.get())
    }

    @Test fun aLimitStopsLookupsUntilTheNextDay() {
        answer = { ServiceAnswer(429, mdbFixture("error-limit.json")) }
        assertNull(lookup())
        assertTrue(TitleFacts.paused)
        assertNull(lookup("movie", "tt0111161"))
        assertEquals(1, calls.get())
        answer = { ServiceAnswer(200, mdbFixture("movie-jaws.json")) }
        now = TitleFacts.pauseAfterLimit(now, null)
        assertFalse(TitleFacts.paused)
        assertEquals(97, lookup()!!.ratings.tomatoes)
        assertEquals(2, calls.get())
    }

    @Test fun thePauseFollowsRetryAfterOrMidnightUtc() {
        assertEquals(1_000L + 3_600_000, TitleFacts.pauseAfterLimit(1_000L, 3_600))
        // 2025-12-06T05:46:40Z -> 2025-12-07T00:00:00Z
        assertEquals(1_765_065_600_000L, TitleFacts.pauseAfterLimit(1_765_000_000_000L, null))
    }

    @Test fun aRefusedKeyIsMarkedAndNotTriedAgain() = runBlocking {
        answer = { ServiceAnswer(401, "{\"error\":\"Invalid API key\"}") }
        assertNull(lookup())
        assertEquals(KeyCheck.NotAccepted, keys.state(Service.MdbList).value!!.check)
        assertNull(lookup("movie", "tt0111161"))
        assertEquals(1, calls.get())
    }

    @Test fun failuresAreSilentAndNotRemembered() {
        answer = { ServiceAnswer(0, null) }
        assertNull(lookup())
        answer = { ServiceAnswer(500, "oops") }
        assertNull(lookup())
        answer = { ServiceAnswer(200, mdbFixture("movie-jaws.json")) }
        assertEquals(97, lookup()!!.ratings.tomatoes)
        assertEquals(3, calls.get())
    }

    @Test fun anUnknownTitleIsRememberedAsNothing() {
        answer = { ServiceAnswer(404, "{\"error\":\"Not found\"}") }
        assertNull(lookup())
        assertNull(lookup())
        assertEquals(1, calls.get())
    }

    @Test fun withoutAKeyNothingIsAsked() = runBlocking {
        keys.clear(Service.MdbList)
        keys.state(Service.MdbList).filterNotNull().first { !it.set }
        assertNull(lookup())
        assertEquals(0, calls.get())
    }
}
