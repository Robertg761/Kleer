package app.kleer.features

import app.kleer.core.LibraryEntry
import app.kleer.core.MediaItem
import app.kleer.core.VideoInfo
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A stand-in Simkl server: answers by path from a queue, and records what was asked. */
private class StandInSimkl : SimklTransport {
    data class Request(val method: String, val url: String, val headers: Map<String, String>, val body: String?)
    val requests = ArrayList<Request>()
    val answers = HashMap<String, ArrayDeque<SimklResponse>>()
    var offline = false
    fun answer(path: String, vararg responses: SimklResponse) { answers.getOrPut(path) { ArrayDeque() }.addAll(responses) }
    override suspend fun send(method: String, url: String, headers: Map<String, String>, body: String?, contentType: String?): SimklResponse {
        if (offline) throw IOException("offline")
        requests += Request(method, url, headers, body)
        val path = url.substringAfter("api.simkl.com").substringBefore('?')
        val queue = answers[path] ?: return SimklResponse(404, "{}")
        return if (queue.size > 1) queue.removeFirst() else queue.first()
    }
}

// Shapes as documented on api.simkl.org (no real codes or tokens).
private const val DeviceCodeJson = """{"device_code":"dc-fixture","user_code":"BDWP-HQPK","verification_uri":"https://simkl.com/pin",
"verification_uri_complete":"https://simkl.com/pin?user_code=BDWP-HQPK","expires_in":900,"interval":5}"""
private const val PendingJson = """{"error":"authorization_pending","error_description":"The user has not yet approved"}"""
private const val TokensJson = """{"access_token":"at-fixture","token_type":"Bearer","expires_in":604800,"refresh_token":"rt-fixture","scope":"media:read media:write"}"""
private const val SettingsJson = """{"user":{"name":"jane_doe","joined_at":"2020-01-01T00:00:00Z"},"account":{"id":1,"type":"free"}}"""
private const val PlanToWatchMovies = """{"movies":[
 {"added_to_watchlist_at":"2026-01-01T00:00:00Z","status":"plantowatch","movie":{"title":"Dune: Part Two","year":2024,"poster":"74/74415673dcdc9cdd","ids":{"simkl":1,"imdb":"tt15239678","tmdb":"693134"}}},
 {"status":"plantowatch","movie":{"title":"No imdb","year":2020,"ids":{"simkl":2,"tmdb":"5"}}},
 {"status":"plantowatch","movie":{"title":"Dune: Part Two","ids":{"simkl":1,"imdb":"tt15239678"}}},
 "junk", {"movie":null}]}"""
private const val PlanToWatchShows = """{"shows":[{"status":"plantowatch","show":{"title":"Severance","year":2022,"poster":null,"ids":{"simkl":3,"imdb":"tt11280740"}}}]}"""
private const val ActivitiesJson = """{"all":"2026-12-01T10:00:00Z","settings":{"all":"2026-01-01T00:00:00Z"},
"tv_shows":{"all":"2026-12-01T10:00:00Z","plantowatch":"2026-11-30T09:00:00Z"},"movies":{"all":"2026-12-01T10:00:00Z","plantowatch":"2026-12-01T10:00:00Z"},
"anime":{"plantowatch":null}}"""

class SimklApiTest {
    @Test fun everyCallCarriesTheAppParametersAndOnlyAuthenticatedOnesATokenBody() = runBlocking {
        val server = StandInSimkl().apply { answer("/oauth2/device", SimklResponse(200, DeviceCodeJson)); answer("/users/settings", SimklResponse(200, SettingsJson)) }
        val api = SimklApi("cid", server, appVersion = "1.2.3")
        val code = api.deviceCode() as DeviceCodeAnswer.Code
        assertEquals("BDWP-HQPK", code.userCode); assertEquals("https://simkl.com/pin?user_code=BDWP-HQPK", code.completeUri)
        assertEquals(5L, code.intervalSeconds); assertEquals(900L, code.expiresInSeconds)
        val device = server.requests.single()
        assertEquals("POST", device.method)
        assertTrue(device.url, device.url.contains("client_id=cid") && device.url.contains("app-name=kleer") && device.url.contains("app-version=1.2.3"))
        assertEquals("kleer/1.2.3", device.headers["User-Agent"]); assertEquals("cid", device.headers["simkl-api-key"])
        assertNull(device.headers["Authorization"])
        assertTrue(device.body!!.contains("scope=media%3Aread+media%3Awrite"))
        assertEquals(Answer.Ok("jane_doe"), api.userName("tok"))
        assertEquals("Bearer tok", server.requests.last().headers["Authorization"])
    }

