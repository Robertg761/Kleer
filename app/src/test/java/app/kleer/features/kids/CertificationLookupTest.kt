package app.kleer.features.kids

import app.kleer.core.MediaItem
import app.kleer.features.SecretStore
import app.kleer.features.keys.KeyCheck
import app.kleer.features.keys.Service
import app.kleer.features.keys.ServiceAnswer
import app.kleer.features.keys.ServiceKeys
import app.kleer.features.ratings.TitleFacts
import app.kleer.settings.AppSettings
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The batch lookup against a recorded (trimmed) MDBList batch answer, and the kids filter built on it. */
class CertificationLookupTest {
    /** Trimmed from MDBList's documented `POST /imdb/movie` answer: an array of items with `ids.imdb` and `certification`. */
    private val fixture = """[
      {"id":1,"title":"Toy Story","year":1995,"ids":{"imdb":"tt0114709","tmdb":862},"type":"movie","certification":"G","age_rating":0},
      {"id":2,"title":"Jaws","year":1975,"ids":{"imdb":"tt0073195","tmdb":578},"type":"movie","certification":"PG","age_rating":12},
      {"id":3,"title":"Alien","year":1979,"ids":{"imdb":"tt0078748"},"type":"movie","certification":"R"},
      {"id":4,"title":"Unrated thing","year":1934,"ids":{"imdb":"tt0025100"},"type":"movie","certification":"NR","age_rating":null},
      {"id":5,"title":"No cert","ids":{"imdb":"tt0000005"},"type":"movie","certification":null}
    ]"""
    private val asked = mutableListOf<Pair<String, List<String>>>()
    private var status = 200
    private var now = 1_800_000_000_000L
    private val http = BatchHttp { url, json ->
        asked += url to Json.parseToJsonElement(json).jsonObject["ids"]!!.jsonArray.map { it.jsonPrimitive.content }
        ServiceAnswer(status, if (status == 200) fixture else """{"error":"Daily API limit exceeded!"}""")
    }
    private lateinit var keys: ServiceKeys
    private val dir = Files.createTempDirectory("certs").toFile()

    @Before fun setUp() = runBlocking {
        TitleFacts.resetForTests()
        keys = ServiceKeys.of(SecretStore.inMemory()); keys.set(Service.MdbList, "test-key-0000")
    }
    @After fun tearDown() { TitleFacts.resetForTests(); dir.deleteRecursively() }

    private fun lookup() = CertificationLookup(dir, keys, http) { now }
    private val ids = listOf("tt0114709", "tt0073195", "tt0078748", "tt0025100", "tt0000005", "tt9999999")

    @Test fun certificationsReadFromTheDiskAtStartRefilterWithoutAskingAgain() = runBlocking {
        lookup().request(ids.map { "movie" to it })
        assertEquals(1, asked.size)
        // A new start: nothing in memory, so the filter hides the title and asks; the disk has the answer.
        val restarted = lookup()
        assertNull(restarted.known("movie", "tt0114709"))
        val told = kotlinx.coroutines.CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { restarted.changes.first(); told.complete(Unit) }
        restarted.request(listOf("movie" to "tt0114709"))
        withTimeout(2_000) { told.await() }
        scope.cancel()
        assertEquals(1, asked.size)
        assertEquals("G", restarted.known("movie", "tt0114709")!!.value)
    }

    @Test fun oneRequestAnswersEveryTitleAndIsKeptOnDisk() = runBlocking {
        val l = lookup()
        l.request(ids.map { "movie" to it })
        assertEquals(1, asked.size)
        assertTrue(asked[0].first.startsWith("https://api.mdblist.com/imdb/movie?apikey="))
        assertEquals(ids, asked[0].second)
        assertEquals("G", l.known("movie", "tt0114709")!!.value)
        assertEquals("NR", l.known("movie", "tt0025100")!!.value)
        assertNull("answered without one", l.known("movie", "tt0000005")!!.value)
        assertNull("not in the answer: known as none", l.known("movie", "tt9999999")!!.value)
        assertNull("never asked", l.known("movie", "tt1234567"))
        // Asked again: nothing is sent. A new lookup reads the disk.
        l.request(ids.map { "movie" to it }); assertEquals(1, asked.size)
        val again = lookup(); again.request(ids.map { "movie" to it })
        assertEquals(1, asked.size); assertEquals("PG", again.known("movie", "tt0073195")!!.value)
        // Unknown answers are asked again after a week; certifications are kept for 90 days.
        now += CertificationLookup.UnknownMs + 1
        lookup().request(ids.map { "movie" to it })
        assertEquals(listOf("tt0000005", "tt9999999"), asked[1].second)
    }

    @Test fun moviesAndShowsGoSeparatelyAndBatchesHoldTwoHundred() = runBlocking {
        val l = lookup()
        l.request((1..250).map { "movie" to "tt%07d".format(it) } + ("series" to "tt0903747"))
        assertEquals(listOf(200, 50, 1), asked.map { it.second.size })
        assertTrue(asked[2].first.startsWith("https://api.mdblist.com/imdb/show?"))
    }

