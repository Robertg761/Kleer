package app.kleer.core

import com.stremio.core.Storage
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The place the real core saves for a series as its episodes are played, finished, changed and abandoned, with the
 * commands the playback controller sends: a first report as a Seek, later ones as TimeChanged, a last one and Stop.
 */
class CoreEpisodeProgressIntegrationTest {
    private val series = "tt0000303"
    private fun episode(number: Int) = "$series:1:$number"

    private class Session(val facade: CoreFacade, val stream: StreamDescriptor, private val series: String) {
        suspend fun start(videoId: String) {
            assertEquals(CoreCommandResult.Success, facade.dispatchWithResult(
                CoreCommand.StartPlayback(SelectedStream("series", videoId, stream, 0, series), series)))
            assertEquals(CoreCommandResult.Success, facade.dispatchWithResult(CoreCommand.SetVideoParameters(null, null, null)))
        }
        suspend fun report(positionMs: Long, durationMs: Long, seek: Boolean = false, ended: Boolean = false) = assertEquals(
            CoreCommandResult.Success, facade.dispatchWithResult(CoreCommand.ReportPlayback(positionMs, durationMs, paused = ended, seek = seek, ended = ended)))
        suspend fun stop() = assertEquals(CoreCommandResult.Success, facade.dispatchWithResult(CoreCommand.StopPlayback))
        /** The saved place once the core's own follow-up work has stopped changing it. */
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
    }

    private fun session(block: suspend Session.() -> Unit) = runBlocking {
        assumeTrue(System.getProperty("kleer.nativeHostTest", "false") == "true")
        val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }.first { File(it, "fixtures/server.py").exists() }
        val server = ProcessBuilder("python3", "-m", "fixtures.server", "--port", "0").directory(root).redirectErrorStream(true).start()
        val base = server.inputStream.bufferedReader().readLine().substringAfter("Fixture server: ")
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
            facade.dispatch(CoreCommand.InstallAddon("$base/catalog-addon/manifest.json"))
            facade.dispatch(CoreCommand.InstallAddon("$base/comet/config-one/manifest.json"))
            facade.dispatch(CoreCommand.LoadStreams("series", series, episode(1)))
            withTimeout(12_000) {
                while (facade.state.value.details?.videos?.size != 3 || facade.state.value.streams.none { !it.loading && it.streams.isNotEmpty() }) delay(20)
            }
            Session(facade, facade.state.value.streams.first { it.streams.isNotEmpty() }.streams.first(), series).block()
        } finally {
            core?.close()
            server.destroy(); server.waitFor()
        }
    }

    /** Ten minutes of episode 1 played through to its end. */
    private suspend fun Session.finishEpisodeOne() {
        start(episode(1))
        report(2_000, 600_000, seek = true)
        for (position in 60_000L..540_000L step 60_000) report(position, 600_000)
        report(600_000, 600_000, ended = true)
        stop()
    }

    @Test fun aFinishedEpisodeLeavesTheNextOneNotBegunAndWithoutALengthToCountDown() = session {
        finishEpisodeOne()
        val place = place()
        assertEquals(episode(2), place.videoId)
        assertTrue(place.canResume)
        assertFalse("nothing of the next episode has played", place.begun)
        assertEquals("the length the core still holds is the finished episode's", 600_000L, place.durationMs)
        assertEquals(0L, place.currentDurationMs)
    }

    @Test fun theFirstReportOfAnotherEpisodeNamesThatEpisode() = session {
        finishEpisodeOne()
        // Episode 3 is opened from the episode list while the title waits at episode 2. Its first report is a Seek.
        start(episode(3))
        report(4_000, 420_000, seek = true)
        var place = place()
        assertEquals(episode(3), place.videoId)
        assertEquals(4_000L, place.positionMs)
        assertEquals(420_000L, place.durationMs)
        // A later change of the library (here: the next report's flush) must not put the place back to the start.
        report(9_000, 420_000)
        stop()
        place = place()
        assertEquals(Triple(episode(3), 9_000L, 420_000L), Triple(place.videoId, place.positionMs, place.durationMs))
    }

    @Test fun anEpisodeStoppedBeforeAnythingPlayedLeavesThePlaceAsItWas() = session {
        start(episode(1))
        report(2_000, 600_000, seek = true)
        report(120_000, 600_000)
        stop()
        val before = place()
        assertEquals(Triple(episode(1), 120_000L, 600_000L), Triple(before.videoId, before.positionMs, before.durationMs))
        // Next episode is pressed, and the viewer backs out while it is still loading.
        start(episode(2))
        assertEquals("Opening another episode must not publish a reset", before, facade.state.value.library.single { it.id == series })
        stop()
        val after = place()
        assertEquals(Triple(episode(1), 120_000L, 600_000L), Triple(after.videoId, after.positionMs, after.durationMs))
        assertEquals("An abandoned episode is not a new viewing or a sync edit", before, after)
        // The same after a first try of an episode further on that never reported either.
        start(episode(3))
        stop()
        start(episode(3))
        stop()
        val again = place()
        assertEquals(Triple(episode(1), 120_000L, 600_000L), Triple(again.videoId, again.positionMs, again.durationMs))
        assertEquals(before, again)
    }
}
