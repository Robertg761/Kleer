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
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Issue #69: "Mark watched" on a series ticks every released episode in the real core, and unmarking clears them. */
class CoreSeriesWatchedIntegrationTest {
    private val series = "tt0000404"

    @Test fun markingASeriesTicksEveryReleasedEpisodeAndUnmarkingClearsThem() = runBlocking {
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
            facade.dispatch(CoreCommand.SetLibraryMembership("series", series, true))
            suspend fun ticks(expected: Set<String>) = withTimeout(12_000) {
                while (true) {
                    val videos = facade.state.value.details?.takeIf { it.id == series }?.videos
                    if (videos?.size == 5 && videos.filter { it.watched }.map { it.id }.toSet() == expected) break
                    delay(40)
                }
            }
            assertEquals(CoreCommandResult.Success, facade.dispatchWithResult(CoreCommand.SetWatched("series", series, true)))
            ticks(setOf("$series:1:1", "$series:1:2", "$series:2:1"))
            withTimeout(12_000) { while (facade.state.value.library.none { it.id == series && it.watched }) delay(40) }
            assertEquals(CoreCommandResult.Success, facade.dispatchWithResult(CoreCommand.SetWatched("series", series, false)))
            ticks(emptySet())
            withTimeout(12_000) { while (facade.state.value.library.any { it.id == series && it.watched }) delay(40) }
        } finally {
            core?.close()
            server.destroy()
        }
    }
}
