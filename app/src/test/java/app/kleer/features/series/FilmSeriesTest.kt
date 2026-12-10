package app.kleer.features.series

import app.kleer.features.SecretStore
import app.kleer.features.keys.KeyCheck
import app.kleer.features.keys.KeyChecker
import app.kleer.features.keys.Service
import app.kleer.features.keys.ServiceKeys
import java.nio.file.Files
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

class TmdbParserTest {
    @Test fun findGivesTheMovieId() {
        assertEquals(155L, TmdbParser.findMovieId(tmdbFixture("find-dark-knight.json")))
        assertNull(TmdbParser.findMovieId(tmdbFixture("find-nothing.json")))
    }

    @Test fun movieGivesItsCollectionAndImdbId() {
        assertEquals(263L to "The Dark Knight Collection", TmdbParser.movieCollection(tmdbFixture("movie-dark-knight.json")))
        assertNull(TmdbParser.movieCollection(tmdbFixture("movie-no-collection.json")))
        assertEquals("tt0468569", TmdbParser.imdbId(tmdbFixture("movie-dark-knight.json")))
    }

    @Test fun collectionReadsTitleOrNameAndDropsBadDates() {
        val c = TmdbParser.collection(tmdbFixture("collection-dark-knight.json"))!!
        assertEquals(263L, c.id); assertEquals("The Dark Knight Collection", c.name)
        assertEquals(listOf("The Dark Knight", "The Dark Knight Rises", "Batman Begins", "The Dark Knight Returns Again"), c.parts.map { it.title })
        assertNull(c.parts.last().releaseDate)
        assertEquals(2005, c.parts[2].year)
    }

    @Test fun externalIdsGiveTheImdbId() {
        assertEquals("tt0372784", TmdbParser.imdbId(tmdbFixture("external-ids-272.json")))
        assertNull(TmdbParser.imdbId("{\"imdb_id\":null}"))
        assertNull(TmdbParser.imdbId("{\"imdb_id\":\"\"}"))
    }

    @Test fun garbageIsNoAnswer() {
        for (bad in listOf("", "not json", "[1]", "{\"movie_results\":\"x\"}", "{\"id\":\"263\",\"name\":1}")) {
            assertNull(TmdbParser.findMovieId(bad)); assertNull(TmdbParser.movieCollection(bad))
            assertNull(TmdbParser.collection(bad)); assertNull(TmdbParser.imdbId(bad))
        }
    }

    @Test fun watchingOrderIsReleaseOrderAndLeavesOutWhatIsNotOut() {
        val parts = listOf(CollectionPart(3, "C", "2012-07-17"), CollectionPart(1, "A", "2005-06-10"),
            CollectionPart(9, "Soon", "2027-05-01"), CollectionPart(8, "Undated", null), CollectionPart(2, "B", "2008-07-16"))
        assertEquals(listOf("A", "B", "C"), TmdbParser.watchingOrder(parts, "2026-12-10").map { it.title })
        assertEquals(listOf("A", "B", "C", "Soon"), TmdbParser.watchingOrder(parts, "2027-05-01").map { it.title })
    }

    @Test fun keyShapes() {
        assertFalse(KeyChecker.looksLikeBearer("0123456789abcdef0123456789abcdef"))
        assertTrue(KeyChecker.looksLikeBearer("eyJhbGciOiJIUzI1NiJ9." + "a".repeat(120) + ".sig"))
    }
}

class FilmSeriesTest {
    private val secrets = SecretStore.inMemory()
    private val keys = ServiceKeys.of(secrets)
    private val tmdb = TmdbStandIn()
    private var now = java.time.Instant.parse("2026-12-10T12:00:00Z").toEpochMilli()
    private val dir = Files.createTempDirectory("film-series").toFile()

    @Before fun setUp() { FilmSeries.resetForTests(dir); FilmSeries.http = tmdb; FilmSeries.clock = { now } }
    @After fun tearDown() { FilmSeries.resetForTests(); dir.deleteRecursively() }

    private fun setKey(key: String = "0123456789abcdef0123456789abcdef") = runBlocking {
        keys.set(Service.Tmdb, key); keys.state(Service.Tmdb).filterNotNull().first { it.set }
    }