    @Test fun tokenAnswersFollowTheDeviceFlowErrors() = runBlocking {
        val server = StandInSimkl()
        val api = SimklApi("cid", server, appVersion = "1")
        fun poll(code: Int, body: String) = runBlocking { server.answers.clear(); server.answer("/oauth2/token", SimklResponse(code, body)); api.pollToken("dc") }
        assertEquals(TokenAnswer.Pending, poll(400, PendingJson))
        assertEquals(TokenAnswer.SlowDown, poll(400, """{"error":"slow_down"}"""))
        assertEquals(TokenAnswer.Expired, poll(400, """{"error":"expired_token"}"""))
        assertEquals(TokenAnswer.BadClient, poll(401, """{"error":"invalid_client"}"""))
        assertEquals(TokenAnswer.Failed, poll(400, "<html>"))
        val tokens = poll(200, TokensJson) as TokenAnswer.Tokens
        assertEquals("at-fixture", tokens.access); assertEquals("rt-fixture", tokens.refresh); assertEquals(604800L, tokens.expiresInSeconds)
        assertTrue(server.requests.last().body!!.contains("grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Adevice_code"))
        // A broken client id answers 412 on the code request.
        server.answer("/oauth2/device", SimklResponse(412, """{"error":"client_id_failed"}"""))
        assertEquals(DeviceCodeAnswer.BadClient, api.deviceCode())
    }

    @Test fun historyBodiesGroupEpisodesByShowAndSeasonWithTimes() {
        val at = 1_700_000_000_000L
        val body = Json.parseToJsonElement(SimklApi.historyBody(listOf(
            SimklMark("tt0111161", null, null, at), SimklMark("tt0903747", 1, 2, at), SimklMark("tt0903747", 1, 1, at),
            SimklMark("tt0903747", 2, 1, at)), withTimes = true)).jsonObject
        val movie = body["movies"]!!.jsonArray.single().jsonObject
        assertEquals("tt0111161", movie["ids"]!!.jsonObject["imdb"]!!.jsonPrimitive.content)
        assertEquals("2023-11-14T22:13:20Z", movie["watched_at"]!!.jsonPrimitive.content)
        val show = body["shows"]!!.jsonArray.single().jsonObject
        val seasons = show["seasons"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf(1, 2), seasons.map { it["number"]!!.jsonPrimitive.content.toInt() })
        assertEquals(listOf(1, 2), seasons[0]["episodes"]!!.jsonArray.map { it.jsonObject["number"]!!.jsonPrimitive.content.toInt() })
        // Removal bodies carry no times.
        assertFalse(SimklApi.historyBody(listOf(SimklMark("tt0111161", null, null, at)), withTimes = false).contains("watched_at"))
    }

    @Test fun answersMapStatusCodes() = runBlocking {
        val server = StandInSimkl()
        val api = SimklApi("cid", server, appVersion = "1")
        fun post(code: Int, body: String = "{}", retry: Long? = null) = runBlocking {
            server.answers.clear(); server.answer("/sync/history", SimklResponse(code, body, retry)); api.history("t", true, "{}")
        }
        assertEquals(Answer.Ok(Unit), post(201))
        assertEquals(Answer.SignedOut, post(401))
        assertEquals(Answer.Later(2), post(429, """{"error":"rate_limit"}""", 40_000))
        assertEquals(Answer.Later(40_000), post(429, """{"error":"user_limit_exceeded"}""", 40_000))
        assertEquals(Answer.Later(5), post(400, """{"error":"RATE_LIMIT"}"""))
        assertEquals(Answer.Later(60), post(503))
        assertEquals(Answer.Refused(400), post(400, """{"error":"bad"}"""))
        server.answer("/sync/history/remove", SimklResponse(200, "{}"))
        api.history("t", false, "{}")
        assertTrue(server.requests.last().url.contains("/sync/history/remove?"))
    }

