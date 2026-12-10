package app.kleer.core

import com.stremio.core.Storage
import java.io.File
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Issue #70: the next episode's sources are asked for (LoadStreams without a reload, as NextEpisodePrefetch does)
 * while an episode plays. With the real core this must leave the episode playing as it was: its title page's details
 * stay, its progress, end and Watched mark land on it, a fallback source of it still starts, and the next episode then
 * starts from the listing fetched ahead, which is still there for its own fallback.
 */
class CoreNextEpisodePrefetchIntegrationTest {
    private val series = "tt0000303"
    private fun episode(number: Int) = "$series:1:$number"

    @Test fun askingForTheNextEpisodesSourcesLeavesTheEpisodePlayingAsItWas() = runBlocking {
        assumeTrue(System.getProperty("kleer.nativeHostTest", "false") == "true")
        val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }.first { File(it, "fixtures/server.py").exists() }
        val server = ProcessBuilder("python3", "-m", "fixtures.server", "--port", "0").directory(root).redirectErrorStream(true).start()
        val base = server.inputStream.bufferedReader().readLine().substringAfter("Fixture server: ")
        fun requests(): List<String> = Json.parseToJsonElement(URL("$base/__requests").readText()).jsonObject["requests"]!!
            .jsonArray.map { (it.jsonObject["path"] as JsonPrimitive).content }
        val values = ConcurrentHashMap<String, String>()
        val storage = object : Storage {
            override fun get(key: String): Storage.Result<String?> = Storage.Result.Ok(values[key])
            override fun set(key: String, value: String?): Storage.Result<Unit> {
                if (value == null) values.remove(key) else values[key] = value
                return Storage.Result.Ok(Unit)
            }
        }
        var core: CoreFacade? = null
        try {
            val profile = NativeCoreHost.start(storage).use { Json.parseToJsonElement(it.snapshot()).jsonObject.obj("ctx").obj("profile") }
            values["profile"] = JsonObject(profile + ("addons" to JsonArray(emptyList()))).toString()
            val host = NativeCoreHost.start(storage)
            val facade = CoreFacade(object : CoreDriver {
                override fun snapshot() = host.snapshot()
                override fun revision() = host.revision()
                override fun dispatch(field: String, action: JsonObject) = host.dispatch(field, action.toString())
                override fun close() = host.close()
            }, storage = storage).also { core = it }
            suspend fun ok(command: CoreCommand) = assertEquals(CoreCommandResult.Success, facade.dispatchWithResult(command))
            // A pause writes the place through at once (plain reports are written every half minute).
            suspend fun report(positionMs: Long, seek: Boolean = false, ended: Boolean = false, paused: Boolean = ended) =
                ok(CoreCommand.ReportPlayback(positionMs, 600_000, paused = paused, seek = seek, ended = ended))
            suspend fun place(): LibraryEntry = withTimeout(12_000) {
                var last: LibraryEntry? = null
                var same = 0
                while (true) {
                    delay(120)
                    val now = facade.state.value.library.firstOrNull { it.id == series }
                    if (now != null && now == last) { if (++same >= 4) return@withTimeout now } else same = 0
                    last = now
                }
                @Suppress("UNREACHABLE_CODE") error("unreachable")
            }
            fun listed(videoId: String) = facade.state.value.let { s ->
                s.selectedVideoId == videoId && s.streams.any { it.videoId == videoId && !it.loading && it.streams.isNotEmpty() } }
            fun direct(videoId: String) = facade.state.value.streams.filter { it.videoId == videoId }.flatMap { it.streams }
                .filter { (it.payload["url"] as? JsonPrimitive)?.content?.endsWith("/playback/direct") == true }

            facade.dispatch(CoreCommand.InstallAddon("$base/catalog-addon/manifest.json"))
            facade.dispatch(CoreCommand.InstallAddon("$base/comet/config-one/manifest.json"))
            // Episode 1 is opened as Play opens it, and started from its first direct source.
            ok(CoreCommand.LoadStreams("series", series, episode(1), forceReload = true))
            withTimeout(12_000) { while (facade.state.value.details?.videos?.size != 3 || !listed(episode(1))) delay(20) }
            val sources = direct(episode(1))
            assertTrue(sources.size >= 2)
            ok(CoreCommand.StartPlayback(SelectedStream("series", episode(1), sources[0], 0, series), series))
            ok(CoreCommand.SetVideoParameters(null, null, null))
            report(2_000, seek = true)
            for (position in 60_000L..360_000L step 60_000) report(position)
            report(420_000, paused = true)
            val remembered = facade.state.value.rememberedStreams.filter { it.metaId == series }.map { it.videoId to it.stream.payload }
            val metaRequestsBefore = requests().count { "/meta/" in it }
            // The core's player already asks the playing source's addon (only that one) for episode 2's sources: its
            // own "next streams", which Kleer does not use. Looking ahead asks every addon, as Play would.
            assertEquals(listOf(episode(1), episode(2)).map { "/comet/config-one/stream/series/" + it.replace(":", "%3A") + ".json" },
                requests().filter { "/stream/" in it })
            val placeBefore = place()
            assertEquals(Triple(episode(1), 420_000L, 600_000L), Triple(placeBefore.videoId, placeBefore.positionMs, placeBefore.durationMs))

            // Three minutes before the end: the next episode's sources, beside what the page shows. Every state the
            // app sees meanwhile keeps the title's details (the player's title, Next episode and countdown read them).
            var lostDetails = 0
            var detailsReloading = 0
            val watcher = launch {
                facade.state.collect { s ->
                    if (s.details?.id != series) lostDetails++
                    if (s.detailsLoading) detailsReloading++
                }
            }
            ok(CoreCommand.LoadStreams("series", series, episode(2)))
            withTimeout(12_000) { while (!listed(episode(2))) delay(20) }
            // The episode keeps playing and reporting meanwhile.
            report(480_000)
            delay(300)
            watcher.cancel()
            assertEquals("the title's details never went away", 0, lostDetails)
            assertEquals("the title's details were not loaded again", 0, detailsReloading)
            assertEquals("no second metadata request", metaRequestsBefore, requests().count { "/meta/" in it })
            assertEquals(episode(2), facade.state.value.selectedVideoId)
            assertTrue("the next episode's sources are listed", direct(episode(2)).isNotEmpty())
            assertEquals("nothing saved about the next episode's source by looking", remembered,
                facade.state.value.rememberedStreams.filter { it.metaId == series }.map { it.videoId to it.stream.payload })

            // Progress still lands on episode 1.
            report(540_000, paused = true)
            var now = place()
            assertEquals(Triple(episode(1), 540_000L, 600_000L), Triple(now.videoId, now.positionMs, now.durationMs))
            assertEquals(episode(1), facade.state.value.subtitlesVideoId)

            // Its source fails: the next one of episode 1 (from the list the page kept) still starts, as episode 1.
            ok(CoreCommand.StartPlayback(SelectedStream("series", episode(1), sources[1], 540_000, series), series))
            ok(CoreCommand.SetVideoParameters(null, null, null))
            report(545_000, seek = true)
            now = place()
            assertEquals(Triple(episode(1), 545_000L, 600_000L), Triple(now.videoId, now.positionMs, now.durationMs))
            assertEquals(episode(1), facade.state.value.subtitlesVideoId)

            // Episode 1 ends: it is marked watched and the title waits at episode 2, as without looking ahead.
            report(570_000)
            report(600_000, ended = true)
            ok(CoreCommand.StopPlayback)
            now = place()
            assertEquals(episode(2), now.videoId)
            assertFalse(now.begun)
            withTimeout(12_000) {
                while (facade.state.value.details?.videos?.firstOrNull { it.id == episode(1) }?.watched != true) delay(40)
            }
            assertFalse(facade.state.value.details!!.videos.first { it.id == episode(2) }.watched)

            // Next episode: started from the source found ahead, with no new listing; that listing stays for fallback.
            val listingRequests = requests().count { "/stream/" in it }
            val prepared = direct(episode(2)).first()
            ok(CoreCommand.StartPlayback(SelectedStream("series", episode(2), prepared, 0, series), series))
            ok(CoreCommand.SetVideoParameters(null, null, null))
            report(3_000, seek = true)
            now = place()
            assertEquals(Triple(episode(2), 3_000L, 600_000L), Triple(now.videoId, now.positionMs, now.durationMs))
            assertEquals(episode(2), facade.state.value.subtitlesVideoId)
            assertTrue("episode 2's other sources are still there to fall back on", direct(episode(2)).size >= 2)
            assertEquals(episode(2), facade.state.value.selectedVideoId)
            // The core's player asks the playing source's addon for the episode after it (episode 3) by itself, as it
            // did for episode 2 while episode 1 played; episode 2 is not listed again.
            assertEquals(listOf("/comet/config-one/stream/series/tt0000303%3A1%3A3.json"),
                requests().filter { "/stream/" in it }.drop(listingRequests))
            assertNotNull(facade.state.value.rememberedStreams.firstOrNull { it.videoId == episode(2) })
        } finally {
            core?.close()
            server.destroy(); server.waitFor()
        }
    }
}
