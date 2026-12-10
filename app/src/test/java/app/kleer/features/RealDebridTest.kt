package app.kleer.features

import java.io.IOException
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

/** "Your Real-Debrid files": finding the key, reading the API's answers, naming and ordering files, the local resume. */
class RealDebridTest {
    private val key = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789abcdefghijklmnop" // a made-up token of the documented shape

    // ---- the key ----

    @Test fun theKeyIsReadFromTheCometLinkKleerBuilds() {
        val url = app.kleer.addons.CometSetup.manifestUrl(key)
        assertEquals(key, RealDebridKey.fromAddonUrl(url))
        assertEquals(key, RealDebridKey.fromAddonUrl(url.replace("/manifest.json", "/configure")))
    }

    @Test fun theKeyIsReadFromAnOlderCometConfigAndATorrentioLink() {
        val older = Base64.getEncoder().encodeToString("{\"debridService\":\"realdebrid\",\"debridApiKey\":\"$key\"}".toByteArray())
        assertEquals(key, RealDebridKey.fromAddonUrl("https://comet.example.org/$older/manifest.json"))
        assertEquals(key, RealDebridKey.fromAddonUrl("https://torrentio.strem.fun/sort=qualitysize|realdebrid=$key|qualityfilter=480p/manifest.json"))
        assertEquals(key, RealDebridKey.fromAddonUrl("https://torrentio.strem.fun/realdebrid=$key/configure"))
        assertEquals(key, RealDebridKey.fromAddonUrl("https://torrentio.strem.fun/sort=size%7Crealdebrid=$key/manifest.json"))
    }

    @Test fun otherServicesAndOtherShapesGiveNoKey() {
        val other = Base64.getEncoder().encodeToString("{\"debridServices\":[{\"service\":\"alldebrid\",\"apiKey\":\"$key\"}]}".toByteArray())
        assertNull(RealDebridKey.fromAddonUrl("https://comet.example.org/$other/manifest.json"))
        assertNull(RealDebridKey.fromAddonUrl("https://torrentio.strem.fun/alldebrid=$key/manifest.json"))
        assertNull(RealDebridKey.fromAddonUrl("https://torrentio.strem.fun/realdebrid=short/manifest.json"))
        assertNull(RealDebridKey.fromAddonUrl("https://v3-cinemeta.strem.io/manifest.json"))
        assertNull(RealDebridKey.discover(emptyList()))
        assertEquals(key, RealDebridKey.discover(listOf("https://v3-cinemeta.strem.io/manifest.json", app.kleer.addons.CometSetup.manifestUrl(key))))
    }

    @Test fun aPastedKeyIsTrimmedAndShownByItsLastFour() {
        assertEquals(key, RealDebridKey.normalize("  $key\n"))
        assertNull(RealDebridKey.normalize("not a key!"))
        assertEquals("•••• mnop", RealDebridKey.masked(key))
    }

    // ---- the API (fixtures in the documented shapes, https://api.real-debrid.com/) ----

    private val torrents = """[
      {"id":"AAA","filename":"Show.S01.1080p.WEB-DL","hash":"h1","bytes":12000000000,"host":"real-debrid.com","split":2000,"progress":100,"status":"downloaded","added":"2026-12-01T10:00:00.000Z","links":["https://real-debrid.com/d/one","https://real-debrid.com/d/two"],"ended":"2026-12-01T10:05:00.000Z"},
      {"id":"BBB","filename":"Film.2021.2160p.HDR.mkv","hash":"h2","bytes":30000000000,"host":"real-debrid.com","split":2000,"progress":100,"status":"downloaded","added":"2026-12-05T10:00:00.000Z","links":["https://real-debrid.com/d/three"]},
      {"id":"CCC","filename":"Still.Coming.mkv","hash":"h3","bytes":1,"host":"real-debrid.com","split":2000,"progress":12,"status":"downloading","added":"2026-12-06T10:00:00.000Z","links":[],"speed":1000,"seeders":3}
    ]"""
    private val info = """{"id":"AAA","filename":"Show.S01.1080p.WEB-DL","original_filename":"Show.S01.1080p.WEB-DL","hash":"h1","bytes":12000000000,
      "original_bytes":12000000000,"host":"real-debrid.com","split":2000,"progress":100,"status":"downloaded","added":"2026-12-01T10:00:00.000Z",
      "files":[{"id":1,"path":"/Show.S01E10.1080p.WEB-DL.mkv","bytes":1500000000,"selected":1},
               {"id":2,"path":"/Sample/sample-show.mkv","bytes":40000000,"selected":0},
               {"id":3,"path":"/Show.S01E02.1080p.WEB-DL.mkv","bytes":1400000000,"selected":1},
               {"id":4,"path":"/Show.nfo","bytes":2000,"selected":0}],
      "links":["https://real-debrid.com/d/one","https://real-debrid.com/d/two"],"ended":"2026-12-01T10:05:00.000Z"}"""
    private val unrestricted = """{"id":"X1","filename":"Show.S01E02.1080p.WEB-DL.mkv","mimeType":"video/x-matroska","filesize":1400000000,
      "link":"https://real-debrid.com/d/two","host":"real-debrid.com","chunks":32,"crc":1,"download":"https://abc.download.real-debrid.com/d/X1/Show.S01E02.1080p.WEB-DL.mkv","streamable":1}"""