    @Test fun watchlistKeepsOnlyTitlesWithImdbIdsOnce() = runBlocking {
        val server = StandInSimkl().apply {
            answer("/sync/all-items/movies/plantowatch", SimklResponse(200, PlanToWatchMovies))
            answer("/sync/all-items/shows/plantowatch", SimklResponse(200, PlanToWatchShows))
        }
        val titles = (SimklApi("cid", server, appVersion = "1").planToWatch("t") as Answer.Ok).value
        assertEquals(listOf("tt15239678", "tt11280740"), titles.map { it.imdb })
        assertEquals(listOf("movie", "series"), titles.map { it.type })
        assertEquals("https://wsrv.nl/?url=https://simkl.in/posters/74/74415673dcdc9cdd_w.webp&q=90", titles[0].poster)
        assertNull(titles[1].poster)
        assertEquals("2026-12-01T10:00:00Z", SimklApi.planToWatchStamp(Json.parseToJsonElement(ActivitiesJson) as JsonObject))
    }
}

class SimklSignInTest {
    private class Clock { var now = 0L }
    private fun signIn(server: StandInSimkl, clock: Clock, deadline: Long = 600_000L) =
        SimklDeviceSignIn(SimklApi("cid", server, appVersion = "1"), { clock.now }, { clock.now += it }, deadline)

    @Test fun showsTheCodeThenPollsUntilApproved() = runBlocking {
        val server = StandInSimkl().apply {
            answer("/oauth2/device", SimklResponse(200, DeviceCodeJson))
            answer("/oauth2/token", SimklResponse(400, PendingJson), SimklResponse(400, """{"error":"slow_down"}"""), SimklResponse(400, PendingJson), SimklResponse(200, TokensJson))
            answer("/users/settings", SimklResponse(200, SettingsJson))
        }
        val clock = Clock()
        var shown: SimklStatus.ShowingCode? = null
        val result = signIn(server, clock).run { shown = it } as SimklDeviceSignIn.Result.Approved
        assertEquals("BDWP-HQPK", shown!!.userCode); assertEquals("https://simkl.com/pin?user_code=BDWP-HQPK", shown!!.completeAddress)
        assertEquals("jane_doe", result.grant.name); assertEquals("at-fixture", result.grant.access)
        // 5 s, 5 s, then 10 s after slow_down, 10 s.
        assertEquals(30_000L, clock.now)
        assertEquals(604_800_000L + 30_000L, result.grant.expiresAt)
    }

    @Test fun stopsAtItsOwnDeadlineBecauseSimklSendsNoRefusal() = runBlocking {
        val server = StandInSimkl().apply { answer("/oauth2/device", SimklResponse(200, DeviceCodeJson)); answer("/oauth2/token", SimklResponse(400, PendingJson)) }
        val clock = Clock()
        assertEquals(SimklDeviceSignIn.Result.Expired, signIn(server, clock, deadline = 60_000L).run { })
        assertEquals(12, server.requests.count { it.url.contains("/oauth2/token") } + 1)
    }

    @Test fun anExpiredCodeOrBadClientEnds() = runBlocking {
        val server = StandInSimkl().apply { answer("/oauth2/device", SimklResponse(200, DeviceCodeJson)); answer("/oauth2/token", SimklResponse(400, """{"error":"expired_token"}""")) }
        assertEquals(SimklDeviceSignIn.Result.Expired, signIn(server, Clock()).run { })
        val bad = StandInSimkl().apply { answer("/oauth2/device", SimklResponse(401, """{"error":"invalid_client"}""")) }
        assertEquals(SimklDeviceSignIn.Result.BadClient, signIn(bad, Clock()).run { })
        val offline = StandInSimkl().apply { this.offline = true }
        assertTrue(signIn(offline, Clock()).run { } is SimklDeviceSignIn.Result.Failed)
    }

