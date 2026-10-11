package app.kleer.core

import com.stremio.core.Storage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ImportRemovalTest {
    private class Memory : Storage {
        val values = mutableMapOf<String, String>()
        var fail = false
        override fun get(key: String): Storage.Result<String?> = Storage.Result.Ok(values[key])
        override fun set(key: String, value: String?): Storage.Result<Unit> {
            if (fail) return Storage.Result.Err("private-storage-error")
            if (value == null) values.remove(key) else values[key] = value
            return Storage.Result.Ok(Unit)
        }
    }
    private class Driver : CoreDriver {
        var id = ""
        var active = false
        var rejectRemoval = false
        val actions = mutableListOf<String>()
        override fun snapshot() = buildJsonObject {
            putJsonObject("ctx") { putJsonObject("library") { putJsonObject("items") {
                if (id.isNotEmpty()) putJsonObject(id) {
                    put("_id", id); put("type", "other"); put("name", "Saved video"); put("removed", false)
                    putJsonObject("state") { put("video_id", id); put("timeOffset", 30000); put("duration", 60000) }
                }
            } } }
            if (active) putJsonObject("player") { putJsonObject("selected") {
                putJsonObject("localMeta") { put("id", id) }
            } }
        }.toString()
        override fun dispatch(field: String, action: JsonObject) {
            val name = action["args"]?.jsonObject?.get("action")?.jsonPrimitive?.content ?: return
            actions += name
            if (name == "RemoveFromLibrary" && rejectRemoval) throw IllegalStateException("private-native-error")
        }
        override fun close() {}
    }
    private val hash = "0123456789abcdef0123456789abcdef01234567"

    @Test fun registryWriteFailureRetainsReferenceForIdempotentRetry() = runBlocking {
        val storage = Memory(); val driver = Driver(); val core = CoreFacade(driver, storage = storage)
        try {
            val item = (core.registerImportedTorrent(hash, 0, "Saved video", ImportedSource.magnet("magnet:?xt=urn:btih:$hash")) as ImportedMediaResult.Success).media
            driver.id = item.id
            storage.fail = true
            assertTrue(core.removeImported(item.id) is CoreCommandResult.Failure)
            assertEquals(item.id, core.importedMedia().single().id)
            storage.fail = false
            driver.actions.clear()
            assertEquals(CoreCommandResult.Success, core.removeImported(item.id))
            assertTrue(core.importedMedia().isEmpty())
            assertEquals(listOf("RewindLibraryItem", "RemoveFromLibrary"), driver.actions)
            assertTrue(core.state.value.errors.none { it.requestKey == "import-registry" })
        } finally { core.close() }
    }

    @Test fun failedNativeCleanupRetainsReferenceAndCanBeRetriedAfterRestart() = runBlocking {
        val storage = Memory(); val driver = Driver(); var core = CoreFacade(driver, storage = storage)
        try {
            val item = (core.registerImportedTorrent(hash, 0, "Saved video", ImportedSource.magnet("magnet:?xt=urn:btih:$hash")) as ImportedMediaResult.Success).media
            driver.id = item.id; driver.rejectRemoval = true
            assertTrue(core.removeImported(item.id) is CoreCommandResult.Failure)
            assertEquals(item.id, core.importedMedia().single().id)
            core.close()
            core = CoreFacade(driver, storage = storage)
            assertEquals(item.id, core.importedMedia().single().id)
            driver.rejectRemoval = false; driver.actions.clear()
            assertEquals(CoreCommandResult.Success, core.removeImported(item.id))
            assertEquals(listOf("RewindLibraryItem", "RemoveFromLibrary"), driver.actions)
        } finally { core.close() }
    }

    @Test fun currentlySelectedImportCannotBeRemoved() = runBlocking {
        val storage = Memory(); val driver = Driver(); val core = CoreFacade(driver, storage = storage)
        try {
            val item = (core.registerImportedTorrent(hash, 0, "Saved video", ImportedSource.magnet("magnet:?xt=urn:btih:$hash")) as ImportedMediaResult.Success).media
            driver.id = item.id; driver.active = true
            assertTrue(core.removeImported(item.id) is CoreCommandResult.Failure)
            assertEquals(item.id, core.importedMedia().single().id)
            assertTrue(driver.actions.isEmpty())
        } finally { core.close() }
    }
}
