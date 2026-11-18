package app.kleer.core

import java.io.File
import java.nio.file.Files
import javax.crypto.KeyGenerator
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Fixture-driven JNI acceptance. Runs with test-core; does not claim Android/Keystore execution. */
class CoreNativeIntegrationTest {
    @Test fun realCoreConfiguredAddonsLibraryProgressAndPrivateRestart() = runBlocking {
        assumeTrue(System.getProperty("kleer.nativeHostTest", "false") == "true")
        val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }.first { File(it, "fixtures/server.py").exists() }
        val server = ProcessBuilder("python3", "-m", "fixtures.server", "--port", "0").directory(root).redirectErrorStream(true).start()
        val base = server.inputStream.bufferedReader().readLine().substringAfter("Fixture server: ")
        val dir = Files.createTempDirectory("kleer-private-jni").toFile()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val storage = CoreStorage(dir) { key }
        var facade: CoreFacade? = null
        try {
            // Seed actual upstream profile with zero addons, preserving the upstream settings schema.
            val profile = NativeCoreHost.start(storage).use { Json.parseToJsonElement(it.snapshot()).jsonObject.obj("ctx").obj("profile") }
            storage.write("profile", JsonObject(profile + ("addons" to JsonArray(emptyList()))).toString().toByteArray())
            var host = NativeCoreHost.start(storage)
            fun wrap(native: NativeCoreHost) = CoreFacade(object : CoreDriver {
                override fun snapshot() = native.snapshot()
                override fun dispatch(field: String, action: JsonObject) = native.dispatch(field, action.toString())
                override fun close() = native.close()
            }, storage = storage)
            facade = wrap(host)
            val first = "$base/comet/config-one/manifest.json"
            val second = "$base/comet/s/fixture-secret-token/eyJrZXkiOiJhL2I9In0%3D/manifest.json"
            facade!!.dispatch(CoreCommand.InstallAddon(first))
            facade!!.dispatch(CoreCommand.InstallAddon(second))
            var snapshot = facade!!.state.value
            assertEquals(2, snapshot.addons.size)
            assertEquals(snapshot.addons[0].manifestId, snapshot.addons[1].manifestId)
            assertNotEquals(snapshot.addons[0].key, snapshot.addons[1].key)
            facade!!.dispatch(CoreCommand.InstallAddon("$base/catalog-addon/manifest.json"))
            val catalogKey = facade!!.state.value.addons.last().key
            facade!!.dispatch(CoreCommand.LoadCatalog())
            await { facade!!.state.value.catalogRows.any { row -> row.items.any { it.id == "tt1254207" } } }
            facade!!.dispatch(CoreCommand.LoadCatalog(catalogKey, "movie", "featured"))
            await { facade!!.state.value.catalogRows.any { it.catalogId == "featured" && it.items.size == 100 } }
            assertEquals(1, facade!!.state.value.catalogRows.size)
            facade!!.dispatch(CoreCommand.LoadCatalog(nextPage = true))
            await { facade!!.state.value.catalogRows.any { row -> row.items.any { it.id == "tt9000100" } } }
            facade!!.dispatch(CoreCommand.Search("café & tea"))
            await { facade!!.state.value.searchQuery == "café & tea" && facade!!.state.value.searchRows.any { row -> row.items.any { it.name.contains("café & tea") } } }
            facade!!.dispatch(CoreCommand.SetLibraryMembership("movie", "tt1254207", true))
            facade!!.dispatch(CoreCommand.SetWatched("movie", "tt1254207", true))
            await { facade!!.state.value.library.any { it.id == "tt1254207" && it.watched } }
            facade!!.dispatch(CoreCommand.LoadStreams("series", "kitsu:123", "kitsu:123:7"))
            await { facade!!.state.value.streams.size == 2 && facade!!.state.value.streams.all { !it.loading } && facade!!.state.value.details != null }
            snapshot = facade!!.state.value
            assertEquals(listOf(5, 5), snapshot.streams.map { it.streams.size })
            assertEquals("Fixture Notice", snapshot.streams[0].streams[3].payload.str("name"))
            assertEquals(snapshot.streams[0].streams[0].payload["url"], snapshot.streams[0].streams[1].payload["url"])
            val requests = java.net.URI("$base/__requests").toURL().readText()
            assertTrue(requests.contains("/comet/s/fixture-secret-token/eyJrZXkiOiJhL2I9In0%3D/stream/series/kitsu%3A123%3A7.json"))
            assertFalse(requests.contains("/playback/direct"))
            assertFalse(requests.contains("/catalog/movie/search.json"))
            facade!!.dispatch(CoreCommand.LoadStreams("series", "kitsu:123", "kitsu:123:7", forceReload = true))
            await { facade!!.state.value.streams.size == 2 && facade!!.state.value.streams.all { !it.loading && it.streams.size == 5 } && facade!!.state.value.details?.id == "kitsu:123" }
            val retriedRequests = Json.parseToJsonElement(java.net.URI("$base/__requests").toURL().readText()).jsonObject.arr("requests")
            assertEquals(4, retriedRequests.count { (it as? JsonObject)?.str("path")?.contains("/stream/series/kitsu%3A123%3A7.json") == true })
            facade!!.dispatch(CoreCommand.SetLibraryMembership("series", "kitsu:123", true))
            val selection = SelectedStream("series", "kitsu:123:7", snapshot.streams[0].streams[0], 0, "kitsu:123")
            facade!!.dispatch(CoreCommand.StartPlayback(selection, "kitsu:123"))
            await { Json.parseToJsonElement(host.snapshot()).jsonObject.obj("player").obj("libraryItem").isNotEmpty() }
            facade!!.dispatch(CoreCommand.SetVideoParameters("0123456789abcdef", 4096, "fixture.mkv"))
            await { facade!!.state.value.subtitles.any { it.language == "eng" } }
            facade!!.dispatch(CoreCommand.ReportPlayback(90_000, 125_000, paused = true))
            await { facade!!.state.value.library.any { it.id == "kitsu:123" && it.positionMs == 90_000L } }
            val before = Json.parseToJsonElement(host.snapshot()).jsonObject
            assertTrue(before.obj("rememberedStreams").arr("items").isNotEmpty())
            // The facade hands the record on: the same video, the same addon, and a link that plays.
            val saved = facade!!.state.value.rememberedStreams.single { it.videoId == "kitsu:123:7" }
            assertEquals(listOf("series", "kitsu:123"), listOf(saved.type, saved.metaId))
            assertEquals(selection.stream.addonKey, saved.stream.addonKey)
            assertEquals(selection.stream.payload["url"], saved.stream.payload["url"])
            val ordered = facade!!.state.value.addons.map { it.key }.reversed()
            facade!!.dispatch(CoreCommand.ReorderAddons(ordered))
            assertEquals(ordered, facade!!.state.value.addons.map { it.key })
            val after = Json.parseToJsonElement(host.snapshot()).jsonObject
            assertEquals(before.obj("ctx").obj("profile").arr("addons").reversed(), after.obj("ctx").obj("profile").arr("addons").toList())
            assertEquals(before["library"], after["library"])
            assertEquals(before["rememberedStreams"], after["rememberedStreams"])
            val disabled = facade!!.state.value.addons.first { it.manifestId == "org.kleer.fixture.comet" }.key
            facade!!.dispatch(CoreCommand.SetAddonEnabled(disabled, false))
            facade!!.dispatch(CoreCommand.LoadStreams("movie", "tt1254207", "tt1254207"))
            await { facade!!.state.value.streams.size == 1 && !facade!!.state.value.streams.single().loading }
            assertFalse(facade!!.state.value.streams.any { it.addonKey == disabled })
            facade!!.close(); facade = null
            assertTrue(dir.listFiles()!!.all { !it.readBytes().toString(Charsets.ISO_8859_1).contains("fixture-secret-token") })
            host = NativeCoreHost.start(CoreStorage(dir) { key })
            facade = wrap(host)
            assertEquals(ordered, facade!!.state.value.addons.map { it.key })
            assertFalse(facade!!.state.value.addons.first { it.key == disabled }.enabled)
            assertTrue(facade!!.state.value.library.single { it.id == "tt1254207" }.watched)
            assertEquals(90_000L, facade!!.state.value.library.single { it.id == "kitsu:123" }.positionMs)
            facade!!.dispatch(CoreCommand.SetAddonEnabled(disabled, true))
            assertTrue(facade!!.state.value.addons.first { it.key == disabled }.enabled)
            assertEquals(ordered, facade!!.state.value.addons.map { it.key })
            assertFalse(facade!!.state.value.toString().contains("fixture-secret-token"))
        } finally { facade?.close(); server.destroy(); server.waitFor(); dir.deleteRecursively() }
    }
    private suspend fun await(predicate: () -> Boolean) = withTimeout(10_000) { while (!predicate()) delay(40) }
}