    @Test fun cancellingStopsPolling() = runBlocking {
        val server = StandInSimkl().apply { answer("/oauth2/device", SimklResponse(200, DeviceCodeJson)); answer("/oauth2/token", SimklResponse(400, PendingJson)) }
        val clock = Clock()
        val job = async(Dispatchers.Default) { SimklDeviceSignIn(SimklApi("cid", server, appVersion = "1"), { clock.now }, { kotlinx.coroutines.delay(5) }).run { } }
        while (server.requests.size < 3) yield()
        job.cancel()
        val cancelled = runCatching { job.await() }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)
        val count = server.requests.size
        Thread.sleep(50)
        assertEquals(count, server.requests.size)
    }

    @Test fun withoutAClientIdNothingReachesSimklAndTheCardSaysSo() = runBlocking {
        val server = StandInSimkl()
        val accounts = SimklAccounts(SecretStore.inMemory(), builtInClientId = "  ", transport = server, now = { 0L })
        assertNull(accounts.clientId()); assertNull(accounts.api())
        accounts.refreshStatus("guest")
        assertEquals(SimklStatus.NoClientId, accounts.status("guest").value)
        // Even a grant kept from before (near expiry, with a refresh token) is never refreshed or revoked without one.
        accounts.save("guest", SimklGrant("at", "rt", expiresAt = 1_000, name = null))
        accounts.token("guest")
        accounts.disconnect("guest")
        assertEquals(SimklStatus.NoClientId, accounts.status("guest").value)
        assertTrue(server.requests.isEmpty())
    }

    @Test fun aDisconnectDuringARefreshStaysDisconnectedAndARefreshRestartsNothing() = runBlocking {
        val asked = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val server = object : SimklTransport {
            override suspend fun send(method: String, url: String, headers: Map<String, String>, body: String?, contentType: String?): SimklResponse {
                if (url.contains("/oauth2/token")) { asked.complete(Unit); release.await(); return SimklResponse(200, TokensJson.replace("at-fixture", "at-new")) }
                return SimklResponse(200, "{}")
            }
        }
        val accounts = SimklAccounts(SecretStore.inMemory(), builtInClientId = "cid", transport = server, now = { 0L })
        accounts.save("p1", SimklGrant("at-old", "rt", expiresAt = 1_000, name = null))
        val before = accounts.changes.value
        val refreshing = async(Dispatchers.Default) { accounts.token("p1") }
        asked.await()
        val disconnecting = async(Dispatchers.Default) { accounts.disconnect("p1") }
        release.complete(Unit)
        refreshing.await(); disconnecting.await()
        assertNull(accounts.grant("p1"))
        // Only the disconnect told the sender and the watchlist to look again, not the refresh.
        assertEquals(before + 1, accounts.changes.value)
    }

    @Test fun aSignInLeftWhileItsCodeShowsDoesNotKeepShowingIt() {
        val accounts = SimklAccounts(SecretStore.inMemory(), builtInClientId = "cid", transport = StandInSimkl())
        accounts.setStatus("p1", SimklStatus.ShowingCode("CODE", "https://simkl.com/pin", "https://simkl.com/pin?user_code=CODE", 0))
        accounts.abandonSignIn("p1")
        assertEquals(SimklStatus.NotConnected, accounts.status("p1").value)
        accounts.setStatus("p1", SimklStatus.Connected("g"))
        accounts.abandonSignIn("p1")
        assertEquals(SimklStatus.Connected("g"), accounts.status("p1").value)
    }

    @Test fun accountsKeepOneGrantPerProfileAndRefreshNearExpiry() = runBlocking {
        val server = StandInSimkl().apply { answer("/oauth2/token", SimklResponse(200, TokensJson.replace("at-fixture", "at-new"))) }
        var now = 0L
        val secrets = SecretStore.inMemory()
        val accounts = SimklAccounts(secrets, builtInClientId = "", transport = server, now = { now })
        accounts.refreshStatus("guest")
        assertEquals(SimklStatus.NoClientId, accounts.status("guest").value)
        accounts.setClientId(" pasted ")
        assertEquals("pasted", accounts.clientId())
        accounts.refreshStatus("guest")
        assertEquals(SimklStatus.NotConnected, accounts.status("guest").value)
        accounts.save("guest", SimklGrant("at-old", "rt", expiresAt = 7 * 86_400_000L, name = "g"))
        assertNull(accounts.grant("profile-2"))
        assertEquals("at-old", accounts.token("guest"))
        now = 7 * 86_400_000L - 1_000
        assertEquals("at-new", accounts.token("guest"))
        accounts.refreshStatus("guest")
        assertEquals(SimklStatus.Connected("g"), accounts.status("guest").value)
        // Secret names stay valid for long profile ids.
        assertTrue(SimklAccounts.grantName("x".repeat(200)).length <= 60)
        accounts.signedOut("guest")
        assertEquals(SimklStatus.SignedOut, accounts.status("guest").value)
        assertNull(accounts.grant("guest"))
    }
}