    @Test fun aFilmsSeriesInWatchingOrderWithTwoPlusNRequests() = runBlocking {
        setKey()
        val answer = FilmSeries.lookup("tt0468569", keys)!!
        assertEquals("The Dark Knight Collection", answer.name)
        assertEquals(listOf("tt0372784", "tt0468569", "tt1345836"), answer.films.map { it.imdbId })
        assertEquals(listOf("Batman Begins", "The Dark Knight", "The Dark Knight Rises"), answer.films.map { it.title })
        // find, movie, collection, then the ids of the two other released films (the unreleased one is never asked).
        assertEquals(listOf("/find/tt0468569?external_source=imdb_id", "/movie/155", "/collection/263"), tmdb.asked.take(3))
        assertEquals(setOf("/movie/272/external_ids", "/movie/49026/external_ids"), tmdb.asked.drop(3).toSet())
        assertEquals(5, tmdb.asked.size)
        assertEquals(KeyCheck.Accepted, keys.state(Service.Tmdb).value!!.check)
    }

    @Test fun onlyTheIdsAndTheKeyAreSentAndABearerTokenGoesInTheHeader() = runBlocking {
        setKey("eyJhbGciOiJIUzI1NiJ9." + "a".repeat(120) + ".sig")
        FilmSeries.lookup("tt0468569", keys)
        assertTrue(tmdb.headers.all { it["Authorization"]!!.startsWith("Bearer eyJ") })
        assertTrue(tmdb.asked.all { !it.contains("api_key") })
    }

    @Test fun theNextFilmAndASecondRunAskNothing() = runBlocking {
        setKey()
        FilmSeries.lookup("tt0468569", keys)
        tmdb.asked.clear()
        assertEquals(3, FilmSeries.peek("tt1345836")!!.films.size)
        assertEquals(3, FilmSeries.lookup("tt1345836", keys)!!.films.size)
        // A new process: from disk.
        FilmSeries.resetForTests(dir); FilmSeries.http = tmdb; FilmSeries.clock = { now }
        assertNull(FilmSeries.peek("tt0372784"))
        assertEquals("The Dark Knight Collection", FilmSeries.lookup("tt0372784", keys)!!.name)
        assertTrue(tmdb.asked.toString(), tmdb.asked.isEmpty())
        // After 30 days it is asked again.
        now += FilmSeries.FreshMs + 1
        FilmSeries.resetForTests(dir); FilmSeries.http = tmdb; FilmSeries.clock = { now }
        FilmSeries.lookup("tt0372784", keys)
        assertTrue(tmdb.asked.isNotEmpty())
    }

    @Test fun aFilmWithoutACollectionIsRememberedAsNone() = runBlocking {
        setKey()
        assertNull(FilmSeries.lookup("tt0137523", keys))
        assertEquals(listOf("/find/tt0137523?external_source=imdb_id", "/movie/550"), tmdb.asked.toList())
        tmdb.asked.clear()
        assertNull(FilmSeries.lookup("tt0137523", keys))
        assertTrue(tmdb.asked.isEmpty())
    }

    @Test fun twoPagesShareOneLookup() = runBlocking {
        setKey()
        val release = CompletableDeferred<Unit>()
        tmdb.gate = { release.await() }
        val a = async { FilmSeries.lookup("tt0468569", keys) }
        val b = async { FilmSeries.lookup("tt0468569", keys) }
        repeat(20) { yield() }; Thread.sleep(100)
        release.complete(Unit)
        assertEquals(a.await(), b.await())
        assertEquals(5, tmdb.asked.size)
    }

    @Test fun noKeyAsksNothing() = runBlocking {
        assertNull(FilmSeries.lookup("tt0468569", keys))
        assertTrue(tmdb.asked.isEmpty())
    }

    @Test fun a401MarksTheKeyAndA429PausesSilently() = runBlocking {
        setKey()
        tmdb.status = 429
        assertNull(FilmSeries.lookup("tt0468569", keys))
        assertEquals(1, tmdb.asked.size)
        assertNull(FilmSeries.lookup("tt0468569", keys))
        assertEquals("paused: nothing asked", 1, tmdb.asked.size)
        now += 31_000
        tmdb.status = 401
        assertNull(FilmSeries.lookup("tt0468569", keys))
        assertEquals(KeyCheck.NotAccepted, keys.state(Service.Tmdb).value!!.check)
        tmdb.asked.clear()
        assertNull(FilmSeries.lookup("tt0468569", keys))
        assertTrue(tmdb.asked.isEmpty())
    }

    @Test fun failuresAreSilentAndNotRemembered() = runBlocking {
        setKey()
        tmdb.status = 500
        assertNull(FilmSeries.lookup("tt0468569", keys))
        tmdb.status = null
        assertEquals(3, FilmSeries.lookup("tt0468569", keys)!!.films.size)
    }
}
