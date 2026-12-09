package app.kleer.core

import app.kleer.playback.*
import com.stremio.core.Storage
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Real JNI/storage/facade/controller subscription. Only the Android decoding engine is replaced. */
@OptIn(ExperimentalCoroutinesApi::class)
class CorePlaybackPersistenceIntegrationTest {
    private class Engine : PlaybackEngine {
        var prepared = false
        override var positionMs = 0L
        override val durationMs = 125_000L
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) { prepared = true; listener(EngineEvent.Playing) }
        override fun play() {}
        override fun pause() {}
        override fun seekTo(positionMs: Long) { this.positionMs = positionMs }
        override fun selectAudio(trackId: String) {}
        override fun selectSubtitle(trackId: String?) {}
        override fun release() {}
    }

    @Test fun lateStoppedProgressFailureIsPresentedAndRetryActuallyPersistsUnchangedNativeLibrary() = runBlocking {
        assumeTrue(System.getProperty("kleer.nativeHostTest", "false") == "true")
        val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }.first { File(it, "fixtures/server.py").exists() }
        val server = ProcessBuilder("python3", "-m", "fixtures.server", "--port", "0").directory(root).redirectErrorStream(true).start()
        val base = server.inputStream.bufferedReader().readLine().substringAfter("Fixture server: ")
        val values = ConcurrentHashMap<String, String>()
        val failLibrary = AtomicBoolean(false)
        val blockRetry = AtomicBoolean(false)
        val failureGate = CountDownLatch(1)
        val retryGate = CountDownLatch(1)
        val retryEntered = CountDownLatch(1)
        val failedWrites = AtomicInteger()
        val successfulWrites = AtomicInteger()
        val storage = object : Storage {
            override fun get(key: String): Storage.Result<String?> = Storage.Result.Ok(values[key])
            override fun set(key: String, value: String?): Storage.Result<Unit> {
                if (key == "library" || key == "library_recent") {
                    if (failLibrary.get()) {
                        check(failureGate.await(15, TimeUnit.SECONDS))
                        failedWrites.incrementAndGet()
                        return Storage.Result.Err("fixture-private-storage-error")
                    }
                    if (blockRetry.get()) { retryEntered.countDown(); check(retryGate.await(15, TimeUnit.SECONDS)) }
                    successfulWrites.incrementAndGet()
                }
                if (value == null) values.remove(key) else values[key] = value
                return Storage.Result.Ok(Unit)
            }
        }
        val scheduler = TestCoroutineScheduler()
        val playbackScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
        suspend fun await(predicate: () -> Boolean) = withTimeout(12_000) {
            while (true) { scheduler.runCurrent(); if (predicate()) break; delay(20) }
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
            facade.dispatch(CoreCommand.LoadStreams("series", "kitsu:123", "kitsu:123:7"))
            await { facade.state.value.details?.id == "kitsu:123" && facade.state.value.streams.any { !it.loading && it.streams.isNotEmpty() } }
            val stream = facade.state.value.streams.first { it.streams.isNotEmpty() }.streams.first()
            val accepted = CompletableDeferred<CoreCommandResult>()
            val retryAccepted = CompletableDeferred<CoreCommandResult>()
            val engine = Engine()
            val controller = PlaybackController(playbackScope, { engine }, { command ->
                facade.dispatchWithResult(command).also { result ->
                    if (command is CoreCommand.ReportPlayback) accepted.complete(result)
                    if (command is CoreCommand.RetryLibraryPersistence) retryAccepted.complete(result)
                }
            }, runtimeErrors = facade.state.map { it.errors })
            controller.play(SelectedStream("series", "kitsu:123:7", stream, 0, "kitsu:123"))
            await { engine.prepared && Json.parseToJsonElement(host.snapshot()).jsonObject.obj("player").obj("libraryItem").isNotEmpty() }
            failLibrary.set(true)
            engine.positionMs = 90_000
            controller.pause()
            await { accepted.isCompleted }
            assertEquals(CoreCommandResult.Success, accepted.await())
            assertEquals(0, failedWrites.get()) // Real storage completion is still blocked after acceptance.
            assertNull(controller.state.value.progressFailure)
            controller.stop()
            await { Json.parseToJsonElement(host.snapshot()).jsonObject.obj("player").obj("selected").isEmpty() }
            assertEquals(PlaybackPhase.IDLE, controller.state.value.phase)
            failureGate.countDown()
            await { failedWrites.get() > 0 && controller.state.value.progressFailure == CoreErrorCategory.STORAGE }
            assertTrue(controller.state.value.canRetryProgress)
            assertTrue(facade.state.value.errors.any { it.requestKey == "runtime-library" })
            assertFalse(controller.state.value.toString().contains("fixture-private-storage-error"))
            val libraryBefore = Json.parseToJsonElement(host.snapshot()).jsonObject.obj("library")
            assertEquals(90_000L, libraryBefore.obj("items").obj("kitsu:123").obj("state").long("timeOffset"))
            val writesBefore = successfulWrites.get()
            failLibrary.set(false)
            blockRetry.set(true)
            controller.retryProgress()
            await { retryAccepted.isCompleted && retryEntered.count == 0L }
            assertEquals(CoreCommandResult.Success, retryAccepted.await())
            assertEquals(CoreErrorCategory.STORAGE, controller.state.value.progressFailure) // Acceptance cannot dismiss it.
            assertEquals(writesBefore, successfulWrites.get())
            retryGate.countDown()
            await { successfulWrites.get() >= writesBefore + 2 && facade.state.value.errors.none { it.requestKey == "runtime-library" } && controller.state.value.progressFailure == null }
            assertEquals(libraryBefore, Json.parseToJsonElement(host.snapshot()).jsonObject.obj("library"))
            val persisted = Json.parseToJsonElement(requireNotNull(values["library_recent"])).jsonObject
            assertEquals(90_000L, persisted.obj("items").obj("kitsu:123").obj("state").long("timeOffset"))
            assertFalse(controller.state.value.canRetryProgress)
            val requests = java.net.URI("$base/__requests").toURL().readText()
            assertFalse(requests.contains("/playback/direct"))
        } finally {
            failLibrary.set(false); blockRetry.set(false); failureGate.countDown(); retryGate.countDown()
            playbackScope.cancel(); scheduler.runCurrent(); core?.close()
            server.destroy(); server.waitFor()
        }
    }
}