class SimklOutboxTest {
    private val dir: File = Files.createTempDirectory("simkl").toFile()
    private fun film(id: String, add: Boolean, profile: String = "p1") = SimklChange(profile, SimklMark(id, null, null, 1_000), add)

    @Test fun coalescesBatchesAndSurvivesARestart() {
        val file = File(dir, "outbox.tsv")
        val outbox = SimklOutbox(file)
        outbox.add(listOf(film("tt0000001", true), film("tt0000002", true), film("tt0000003", true, "p2")))
        outbox.add(listOf(film("tt0000001", false)))   // un-marked while waiting: only the removal is left
        assertEquals(3, outbox.size())
        val reopened = SimklOutbox(file)
        assertEquals(setOf("p1", "p2"), reopened.profiles())
        val first = reopened.batch("p1")
        assertEquals(listOf("tt0000002"), first.map { it.change.mark.imdb })
        assertTrue(first.all { it.change.add })
        reopened.sent(first)
        val second = reopened.batch("p1")
        assertEquals(listOf("tt0000001" to false), second.map { it.change.mark.imdb to it.change.add })
        // A newer change to a mark that was being sent is kept.
        reopened.add(listOf(film("tt0000001", true)))
        reopened.sent(second)
        assertEquals(listOf("tt0000001" to true), reopened.batch("p1").map { it.change.mark.imdb to it.change.add })
        assertEquals(listOf("tt0000003"), SimklOutbox(file).batch("p2").map { it.change.mark.imdb })
    }

    @Test fun isBoundedAndBatchesAtMostAHundred() {
        val outbox = SimklOutbox(File(dir, "b.tsv"), limit = 150)
        outbox.add((1..200).map { film("tt%07d".format(it), true) })
        assertEquals(150, outbox.size())
        assertEquals("tt0000051", outbox.batch("p1").first().change.mark.imdb)
        assertEquals(100, outbox.batch("p1").size)
    }

    @Test fun senderRetriesLaterSignsOutOn401AndSendsEachChangeOnce() = runBlocking {
        val server = StandInSimkl()
        val accounts = SimklAccounts(SecretStore.inMemory(), builtInClientId = "cid", transport = server)
        accounts.save("p1", SimklGrant("at", null, Long.MAX_VALUE, null))
        val outbox = SimklOutbox(File(dir, "s.tsv"))
        val sender = SimklSender(accounts, outbox, Dispatchers.Unconfined) { }
        outbox.add(listOf(film("tt0000001", true), film("tt0000002", false), film("tt0000003", true, "not-connected")))
        server.answer("/sync/history", SimklResponse(429, """{"error":"rate_limit"}"""), SimklResponse(201, "{}"))
        server.answer("/sync/history/remove", SimklResponse(200, "{}"))
        assertEquals(2_000L, sender.drain())
        assertEquals(3, outbox.size())
        assertNull(sender.drain())
        assertEquals(1, outbox.size())   // the unconnected profile's change waits
        val adds = server.requests.filter { it.url.contains("/sync/history?") }
        assertEquals(2, adds.size)
        assertTrue(adds.last().body!!.contains("tt0000001"))
        assertEquals(1, server.requests.count { it.url.contains("/sync/history/remove") })
        // Offline: wait and keep everything.
        outbox.add(listOf(film("tt0000004", true)))
        server.offline = true
        assertEquals(30_000L, sender.drain())
        server.offline = false
        server.answers.clear(); server.answer("/sync/history", SimklResponse(401, "{}"))
        assertNull(sender.drain())
        assertEquals(SimklStatus.SignedOut, accounts.status("p1").value)
        assertEquals(2, outbox.size())
    }
}