    @Test fun aLimitAnswerStopsAskingUntilTomorrow() = runBlocking {
        status = 429
        val l = lookup()
        l.request(listOf("movie" to "tt0114709")); l.request(listOf("movie" to "tt0073195"))
        assertEquals(1, asked.size)
        status = 200; now += 24L * 60 * 60 * 1000
        l.request(listOf("movie" to "tt0073195")); assertEquals(2, asked.size)
    }

    @Test fun theDailyBudgetIsNeverExceeded() = runBlocking {
        val l = lookup()
        repeat(CertificationLookup.DailyRequests + 5) { i -> l.request(listOf("movie" to "tt%07d".format(1_000_000 + i))) }
        assertEquals(CertificationLookup.DailyRequests, asked.size)
    }

    @Test fun withoutAKeyOrWithARefusedKeyNothingIsAsked() = runBlocking {
        keys.clear(Service.MdbList)
        lookup().request(listOf("movie" to "tt0114709")); assertEquals(0, asked.size)
        keys.set(Service.MdbList, "test-key-0000"); status = 401
        lookup().request(listOf("movie" to "tt0114709"))
        assertEquals(KeyCheck.NotAccepted, keys.state(Service.MdbList).value!!.check)
    }

    private fun item(id: String, type: String = "movie") = MediaItem(id, type, id, null, null, emptyList(), JsonObject(emptyMap()))

