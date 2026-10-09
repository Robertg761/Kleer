package app.kleer.core

import com.stremio.core.Storage
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Pinned JNI source choice, not a Kotlin classifier or media decoder test. */
class CoreStreamUrlPrecedenceIntegrationTest {
    @Test fun actualNativeSelectionFallsBackOnlyWhenUrlCannotDeserialize() = runBlocking {
        assumeTrue(System.getProperty("kleer.nativeHostTest", "false") == "true")
        val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }
            .first { File(it, "fixtures/server.py").exists() }
        val server = ProcessBuilder("python3", "-m", "fixtures.server", "--port", "0")
            .directory(root).redirectErrorStream(true).start()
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
            val base = requireNotNull(server.inputStream.bufferedReader().readLine()).substringAfter("Fixture server: ")
            val profile = NativeCoreHost.start(storage).use {
                Json.parseToJsonElement(it.snapshot()).jsonObject.obj("ctx").obj("profile")
            }
            values["profile"] = JsonObject(profile + ("addons" to JsonArray(emptyList()))).toString()
            val native = NativeCoreHost.start(storage)
            val playerLoads = CopyOnWriteArrayList<JsonObject>()
            val facade = CoreFacade(object : CoreDriver {
                override fun snapshot() = native.snapshot()
                override fun dispatch(field: String, action: JsonObject) {
                    if (field == "Player" && action.str("action") == "Load") {
                        playerLoads += action.obj("args").obj("args").obj("stream")
                    }
                    native.dispatch(field, action.toString())
                }
                override fun close() = native.close()
            }, storage = storage).also { core = it }
            assertEquals(CoreCommandResult.Success, facade.dispatchWithResult(CoreCommand.InstallAddon("$base/catalog-addon/manifest.json")))
            assertEquals(CoreCommandResult.Success, facade.dispatchWithResult(CoreCommand.InstallAddon("$base/comet/config-one/manifest.json")))
            assertEquals(CoreCommandResult.Success, facade.dispatchWithResult(CoreCommand.LoadStreams("series", "kitsu:123", "kitsu:123:7")))
            await { facade.state.value.details?.id == "kitsu:123" && facade.state.value.streams.any { !it.loading && it.streams.isNotEmpty() } }
            val addonKey = facade.state.value.streams.first { !it.loading && it.streams.isNotEmpty() }.addonKey
            val hash = "0123456789abcdef0123456789abcdef01234567"
            val sources = buildJsonArray { add("tracker:http://127.0.0.1:1/announce?fixture=opaque%2Ftoken") }
            val cases = listOf(
                Triple("empty", "", false),
                Triple("relative", "media/fixture.mp4?opaque=a%2Fb%3D", false),
                Triple("malformed HTTP authority", "http://[invalid-host/video.mp4", false),
                Triple("missing HTTP authority", "http://", false),
                Triple("HTTP URL", "$base/must-not-fetch?opaque=a%2Fb%3D", true),
                Triple("magnet URL", "magnet:?xt=urn:btih:$hash&dn=fixture%20video", true),
                Triple("FTP URL", "ftp://example.invalid/fixture.mp4?opaque=a%2Fb%3D", true),
                Triple("padded FTP URL", " ftp://example.invalid/fixture.mp4?opaque=a%2Fb%3D ", true),
                Triple("padded absolute URL", "\u0001custom:opaque\u001f", true),
                Triple("tabbed FTP scheme", "f\ttp://example.invalid/fixture.mp4?opaque=a%2Fb%3D", true),
                Triple("tabbed HTTP scheme", "h\tttp://example.invalid/fixture.mp4?opaque=a%2Fb%3D", true),
            )
            for ((label, rawUrl, urlWins) in cases) {
                val raw = buildJsonObject {
                    put("name", label); put("url", rawUrl); put("infoHash", hash); put("fileIdx", 7); put("sources", sources)
                    put("futureOpaqueField", buildJsonObject { put("credential", "fixture-private%2Fopaque="); put("value", 42) })
                }
                val descriptor = StreamDescriptor(addonKey, raw)
                val selection = SelectedStream("series", "kitsu:123:7", descriptor, 0, "kitsu:123")
                val priorLoads = playerLoads.size
                assertEquals("$label must reach actual native Player readiness", CoreCommandResult.Success,
                    facade.dispatchWithResult(CoreCommand.StartPlayback(selection, "kitsu:123")))
                assertEquals("Exactly one native load for $label", priorLoads + 1, playerLoads.size)
                assertEquals("Facade must pass the opaque descriptor unchanged for $label", raw, playerLoads.last())
                assertEquals("Facade must not mutate the selected descriptor for $label", raw, descriptor.payload)
                val player = Json.parseToJsonElement(native.snapshot()).jsonObject.obj("player")
                assertEquals("kitsu:123", player.obj("libraryItem").str("_id"))
                assertEquals("series", player.obj("libraryItem").str("type"))
                val actual = player.obj("selected").obj("stream")
                assertEquals("Observe this case's real native selected stream", label, actual.str("name"))
                if (urlWins) {
                    val nativeUrl = rawUrl.trim { it <= ' ' }.filterNot { it == '\t' || it == '\r' || it == '\n' }
                    assertEquals("Native URL variant must win for $label", nativeUrl, actual.str("url"))
                    assertFalse("Native URL serialization must discard the fallback torrent fields for $label", "infoHash" in actual)
                    assertFalse("fileIdx" in actual); assertFalse("announce" in actual)
                } else {
                    assertFalse("Invalid raw URL must not remain native selected URL for $label", "url" in actual)
                    assertEquals(hash, actual.str("infoHash")); assertEquals(7L, actual.long("fileIdx"))
                    assertEquals("Native torrent serialization uses announce, preserving source values", sources, actual["announce"])
                }
                assertEquals(CoreCommandResult.Success, facade.dispatchWithResult(CoreCommand.StopPlayback))
                await { Json.parseToJsonElement(native.snapshot()).jsonObject.obj("player").obj("selected").isEmpty() }
            }
            val requests = java.net.URI("$base/__requests").toURL().readText()
            assertFalse("Core source deserialization must not fetch media", requests.contains("/must-not-fetch"))
        } finally {
            core?.close()
            server.destroy(); server.waitFor()
        }
    }
    private suspend fun await(predicate: () -> Boolean) = withTimeout(10_000) { while (!predicate()) delay(30) }
}
