package app.kleer.core

import com.stremio.core.Storage
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class CoreRetryIntegrationTest {
    @Test fun realCoreRetriesRejectStaleResultsAndExposeAsyncFailures() = runBlocking {
        assumeTrue(System.getProperty("kleer.nativeHostTest", "false") == "true")
        val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }.first { File(it, "fixtures/server.py").exists() }
        val server = ProcessBuilder("python3", "core-bridge/src/test/resources/retry_server.py").directory(root).redirectErrorStream(true).start()
        val base = server.inputStream.bufferedReader().readLine()
        val values = ConcurrentHashMap<String, String>()
        val failWrites = java.util.concurrent.atomic.AtomicBoolean(false)
        val storage = object : Storage {
            override fun get(key: String): Storage.Result<String?> = Storage.Result.Ok(values[key])
            override fun set(key: String, value: String?): Storage.Result<Unit> {
                if (failWrites.get() && key != "kleer_addons") return Storage.Result.Err("fixture-secret-token")
                if (value == null) values.remove(key) else values[key] = value
                return Storage.Result.Ok(Unit)
            }
        }
        var core: CoreFacade? = null
        try {
            val profile = NativeCoreHost.start(storage).use { Json.parseToJsonElement(it.snapshot()).jsonObject.obj("ctx").obj("profile") }
            values["profile"] = JsonObject(profile + ("addons" to JsonArray(emptyList()))).toString()
            val host = NativeCoreHost.start(storage)
            core = CoreFacade(object : CoreDriver {
                override fun snapshot() = host.snapshot()
                override fun revision() = host.revision()
                override fun dispatch(field: String, action: JsonObject) = host.dispatch(field, action.toString())
                override fun close() = host.close()
            }, storage = storage)
            fun native(field: String, action: String) = host.dispatch(field, action)
            fun get(path: String) = java.net.URI(base + path).toURL().readText()
            fun count(path: String) = Json.parseToJsonElement(get("/counts")).jsonObject.long(path)
            assertNull(core.previewAddon("$base/retry/manifest.json"))
            assertNotNull(core.previewAddon("$base/retry/manifest.json"))
            assertEquals(2L, count("/retry/manifest.json"))

            // Manifest A -> unload -> A. The old failure must not finish the new Loading descriptor.
            val manifestAction = """{"action":"Load","args":{"model":"AddonDetails","args":{"transportUrl":"$base/race/manifest.json"}}}"""
            native("AddonDetails", manifestAction)
            await { count("/race/manifest.json") == 1L }
            native("AddonDetails", """{"action":"Unload"}""")
            native("AddonDetails", manifestAction)
            await { count("/race/manifest.json") == 2L }
            get("/release/manifest-old"); delay(250); get("/release/manifest-new")
            await { Json.parseToJsonElement(host.snapshot()).jsonObject.obj("addonDetails").obj("remoteAddon").obj("content").str("type") == "Ready" }

            core.dispatch(CoreCommand.InstallAddon("$base/manifest.json"))
            // A slow preview must let both the command and the background poll publish a catalog.
            val preview = async { core.previewAddon("$base/pending/manifest.json") }
            try {
                await { count("/pending/manifest.json") == 1L }
                withTimeout(3_000) {
                    core.dispatch(CoreCommand.LoadCatalog())
                    await { count("/catalog/movie/slow.json") == 1L && core.state.value.catalogRows.any { it.catalogId == "healthy" && it.items.isNotEmpty() } }
                }
                assertTrue(preview.isActive)
            } finally { get("/release/preview") }
            assertNotNull(preview.await())
            val healthyBefore = core.state.value.catalogRows.single { it.catalogId == "healthy" }.items.map { it.id }
            val slowKey = core.state.value.catalogRows.single { it.catalogId == "slow" }.key
            core.dispatch(CoreCommand.RetryCatalog(slowKey))
            await { count("/catalog/movie/slow.json") == 2L }
            assertEquals(healthyBefore, core.state.value.catalogRows.single { it.catalogId == "healthy" }.items.map { it.id })
            get("/release/catalog-old"); delay(250); get("/release/catalog-new")
            await { core.state.value.catalogRows.any { it.catalogId == "slow" && it.items.any { item -> item.name == "New response" } } }
            assertEquals(1L, count("/catalog/movie/healthy.json"))

            // A real asynchronous storage callback fails after initialization; no dispatch throw is required.
            failWrites.set(true)
            core.dispatch(CoreCommand.SetLibraryMembership("movie", "tt1234567", true))
            await { core.state.value.errors.any { it.category == CoreErrorCategory.STORAGE } }
            assertFalse(core.state.value.errors.toString().contains("fixture-secret-token"))
            assertFalse(host.snapshot().contains("fixture-secret-token"))
            failWrites.set(false)
            core.dispatch(CoreCommand.SetLibraryMembership("movie", "tt1234567", false))
            await { core.state.value.errors.none { it.category == CoreErrorCategory.STORAGE } }
            native("Ctx", """{"action":"Ctx","args":{"action":"RemoveFromLibrary","args":"missing-secret-id"}}""")
            await { core.state.value.errors.any { it.operation == CoreOperation.LIBRARY } }
            assertFalse(core.state.value.errors.toString().contains("missing-secret-id"))
        } finally { failWrites.set(false); core?.close(); server.destroy(); server.waitFor() }
    }
    private suspend fun await(predicate: () -> Boolean) = withTimeout(10_000) { while (!predicate()) delay(30) }
}