class SimklWatchedDiffTest {
    private fun entry(id: String, type: String, watched: Boolean = false, videos: Int = 0, at: Long = 0) =
        LibraryEntry(id, type, "T", null, true, watched, null, 0, 0,
            lastWatched = at.takeIf { it > 0 }?.let { java.time.Instant.ofEpochMilli(it).toString() }, watchedField = field(id, videos))

    /** The core's marks field ("anchor:length:base64 zlib bits") with the first [count] videos marked. */
    private fun field(id: String, count: Int): String? {
        if (count == 0) return null
        val bits = ByteArray((count + 7) / 8) { byte -> (0 until 8).fold(0) { acc, b -> if (byte * 8 + b < count) acc or (1 shl b) else acc }.toByte() }
        val deflater = java.util.zip.Deflater().apply { setInput(bits); finish() }
        val out = ByteArray(256); val size = deflater.deflate(out); deflater.end()
        return "$id:1:1:$count:" + java.util.Base64.getEncoder().encodeToString(out.copyOf(size))
    }

    @Test fun readsTheCoresIsoTimes() {
        assertEquals(4L, isoMillis("1970-01-01T00:00:00.004Z"))
        assertEquals(3_600_000L, isoMillis("1970-01-01T02:00:00+01:00"))
        assertEquals(0L, isoMillis(null)); assertEquals(0L, isoMillis("not a time"))
    }
    private fun series(id: String, vararg watched: Boolean) = MediaItem(id, "series", "S", videos = watched.mapIndexed { i, w ->
        VideoInfo("$id:1:${i + 1}", "E${i + 1}", 1, i + 1, null, watched = w) }, payload = JsonObject(emptyMap()))

    @Test fun aFilmMarkedAndUnmarked() {
        val diff = SimklWatchedDiff()
        assertTrue(diff.next("p", listOf(entry("tt0000001", "movie", watched = true), entry("tt0000002", "movie")), null, 5).isEmpty())
        val on = diff.next("p", listOf(entry("tt0000001", "movie", watched = true), entry("tt0000002", "movie", watched = true, at = 4)), null, 5)
        assertEquals(listOf(SimklChange("p", SimklMark("tt0000002", null, null, 4), true)), on)
        val off = diff.next("p", listOf(entry("tt0000001", "movie"), entry("tt0000002", "movie", watched = true, at = 4)), null, 5)
        assertEquals(listOf(false), off.map { it.add }); assertEquals("tt0000001", off.single().mark.imdb)
        // Not an IMDb title, a new profile's first look: nothing.
        assertTrue(diff.next("p", listOf(entry("kitsu:1", "movie", watched = true)), null, 5).isEmpty())
        assertTrue(diff.next("other", listOf(entry("tt0000009", "movie", watched = true)), null, 5).isEmpty())
    }

    @Test fun anEpisodeAndAWholeSeriesTickedOnTheTitlePage() {
        val diff = SimklWatchedDiff()
        val lib = listOf(entry("tt0000100", "series"))
        diff.next("p", lib, series("tt0000100", false, false, false), 9)
        val one = diff.next("p", lib, series("tt0000100", true, false, false), 9)
        assertEquals(listOf(SimklMark("tt0000100", 1, 1, 9)), one.map { it.mark })
        val all = diff.next("p", lib, series("tt0000100", true, true, true), 9)
        assertEquals(listOf(2, 3), all.map { it.mark.episode }); assertTrue(all.all { it.add })
        val off = diff.next("p", lib, series("tt0000100", true, false, true), 9)
        assertEquals(listOf(SimklMark("tt0000100", 1, 2, 9) to false), off.map { it.mark to it.add })
    }

