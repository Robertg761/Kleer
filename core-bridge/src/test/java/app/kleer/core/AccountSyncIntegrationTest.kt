package app.kleer.core

import app.kleer.core.account.AccountClient
import app.kleer.core.account.AccountConfig
import app.kleer.core.account.AccountSync
import com.stremio.core.Storage
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Two devices (a TV and a phone, one after the other: the core has a single owner per process) signing in to the
 * same Kleer account on the real core and the real account service (supabase/tests/local-server.ts, in memory).
 */
class AccountSyncIntegrationTest {
    private val series = "tt0000303"
    private val episode1 = "$series:1:1"

    private class Device(val values: ConcurrentHashMap<String, String> = ConcurrentHashMap()) {
        val storage = object : Storage {
            override fun get(key: String): Storage.Result<String?> = Storage.Result.Ok(values[key])
            override fun set(key: String, value: String?): Storage.Result<Unit> {
                if (value == null) values.remove(key) else values[key] = value
                return Storage.Result.Ok(Unit)
            }
        }
    }

    private class Env(val fixtures: String, val config: AccountConfig, private val service: Process) {
        fun stopService() { service.destroy(); service.waitFor() }
    }

    private fun scenario(block: suspend Env.() -> Unit) = runBlocking {
        assumeTrue(System.getProperty("kleer.nativeHostTest", "false") == "true")
        val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }.first { File(it, "fixtures/server.py").exists() }
        val fixtures = ProcessBuilder("python3", "-m", "fixtures.server", "--port", "0").directory(root).redirectErrorStream(true).start()
        val service = ProcessBuilder("node", "--experimental-strip-types", "--no-warnings", "supabase/tests/local-server.ts", "--port", "18765")
            .directory(root).redirectErrorStream(true).start()
        try {
            val base = fixtures.inputStream.bufferedReader().readLine().substringAfter("Fixture server: ")
            assertTrue(service.inputStream.bufferedReader().readLine().startsWith("Kleer service"))
            Env(base, AccountConfig("http://127.0.0.1:18765", "test", "http://127.0.0.1:18765"), service).block()
        } finally {
            fixtures.destroy(); fixtures.waitFor()
            service.destroy(); service.waitFor()
        }
    }

    /** Runs [block] with the device's core open, then closes it (flushing its storage) as an app would. */
    private suspend fun Env.on(device: Device, http: app.kleer.core.account.HttpTransport = app.kleer.core.account.UrlConnectionTransport,
        block: suspend (CoreFacade, AccountSync) -> Unit) {
        if (device.values.isEmpty()) {
            val profile = NativeCoreHost.start(device.storage).use { Json.parseToJsonElement(it.snapshot()).jsonObject.obj("ctx").obj("profile") }
            device.values["profile"] = JsonObject(profile + ("addons" to JsonArray(emptyList()))).toString()
        }
        val host = NativeCoreHost.start(device.storage)
        val facade = CoreFacade(object : CoreDriver {
            override fun snapshot() = host.snapshot()
            override fun revision() = host.revision()
            override fun dispatch(field: String, action: JsonObject) = host.dispatch(field, action.toString())
            override fun close() = host.close()
        }, storage = device.storage)
        try {
            block(facade, AccountSync(facade, AccountClient(config, http), "test device"))
        } finally {
            facade.close()
        }
    }

    private suspend fun until(what: String, check: () -> Boolean) {
        try { withTimeout(15_000) { while (!check()) delay(50) } } catch (e: Exception) { throw AssertionError("timed out waiting: $what", e) }
    }

    private suspend fun Env.watchSomeOfEpisodeOne(facade: CoreFacade, toMs: Long) {
        facade.dispatch(CoreCommand.InstallAddon("$fixtures/catalog-addon/manifest.json"))
        facade.dispatch(CoreCommand.InstallAddon("$fixtures/comet/config-one/manifest.json"))
        facade.dispatch(CoreCommand.LoadStreams("series", series, episode1))
        until("streams") { facade.state.value.details?.videos?.size == 3 && facade.state.value.streams.any { !it.loading && it.streams.isNotEmpty() } }
        val stream = facade.state.value.streams.first { it.streams.isNotEmpty() }.streams.first()
        assertEquals(CoreCommandResult.Success, facade.dispatchWithResult(CoreCommand.StartPlayback(SelectedStream("series", episode1, stream, 0, series), series)))
        facade.dispatch(CoreCommand.SetVideoParameters(null, null, null))
        facade.dispatch(CoreCommand.ReportPlayback(2_000, 600_000, seek = true))
        facade.dispatch(CoreCommand.ReportPlayback(toMs, 600_000, paused = true))
        facade.dispatch(CoreCommand.StopPlayback)
        until("progress saved") { facade.state.value.library.firstOrNull { it.id == series }?.positionMs == toMs }
    }

    private fun CoreFacade.place() = state.value.library.firstOrNull { it.id == series }

    @Test fun progressAndAddonsFollowTheAccountFromTheTvToThePhoneAndBack() = scenario {
        val tv = Device()
        val phone = Device()

        // The TV was used as a Guest first; signing in keeps what it had.
        on(tv) { core, account ->
            watchSomeOfEpisodeOne(core, 120_000)
            account.signInWithAccessToken("jwt:robert@example.com")
            assertEquals("robert@example.com", core.accountEmail.value)
            assertEquals(120_000L, core.place()?.positionMs)
            assertEquals(2, core.state.value.addons.size)
        }

        // The phone signs in fresh and gets the TV's place and addons.
        on(phone) { core, account ->
            account.signInWithAccessToken("jwt:robert@example.com")
            until("phone pulled the TV's place") { core.place()?.positionMs == 120_000L }
            assertEquals(core.state.value.addons.map { it.name }.sorted().size, 2)
            // Watching further on the phone; the core sends it on pause. The core compares change times to the
            // second, as Stremio does, so the phone's change has to land in a later second than the TV's.
            delay(1_100)
            watchSomeOfEpisodeOne(core, 300_000)
            val client = AccountClient(config)
            until("the phone's place reached the account") {
                client.unsentLibraryIds(core.authKey()!!, kotlinx.coroutines.runBlocking { core.libraryMtimes() }).isEmpty()
            }
        }

        // Back on the TV, opening the app picks up the phone's place.
        on(tv) { core, account ->
            account.syncNow()
            until("TV pulled the phone's place") { core.place()?.positionMs == 300_000L }
        }
    }

    @Test fun anAddonRemovedOnOneDeviceLeavesTheOtherAndSignOutClearsTheDevice() = scenario {
        val tv = Device()
        val phone = Device()
        on(tv) { core, account ->
            watchSomeOfEpisodeOne(core, 60_000)
            account.signInWithAccessToken("jwt:a@example.com")
        }
        on(phone) { core, account ->
            account.signInWithAccessToken("jwt:a@example.com")
            until("addons arrived") { core.state.value.addons.size == 2 }
            val comet = core.state.value.addons.first { it.key != core.state.value.addons.minBy { a -> a.name }.key }
            core.dispatch(CoreCommand.RemoveAddon(comet.key))
            account.syncNow()
            assertEquals(1, core.state.value.addons.size)
        }
        on(tv) { core, account ->
            account.syncNow()
            until("TV dropped the removed addon") { core.state.value.addons.size == 1 }
            assertEquals(AccountSync.SignOutResult.SignedOut, account.signOut(force = false))
            until("TV is a fresh Guest") { core.accountEmail.value == null && core.place() == null }
        }
    }

    @Test fun signingOutWithUnsentProgressWarnsFirst() = scenario {
        val tv = Device()
        on(tv) { core, account ->
            account.signInWithAccessToken("jwt:b@example.com")
        }
        // The service can't be reached (offline); progress made now can't be sent.
        stopService()
        on(tv) { core, account ->
            watchSomeOfEpisodeOne(core, 90_000)
            val result = account.signOut(force = false)
            assertTrue("$result", result is AccountSync.SignOutResult.Unsent)
            assertEquals("b@example.com", core.accountEmail.value)
            assertEquals(AccountSync.SignOutResult.SignedOut, account.signOut(force = true))
            assertNull(core.accountEmail.value)
        }
    }

    @Test fun eachProfileKeepsItsOwnPlaceAndSwitchingKeepsAddonsAndTheLastSource() = scenario {
        val tv = Device()
        val phone = Device()
        var kidsId = ""
        on(tv) { core, account ->
            watchSomeOfEpisodeOne(core, 120_000)
            account.signInWithAccessToken("jwt:family@example.com")
            // The account's own history is the main profile.
            val main = account.profiles.value
            assertEquals(listOf("Family"), main.profiles.map { it.name })
            assertEquals(main.profiles.single().id, main.current)
            kidsId = account.saveProfile(null, "Kids", 3).profiles.first { it.name == "Kids" }.id
            account.switchProfile(kidsId)
            assertEquals(kidsId, account.profiles.value.current)
            until("Kids starts with no place") { core.place() == null }
            assertEquals("family@example.com", core.accountEmail.value)
            assertEquals(2, core.state.value.addons.size)
            delay(1_100)
            watchSomeOfEpisodeOne(core, 30_000)
            // The last source picked on this device stays through a switch (it belongs to the device, not a person).
            val remembered = core.state.value.rememberedStreams
            assertTrue(remembered.isNotEmpty())
            account.switchProfile(main.profiles.single().id)
            until("TV back on the main place") { core.place()?.positionMs == 120_000L }
            assertEquals(remembered, core.state.value.rememberedStreams)
            account.switchProfile(kidsId)
            until("TV on the Kids place again") { core.place()?.positionMs == 30_000L }
        }
        // The phone signs in on the main profile and sees only the main profile's place.
        on(phone) { core, account ->
            account.signInWithAccessToken("jwt:family@example.com")
            until("phone has the main place") { core.place()?.positionMs == 120_000L }
            assertEquals(listOf("Family", "Kids"), account.profiles.value.profiles.map { it.name })
            account.switchProfile(kidsId)
            until("phone has the Kids place") { core.place()?.positionMs == 30_000L }
            val main = account.profiles.value.profiles.first { it.main }.id
            account.switchProfile(main)
            until("phone back on the main place") { core.place()?.positionMs == 120_000L }
            // Deleting Kids (from main) leaves the TV, still on Kids, signed in but asked to choose.
            assertEquals(listOf("Family"), account.removeProfile(kidsId).profiles.map { it.name })
        }
        on(tv) { core, account ->
            assertEquals(kidsId, account.profiles.value.current)
            account.syncNow()
            assertEquals("family@example.com", core.accountEmail.value)
            assertNull(account.profiles.value.current)
            account.switchProfile(account.profiles.value.profiles.single().id)
            until("TV on the main place") { core.place()?.positionMs == 120_000L }
        }
    }

    @Test fun aConnectionLostRightAfterTheSwitchStillShowsTheNewProfileInUse() = scenario {
        val tv = Device()
        // Once the service has handed over the new profile's session, the next calls fail as if the Wi-Fi dropped.
        var switched = false
        val flaky = app.kleer.core.account.HttpTransport { url, headers, body ->
            if (switched && !url.endsWith("profiles/list")) throw java.io.IOException("offline")
            app.kleer.core.account.UrlConnectionTransport.post(url, headers, body).also { if (url.endsWith("profiles/switch")) switched = true }
        }
        on(tv, flaky) { core, account ->
            account.signInWithAccessToken("jwt:flaky@example.com")
            val main = account.profiles.value.current
            val kids = account.saveProfile(null, "Kids", 3).profiles.first { it.name == "Kids" }.id
            account.switchProfile(kids)
            // The core already watches as Kids; the app must say so, so that choosing the main profile switches back.
            assertEquals(kids, account.profiles.value.current)
            switched = false
            account.switchProfile(requireNotNull(main))
            assertEquals(main, account.profiles.value.current)
            assertEquals("flaky@example.com", core.accountEmail.value)
        }
    }
}
