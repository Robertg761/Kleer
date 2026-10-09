package app.kleer.core

import com.stremio.core.Storage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Real JNI assertions; neither Player, history, nor native storage acknowledgement is mocked. */
class CoreImportedPlaybackIntegrationTest {
    private val hash = "0123456789abcdef0123456789abcdef01234567"
    private class Memory : Storage {
        val values = ConcurrentHashMap<String, String>()
        val failLibrary = AtomicBoolean()
        val holdLibrary = AtomicBoolean()
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        override fun get(key: String): Storage.Result<String?> = Storage.Result.Ok(values[key])
        override fun set(key: String, value: String?): Storage.Result<Unit> {
            if (key == "library" || key == "library_recent") {
                if (failLibrary.get()) return Storage.Result.Err("private-storage-location")
                if (holdLibrary.get()) { entered.countDown(); check(release.await(15, TimeUnit.SECONDS)) }
            }
            if (value == null) values.remove(key) else values[key] = value
            return Storage.Result.Ok(Unit)
        }
    }
    private fun hostEnabled() = assumeTrue(System.getProperty("kleer.nativeHostTest", "false") == "true")
    private fun facade(host: NativeCoreHost, storage: Storage, hide: AtomicBoolean = AtomicBoolean()) = CoreFacade(object : CoreDriver {
        override fun snapshot(): String {
            val raw = Json.parseToJsonElement(host.snapshot()).jsonObject
            return if (hide.get()) JsonObject(raw + ("player" to JsonObject(raw.obj("player") + ("libraryItem" to JsonNull)))).toString() else raw.toString()
        }
        override fun dispatch(field: String, action: JsonObject) = host.dispatch(field, action.toString())
        override fun close() = host.close()
    }, storage = storage)
    private suspend fun waitFor(predicate: () -> Boolean) = withTimeout(10_000) { while (!predicate()) delay(20) }
    private suspend fun registered(core: CoreFacade): ImportedMedia {
        val result = core.registerImportedTorrent(hash, 0, "Imported video", ImportedSource.magnet("magnet:?xt=urn:btih:$hash"))
        assertTrue(result is ImportedMediaResult.Success)
        return (result as ImportedMediaResult.Success).media
    }
    @Test fun nativeInlineReadyThenNinetySecondsSurviveCoreRestartWithoutWatchlistMembership() = runBlocking<Unit> {
        hostEnabled(); val storage = Memory()
        var core: CoreFacade? = null
        try {
            val host = NativeCoreHost.start(storage); val current = facade(host, storage).also { core = it }
            val item = registered(current); val selection = current.selectImported(item)
            assertEquals(CoreCommandResult.Success, current.dispatchWithResult(CoreCommand.StartPlayback(selection, item.id)))
            val player = Json.parseToJsonElement(host.snapshot()).jsonObject.obj("player")
            assertEquals(item.id, player.obj("libraryItem").str("_id"))
            assertTrue(player.obj("libraryItem").bool("removed")); assertTrue(player.obj("libraryItem").bool("temp"))
            assertEquals("Ready", player.obj("metaItem").obj("content").str("type"))
            assertEquals(CoreCommandResult.Success, current.dispatchWithResult(CoreCommand.ReportPlayback(90_000, 180_000, paused = true)))
            current.dispatch(CoreCommand.StopPlayback); current.close(); core = null
            val nextHost = NativeCoreHost.start(storage); val next = facade(nextHost, storage).also { core = it }
            val restored = next.importedMedia().single(); val resumed = next.selectImported(restored)
            assertEquals(item.id, restored.id); assertEquals(90_000L, resumed.resumeMs)
            assertSame(restored, resumed.withResume(92_000).importedMedia)
            assertEquals(CoreCommandResult.Success, next.dispatchWithResult(CoreCommand.StartPlayback(resumed, restored.id)))
            val library = Json.parseToJsonElement(nextHost.snapshot()).jsonObject.obj("player").obj("libraryItem")
            assertTrue(library.bool("removed")); assertEquals(90_000L, library.obj("state").long("timeOffset"))
        } finally { core?.close() }
    }
    @Test fun forgedSelectionAndBadNativeLocalBindingsRejectWithoutReplacingCurrentPlayer() = runBlocking<Unit> {
        hostEnabled(); val storage = Memory(); val host = NativeCoreHost.start(storage); val core = facade(host, storage)
        try {
            val item = registered(core); val selected = core.selectImported(item)
            assertEquals(CoreCommandResult.Success, core.dispatchWithResult(CoreCommand.StartPlayback(selected, item.id)))
            val forged = SelectedStream("other", item.id, StreamDescriptor(IMPORT_ADDON_KEY, JsonObject(selected.stream.payload + ("localMeta" to item.metadata()))), 0, item.id)
            val result = core.dispatchWithResult(CoreCommand.StartPlayback(forged, item.id))
            assertEquals(CoreErrorCategory.INVALID_INPUT, (result as CoreCommandResult.Failure).error.category)
            val invalidSelections = listOf(
                SelectedStream("movie", item.id, selected.stream, 0, item.id, item),
                SelectedStream("other", "different", selected.stream, 0, item.id, item),
                SelectedStream("other", item.id, selected.stream, 0, "different", item),
                SelectedStream("other", item.id, StreamDescriptor(IMPORT_ADDON_KEY, obj("infoHash" to hash, "fileIdx" to 1)), 0, item.id, item))
            invalidSelections.forEach { invalid ->
                val failure = core.dispatchWithResult(CoreCommand.StartPlayback(invalid, item.id)) as CoreCommandResult.Failure
                assertEquals(CoreErrorCategory.INVALID_INPUT, failure.error.category)
            }
            val before = Json.parseToJsonElement(host.snapshot()).jsonObject.obj("player").obj("selected")
            val wrong = JsonObject(before + ("metaRequest" to request(IMPORT_BASE, "meta", "other", "kleer-import:wrong")))
            assertThrows(IllegalArgumentException::class.java) { host.dispatch("Player", obj("action" to "Load", "args" to obj("model" to "Player", "args" to wrong)).toString()) }
            assertEquals(before, Json.parseToJsonElement(host.snapshot()).jsonObject.obj("player").obj("selected"))
            val duplicate = JsonObject(item.metadata() + ("videos" to JsonArray(listOf(obj("id" to item.id, "title" to item.name), obj("id" to item.id, "title" to item.name)))))
            assertThrows(IllegalArgumentException::class.java) { host.dispatch("Player", obj("action" to "Load", "args" to obj("model" to "Player", "args" to JsonObject(before + ("localMeta" to duplicate)))).toString()) }
        } finally { core.close() }
    }
    @Test fun cancelledImportedStartupUnloadsRealPlayerAndCannotRestoreIt() = runBlocking<Unit> {
        hostEnabled(); val storage = Memory(); val host = NativeCoreHost.start(storage); val hidden = AtomicBoolean()
        val core = facade(host, storage, hidden)
        try {
            val item = registered(core); val selected = core.selectImported(item); hidden.set(true)
            val starting = launch { core.dispatchWithResult(CoreCommand.StartPlayback(selected, item.id)) }
            waitFor { Json.parseToJsonElement(host.snapshot()).jsonObject.obj("player").obj("selected").isNotEmpty() }
            starting.cancelAndJoin(); hidden.set(false)
            waitFor { Json.parseToJsonElement(host.snapshot()).jsonObject.obj("player").obj("selected").isEmpty() }
            assertEquals(CoreCommandResult.Success, core.dispatchWithResult(CoreCommand.StartPlayback(selected, item.id)))
        } finally { core.close() }
    }
    @Test fun failedImportedProgressPersistsOnlyAfterActualNativeRetryAcknowledgement() = runBlocking<Unit> {
        hostEnabled(); val storage = Memory(); val host = NativeCoreHost.start(storage); val core = facade(host, storage)
        try {
            val item = registered(core); val selected = core.selectImported(item)
            assertEquals(CoreCommandResult.Success, core.dispatchWithResult(CoreCommand.StartPlayback(selected, item.id)))
            storage.failLibrary.set(true)
            assertEquals(CoreCommandResult.Success, core.dispatchWithResult(CoreCommand.ReportPlayback(90_000, 180_000, paused = true)))
            waitFor { core.state.value.errors.any { it.requestKey == "runtime-library" } }
            core.dispatch(CoreCommand.StopPlayback)
            storage.failLibrary.set(false); storage.holdLibrary.set(true)
            assertEquals(CoreCommandResult.Success, core.dispatchWithResult(CoreCommand.RetryLibraryPersistence))
            withContext(Dispatchers.IO) { assertTrue(storage.entered.await(5, TimeUnit.SECONDS)) }
            assertTrue(core.state.value.errors.any { it.requestKey == "runtime-library" })
            storage.holdLibrary.set(false); storage.release.countDown()
            waitFor { core.state.value.errors.none { it.requestKey == "runtime-library" } }
            assertEquals(90_000L, core.selectImported(item).resumeMs)
            assertTrue(storage.values.filterKeys { it == "library" || it == "library_recent" }.values.any { it.contains("90000") })
        } finally { storage.failLibrary.set(false); storage.holdLibrary.set(false); storage.release.countDown(); core.close() }
    }
}