    @Test fun aProfileSwitchNeverSendsOneProfilesLibraryAsTheOthersChanges() = runBlocking {
        val diff = SimklWatchedDiff()
        val mine = listOf(entry("tt0000001", "movie", watched = true), entry("tt0000002", "movie"))
        val theirs = listOf(entry("tt0000001", "movie"), entry("tt0000002", "movie", watched = true))
        diff.next("a", mine, null, 5)
        // The core already holds b's library while a is still the profile in use: the diff looks like changes of a's.
        val seen = diff.next("a", theirs, null, 5)
        assertEquals(2, seen.size)
        var current = "a"
        val guard = SimklSwitchGuard({ current }, sleep = { current = "b" })
        assertTrue(guard.keep("a", seen).isEmpty())
        assertTrue(diff.next("b", theirs, null, 5).isEmpty())
        // A real change, with no switch after it, is kept.
        val real = diff.next("b", listOf(entry("tt0000001", "movie", watched = true), entry("tt0000002", "movie", watched = true)), null, 5)
        assertEquals(real, SimklSwitchGuard({ "b" }, sleep = { }).keep("b", real))
        assertEquals(1, real.size)
    }

    @Test fun anEpisodeFinishedInThePlayerAwayFromItsPage() {
        val diff = SimklWatchedDiff()
        diff.next("p", listOf(entry("tt0000100", "series", videos = 3)), null, 1)
        diff.played("tt0000100", "tt0000100:2:4")
        val done = diff.next("p", listOf(entry("tt0000100", "series", videos = 4)), null, 7)
        assertEquals(listOf(SimklMark("tt0000100", 2, 4, 7)), done.map { it.mark })
        // A jump of several (another device's sync) is not guessed at.
        assertTrue(diff.next("p", listOf(entry("tt0000100", "series", videos = 9)), null, 7).isEmpty())
    }
}

class SimklWatchlistTest {
    private val dir: File = Files.createTempDirectory("simkl-wl").toFile()

    @Test fun cachedPerProfileRefreshedOnlyWhenDueAndChanged() = runBlocking {
        val server = StandInSimkl().apply {
            answer("/sync/activities", SimklResponse(200, ActivitiesJson))
            answer("/sync/all-items/movies/plantowatch", SimklResponse(200, PlanToWatchMovies))
            answer("/sync/all-items/shows/plantowatch", SimklResponse(200, PlanToWatchShows))
        }
        var now = 1_000L
        val accounts = SimklAccounts(SecretStore.inMemory(), builtInClientId = "cid", transport = server, now = { now })
        val cache = SimklWatchlistCache(dir, now = { now }, refreshMs = 3_600_000L)
        cache.refresh("p1", accounts)
        assertTrue(server.requests.isEmpty())   // not connected: nothing asked
        assertNull(cache.lists.value["p1"])
        accounts.save("p1", SimklGrant("at", null, Long.MAX_VALUE, null))
        cache.refresh("p1", accounts)
        assertEquals(listOf("tt15239678", "tt11280740"), cache.lists.value["p1"]!!.map { it.imdb })
        assertEquals(3, server.requests.size)
        // Within the hour: the saved list, no request.
        val again = SimklWatchlistCache(dir, now = { now }, refreshMs = 3_600_000L)
        again.refresh("p1", accounts)
        assertEquals(2, again.lists.value["p1"]!!.size); assertEquals(3, server.requests.size)
        // Due, but activities unchanged: one cheap request only.
        now += 3_600_001L
        again.refresh("p1", accounts)
        assertEquals(4, server.requests.size)
        assertNull(again.lists.value["p2"])
    }

    @Test fun theRowGoesSecondWithAPrefixedKeyAndNoRepeats() {
        val items = SimklWatchlistRow.rowItems(listOf(SimklTitle("tt0000001", "movie", "A", null, null), SimklTitle("tt0000001", "movie", "A", null, null),
            SimklTitle("tt0000002", "series", "B", null, null)))
        assertEquals(2, items.size)
        val core = listOf(app.kleer.core.CatalogRow("a", "x", "movie", "top", "Top", emptyList(), false),
            app.kleer.core.CatalogRow("b", "x", "movie", "new", "New", emptyList(), false))
        val rows = SimklWatchlistRow.insertRow(core, items)
        assertEquals(listOf("a", "kleer-feature:simkl-watchlist", "b"), rows.map { it.key })
        assertEquals(SimklRowName, rows[1].name)
        assertTrue(SimklWatchlistRow.insertRow(core, emptyList()) === core)
    }
}