    @Test fun readyTorrentsAreTheDownloadedOnesNewestFirst() {
        val list = RealDebridApi(key, { _, _, _, _ -> 200 to torrents }).readyTorrents()
        assertEquals(listOf("BBB", "AAA"), list.map { it.id })
        assertEquals(emptyList<String>(), RealDebridApi(key, { _, _, _, _ -> 204 to "" }).readyTorrents().map { it.id })
    }

    @Test fun aPackOpensToItsVideoFilesInNaturalOrderEachWithItsLink() {
        val parsed = RealDebridApi.parseInfo(info)
        val files = RealDebridFiles.playable(parsed)
        assertEquals(listOf(3, 1), files.map { it.id })
        assertEquals("https://real-debrid.com/d/two", files[0].link)   // links follow the selected files in order
        assertEquals("https://real-debrid.com/d/one", files[1].link)
    }

    @Test fun unrestrictGivesTheDirectLinkAndSendsOnlyTheLinkAndTheToken() {
        var seen: Triple<String, String, Map<String, String>>? = null
        val api = RealDebridApi(key, { method, url, token, form -> assertEquals(key, token); seen = Triple(method, url, form); 200 to unrestricted })
        assertEquals("https://abc.download.real-debrid.com/d/X1/Show.S01E02.1080p.WEB-DL.mkv", api.unrestrict("https://real-debrid.com/d/two"))
        assertEquals(Triple("POST", "https://api.real-debrid.com/rest/1.0/unrestrict/link", mapOf("link" to "https://real-debrid.com/d/two")), seen)
    }

    @Test fun filesGetLinksOnlyWhenThereIsOneLinkPerSelectedFile() {
        val packed = info.replace("""["https://real-debrid.com/d/one","https://real-debrid.com/d/two"]""", """["https://real-debrid.com/d/rar"]""")
        val files = RealDebridFiles.playable(RealDebridApi.parseInfo(packed))
        assertEquals("both are listed, as unplayable", listOf(3, 1), files.map { it.id })
        assertTrue(files.all { it.link == null })
    }

    @Test fun moreThan500TorrentsArePaged() {
        val asked = mutableListOf<String>()
        fun page(from: Int, count: Int) = (from until from + count).joinToString(",", "[", "]") {
            """{"id":"T$it","filename":"F$it","bytes":1,"status":"downloaded","added":"2026-01-01T00:00:00.000Z"}""" }
        val api = RealDebridApi(key, { _, url, _, _ -> asked += url.removePrefix(RealDebridApi.BASE)
            200 to if (url.contains("page=2")) page(500, 20) else page(0, 500) })
        assertEquals(520, api.readyTorrents().size)
        assertEquals(listOf("torrents?limit=500", "torrents?limit=500&page=2"), asked)
    }

    @Test fun theListsAreForgottenWhenTheKeyChanges() = kotlinx.coroutines.runBlocking {
        val tokens = mutableListOf<String>()
        val library = RealDebridLibrary({ t -> RealDebridApi(t, { _, _, token, _ -> tokens += token; 200 to torrents }) }, kotlinx.coroutines.Dispatchers.Unconfined)
        library.load(key)
        library.load(key)
        assertEquals("the same key uses the list in memory", 1, tokens.size)
        library.load(key.reversed())
        assertEquals("another key asks again", 2, tokens.size)
        assertEquals(key.reversed(), tokens.last())
    }