    @Test fun theKidsFilterStartsHidingAndHidesUnknownAndAboveTheLimit() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val settings = AppSettings.inMemory()
            val profile = MutableStateFlow("kid")
            val filter = KidsFilter.live(settings, profile, lookup(), scope)
            // Before anything is read: active and hiding everything.
            assertTrue(filter.active.value)
            settings.set(ProfileGuard.kidsKey("kid"), true); settings.set(ProfileGuard.limitKey("kid"), KidsLimit.Kids.ordinal)
            // Unknown titles are hidden, and asked for in one batch a moment after a list draws.
            val row = listOf("tt0114709", "tt0073195", "tt0078748", "tt0025100")
            withTimeout(5_000) { while (asked.isEmpty()) { row.forEach { assertTrue(filter.hides(item(it))) }; delay(20) } }
            assertEquals(row, asked.single().second)
            withTimeout(5_000) { while (filter.hides(item("tt0114709"))) delay(10) }
            assertFalse("G", filter.hides(item("tt0114709")))
            assertFalse("PG", filter.hides(item("tt0073195")))
            assertTrue("R is above Kids", filter.hides(item("tt0078748")))
            assertTrue("NR is unknown", filter.hides(item("tt0025100")))
            assertTrue("not an IMDb id: never known", filter.hides(item("kitsu:1")))
            // Another profile, not kids: the filter switches off.
            profile.value = "adult"
            withTimeout(5_000) { filter.active.first { !it } }
            assertFalse(filter.hides(item("tt0078748")))
        } finally { scope.cancel() }
    }

    @Test fun titleRequestsFromOutsideAreRefusedInAKidsProfile() = runBlocking {
        val settings = AppSettings.inMemory()
        val l = lookup(); l.request(listOf("movie" to "tt0114709", "movie" to "tt0078748"))
        var profile = "adult"
        KidsGate.install(settings, { profile }, l)
        try {
            assertNull(KidsGate.refusal("movie", "tt0078748"))
            settings.set(ProfileGuard.kidsKey("kid"), true); settings.set(ProfileGuard.limitKey("kid"), KidsLimit.LittleKids.ordinal)
            profile = "kid"
            assertNull(KidsGate.refusal("movie", "tt0114709"))
            assertEquals(KidsGate.Refusal, KidsGate.refusal("movie", "tt0078748"))
            assertEquals("unknown", KidsGate.Refusal, KidsGate.refusal("series", "tt0903747"))
            assertTrue(KidsGate.refuses("movie", "tt0078748"))
        } finally { KidsGate.install(null, { "guest" }, null) }
    }

    @Test fun aKidsProfileRefusesPhoneCommandsImportsAndLibraryTitlesItMayNotOpen() = runBlocking {
        val settings = AppSettings.inMemory()
        val l = lookup(); l.request(listOf("movie" to "tt0114709", "movie" to "tt0078748"))
        var profile = "adult"
        KidsGate.install(settings, { profile }, l)
        try {
            val gate = app.kleer.features.TvLinkCommands.commandGate
            val alien = app.kleer.features.TvCommand.Play("movie", "tt0078748", null)
            val toyStory = app.kleer.features.TvCommand.Play("movie", "tt0114709", null)
            assertNull("an adult profile takes any command", gate(alien))
            assertFalse(KidsGate.kidsNow()); assertFalse(KidsGate.refusesTool())
            settings.set(ProfileGuard.kidsKey("kid"), true); settings.set(ProfileGuard.limitKey("kid"), KidsLimit.LittleKids.ordinal)
            profile = "kid"
            // Play on TV: refused before anything opens, and an allowed title cannot carry another title's video.
            assertEquals(app.kleer.features.TvReply(false, KidsGate.Refusal), gate(alien))
            assertEquals(app.kleer.features.TvReply(false, KidsGate.Refusal), gate(app.kleer.features.TvCommand.Open("movie", "tt0078748")))
            assertNull(gate(toyStory))
            assertEquals(app.kleer.features.TvReply(false, KidsGate.Refusal), gate(toyStory.copy(videoId = "tt0078748")))
            assertNull(gate(app.kleer.features.TvCommand.Search("alien", done = true)))
            assertTrue(KidsGate.videoBelongs("tt1", "tt1:2:3")); assertFalse(KidsGate.videoBelongs("tt1", "tt12"))
            // Imports, addons and the account are closed.
            assertTrue(KidsGate.kidsNow()); assertTrue(KidsGate.refusesTool())
            // Continue watching and Library keep only what may open (an import has no rating).
            fun entry(type: String, id: String) = app.kleer.core.LibraryEntry(id, type, id, null, true, false, null, 1, 10)
            val state = app.kleer.browse.BrowseUiState(library = listOf(entry("movie", "tt0114709"), entry("movie", "tt0078748"),
                entry("series", "tt0903747"), entry("other", "kleer-import:x")))
            assertEquals(listOf("tt0114709"), KidsGate.library(state, 0).library.map { it.id })
            profile = "adult"
            assertEquals(4, KidsGate.library(state, 0).library.size)
        } finally { KidsGate.install(null, { "guest" }, null) }
        assertNull(app.kleer.features.TvLinkCommands.commandGate(app.kleer.features.TvCommand.Play("movie", "tt0078748", null)))
    }

    /**
     * Final review: the surfaces that list titles outside the browse lists. A kids profile never sees the Real-Debrid
     * section (its files carry no rating), sees and plays only the phone's downloads it may open (downloads belong to the
     * phone, so a parent's film is there too), and a film's series shelf shows only the films it may open.
     */
    @Test fun aKidsProfileSeesNoRealDebridAndOnlyTheDownloadsAndSeriesFilmsItMayOpen() = runBlocking {
        val settings = AppSettings.inMemory()
        val l = lookup(); l.request(listOf("movie" to "tt0114709", "movie" to "tt0078748"))
        var profile = "adult"
        KidsGate.install(settings, { profile }, l)
        try {
            fun download(id: String) = app.kleer.features.DownloadRecord(id, "movie", id, id, id, null, null, "$id.mkv", -1,
                app.kleer.features.DownloadState.Done)
            val downloads = listOf(download("tt0114709"), download("tt0078748"))
            val series = app.kleer.features.series.FilmSeriesAnswer("Films", listOf(
                app.kleer.features.series.CollectionPart(1, "Toy Story", "1995-11-22", "tt0114709"),
                app.kleer.features.series.CollectionPart(2, "Alien", "1979-05-25", "tt0078748"),
                app.kleer.features.series.CollectionPart(3, "Unknown", "2001-01-01", "tt0000005")))
            fun shelf(current: String) = app.kleer.features.series.FilmSeriesShelf.shelfOf(series, current, current) { KidsGate.shows("movie", it) }
                .cards.map { it.id }
            assertTrue(app.kleer.features.RealDebridSection.allowed(profile))
            assertEquals(2, KidsGate.downloads(downloads).size)
            assertEquals(listOf("tt0114709", "tt0078748", "tt0000005"), shelf("tt0114709"))
            settings.set(ProfileGuard.kidsKey("kid"), true); settings.set(ProfileGuard.limitKey("kid"), KidsLimit.LittleKids.ordinal)
            profile = "kid"
            assertFalse("no Real-Debrid in a kids profile", app.kleer.features.RealDebridSection.allowed(profile))
            assertEquals(listOf("tt0114709"), KidsGate.downloads(downloads).map { it.metaId })
            assertEquals(listOf("tt0114709"), shelf("tt0114709"))
        } finally { KidsGate.install(null, { "guest" }, null) }
        assertTrue(app.kleer.features.RealDebridSection.allowed("kid"))
    }

    @Test fun beforeTheSettingsAreReadEveryTitleAndToolIsRefused() = runBlocking {
        val never = AppSettings(app.kleer.settings.MemoryDataStore(), CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).also { it.cancel() })
        assertFalse(never.loaded.value)
        KidsGate.install(never, { "adult" }, lookup())
        try {
            assertEquals(KidsGate.Starting, KidsGate.refusal("movie", "tt0114709"))
            assertTrue(KidsGate.kidsNow())
            assertTrue(KidsGate.refusesTool())
        } finally { KidsGate.install(null, { "guest" }, null) }
    }
}