    @Test fun aLinkForAnotherFileIsNotPlayedAndNoFailureEscapes() = kotlinx.coroutines.runBlocking {
        val file = RealDebridFiles.playable(RealDebridApi.parseInfo(info)).first { it.id == 1 }  // E10, not E02
        val library = RealDebridLibrary({ t -> RealDebridApi(t, { _, _, _, _ -> 200 to unrestricted }) }, kotlinx.coroutines.Dispatchers.Unconfined)
        assertTrue(library.link(key, file).exceptionOrNull() is RealDebridLibrary.WrongFile)
        val crashing = RealDebridLibrary({ _ -> throw IllegalStateException("boom") }, kotlinx.coroutines.Dispatchers.Unconfined)
        assertTrue(crashing.link(key, file).isFailure)
    }

    private fun problem(code: Int, body: String, transport: RealDebridTransport? = null): RealDebridProblem? = try {
        RealDebridApi(key, transport ?: RealDebridTransport { _, _, _, _ -> code to body }).readyTorrents(); null
    } catch (e: RealDebridException) { e.problem }

    @Test fun errorsAreTold() {
        assertEquals(RealDebridProblem.BadKey, problem(401, """{"error":"bad_token","error_code":8}"""))
        // A 403 is not always the key (an account that is not premium, a blocked address): it is not blamed on it.
        assertEquals(RealDebridProblem.Refused, problem(403, """{"error":"permission_denied","error_code":9}"""))
        assertEquals(RealDebridProblem.RateLimited, problem(429, """{"error":"too_many_requests","error_code":34}"""))
        assertEquals(RealDebridProblem.Failed, problem(503, """{"error":"service_unavailable","error_code":25}"""))
        assertEquals(RealDebridProblem.Failed, problem(200, "<html>"))
        assertEquals(RealDebridProblem.Offline, problem(0, "", { _, _, _, _ -> throw IOException("down") }))
    }

    // ---- names and order ----

    @Test fun fileNamesAreMadeReadable() {
        val episode = ReadableName.of("Show.Name.S01E02.1080p.WEB-DL.DDP5.1.H.264.mkv", 1_400_000_000)
        assertEquals("Show Name S01E02", episode.headline)
        assertEquals("1080p · 1.4 GB", episode.detail)
        val film = ReadableName.of("Film.Title.2021.2160p.HDR.mkv", 30_000_000_000)
        assertEquals("Film Title (2021)", film.headline)
        assertEquals("4K · HDR · 30.0 GB", film.detail)
        assertEquals("Show S03E07", ReadableName.of("Show - 3x07 - Name.mp4", 500_000_000).headline)
        assertEquals("Odd name", ReadableName.of("Odd_name.avi", 200_000_000).headline)
    }

    @Test fun ordersNaturallyAndHidesSamplesAndTinyFiles() {
        val names = listOf("Ep 10.mkv", "Ep 2.mkv", "ep 1.mkv")
        assertEquals(listOf("ep 1.mkv", "Ep 2.mkv", "Ep 10.mkv"), names.sortedWith(RealDebridFiles.naturalOrder))
        assertTrue(RealDebridFiles.isVideo("Film.mkv", 2_000_000_000))
        assertFalse(RealDebridFiles.isVideo("Film.sample.mkv", 2_000_000_000))
        assertFalse(RealDebridFiles.isVideo("Film.mkv", 10_000_000))
        assertFalse(RealDebridFiles.isVideo("Film.srt", 2_000_000_000))
    }

    // ---- where a file was left ----

    @Test fun theResumeStoreKeepsPlacesNewestFirstAndIsBounded() {
        var stored: String? = null
        val resume = RealDebridResume({ stored }, { stored = it })
        resume.record("AAA:1", 600_000, 3_000_000)
        assertTrue(resume.place("AAA:1")!!.resumable)
        resume.record("AAA:1", 2_900_000, 3_000_000)
        assertTrue(resume.place("AAA:1")!!.finished)
        for (i in 0 until RealDebridResume.LIMIT) resume.record("T:$i", 60_000, 3_000_000)
        assertNull(resume.place("AAA:1"))           // the oldest went
        assertNotNull(resume.place("T:0"))
        assertFalse(stored!!.contains("real-debrid.com"))
        resume.forget("T:0"); assertNull(resume.place("T:0"))
        stored = "garbage"; assertNull(resume.place("T:1"))
    }
}
