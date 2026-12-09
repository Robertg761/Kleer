package app.kleer.core

import app.kleer.playback.*
import com.stremio.core.Storage
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Real native Player and sidecars; the engine spy never fetches media. */
@OptIn(ExperimentalCoroutinesApi::class)
class CoreFinalReviewIntegrationTest {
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
    private class Fixture : AutoCloseable {
        val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }.first { File(it, "fixtures/server.py").exists() }
        val server = ProcessBuilder("python3", "core-bridge/src/test/resources/final_review_server.py").directory(root).redirectErrorStream(true).start()
        val base = server.inputStream.bufferedReader().readLine()
        val values = ConcurrentHashMap<String, String>()
        val failProfile = java.util.concurrent.atomic.AtomicBoolean(false)
        val blockProfile = java.util.concurrent.atomic.AtomicBoolean(false)
        val profileEntered = java.util.concurrent.CountDownLatch(1)
        val profileGate = java.util.concurrent.CountDownLatch(1)
        val storage = object : Storage {
            override fun get(key: String): Storage.Result<String?> = Storage.Result.Ok(values[key])
            override fun set(key: String, value: String?): Storage.Result<Unit> {
                if (key == "profile") {
                    if (failProfile.get()) return Storage.Result.Err("fixture-private-storage")
                    if (blockProfile.get()) { profileEntered.countDown(); check(profileGate.await(15, java.util.concurrent.TimeUnit.SECONDS)) }
                }
                if (value == null) values.remove(key) else values[key] = value
                return Storage.Result.Ok(Unit)
            }
        }
        val host: NativeCoreHost
        val core: CoreFacade
        val scheduler = TestCoroutineScheduler()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
        init {
            val profile = NativeCoreHost.start(storage).use { Json.parseToJsonElement(it.snapshot()).jsonObject.obj("ctx").obj("profile") }
            values["profile"] = JsonObject(profile + ("addons" to JsonArray(emptyList()))).toString()
            host = NativeCoreHost.start(storage)
            core = CoreFacade(object : CoreDriver {
                override fun snapshot() = host.snapshot()
                override fun revision() = host.revision()
                override fun dispatch(field: String, action: JsonObject) = host.dispatch(field, action.toString())
                override fun close() = host.close()
            }, storage = storage)
        }
        fun get(path: String) = java.net.URI(base + path).toURL().readText()
        fun metadataCount() = Json.parseToJsonElement(get("/counts")).jsonObject.entries.filter { it.key.startsWith("/meta/movie/") }.sumOf { it.value.jsonPrimitive.long }
        suspend fun await(predicate: () -> Boolean) = withTimeout(10_000) { while (true) { scheduler.runCurrent(); if (predicate()) break; delay(20) } }
        suspend fun sources(): SelectedStream {
            core.dispatch(CoreCommand.InstallAddon("$base/manifest.json"))
            core.dispatch(CoreCommand.LoadStreams("movie", "unsaved:opaque", "unsaved:opaque"))
            await { core.state.value.details != null && core.state.value.streams.size == 2 && core.state.value.streams.none { it.loading } }
            return SelectedStream("movie", "unsaved:opaque", core.state.value.streams.first().streams.first(), 0, "unsaved:opaque")
        }
        override fun close() {
            get("/release/player-failure"); get("/release/player-recovery")
            failProfile.set(false); blockProfile.set(false); profileGate.countDown()
            scope.cancel(); scheduler.runCurrent(); core.close(); server.destroy(); server.waitFor()
        }
    }
    @Test fun realCorePreservesBothOriginsFromOneProvider() = runBlocking {
        assumeTrue(System.getProperty("kleer.nativeHostTest", "false") == "true")
        Fixture().use { fixture ->
            fixture.sources()
            val groups = fixture.core.state.value.streams
            assertEquals(listOf("Fetched", "Fetched duplicate", "Embedded"), groups.flatMap { it.streams }.map { it.payload.str("name") })
            assertEquals(2, groups.map { it.key }.toSet().size)
            assertEquals(listOf(StreamOrigin.FETCHED, StreamOrigin.EMBEDDED), groups.map { it.origin })
            assertEquals(42L, groups.first().streams.first().payload.long("futureField"))
            assertTrue(groups.last().streams.single().payload.str("url")!!.contains("/embedded?token="))
            assertFalse(fixture.get("/counts").contains("/fetched?"))
            assertFalse(fixture.get("/counts").contains("/embedded?"))
        }
    }
    @Test fun unsavedTitleWaitsForActualPlayerMetadataFailureAndRecoveryBeforePreparingEngine() = runBlocking {
        assumeTrue(System.getProperty("kleer.nativeHostTest", "false") == "true")
        Fixture().use { fixture ->
            val selection = fixture.sources()
            assertTrue(fixture.core.state.value.library.isEmpty())
            val engine = Engine()
            val starts = java.util.concurrent.CopyOnWriteArrayList<CoreCommandResult>()
            val controller = PlaybackController(fixture.scope, { engine }, { command ->
                fixture.core.dispatchWithResult(command).also { if (command is CoreCommand.StartPlayback) starts += it }
            })
            controller.play(selection)
            fixture.await { fixture.metadataCount() == 2L || controller.state.value.phase == PlaybackPhase.FAILED }
            assertEquals("Player start failure: ${fixture.core.state.value.errors}", 2L, fixture.metadataCount())
            assertFalse("Engine must wait for native Player library identity", engine.prepared)
            assertEquals(PlaybackPhase.RESOLVING, controller.state.value.phase)
            fixture.get("/release/player-failure")
            fixture.await { controller.state.value.phase == PlaybackPhase.FAILED || engine.prepared }
            assertEquals(PlaybackPhase.FAILED, controller.state.value.phase)
            assertEquals(PlaybackFailure.CORE_STARTUP, controller.state.value.failure)
            assertEquals(CoreErrorCategory.NETWORK, (starts.single() as CoreCommandResult.Failure).error.category)
            assertFalse(engine.prepared)
            controller.play(selection)
            fixture.await { fixture.metadataCount() == 3L }
            assertFalse(engine.prepared)
            fixture.get("/release/player-recovery")
            fixture.await { engine.prepared }
            val player = Json.parseToJsonElement(fixture.host.snapshot()).jsonObject.obj("player")
            assertEquals("unsaved:opaque", player.obj("libraryItem").str("_id"))
            engine.positionMs = 90_000
            controller.pause()
            fixture.await { fixture.values["library_recent"]?.let { Json.parseToJsonElement(it).jsonObject.obj("items").obj("unsaved:opaque").obj("state").long("timeOffset") == 90_000L } == true }
            assertTrue(fixture.core.state.value.library.any { it.id == "unsaved:opaque" && it.positionMs == 90_000L })
            controller.stop(); fixture.scheduler.runCurrent()
        }
    }
    @Test fun profileRetryPersistsUnchangedAuthoritativeStateAndWaitsForNativeAcknowledgement() = runBlocking {
        assumeTrue(System.getProperty("kleer.nativeHostTest", "false") == "true")
        Fixture().use { fixture ->
            fixture.failProfile.set(true)
            fixture.core.dispatch(CoreCommand.InstallAddon("${fixture.base}/manifest.json"))
            fixture.await { fixture.core.state.value.errors.any { it.requestKey == "runtime-profile" } }
            val before = Json.parseToJsonElement(fixture.host.snapshot()).jsonObject.obj("ctx").obj("profile")
            assertFalse(fixture.core.state.value.errors.toString().contains("fixture-private"))
            fixture.failProfile.set(false); fixture.blockProfile.set(true)
            val accepted = fixture.core.dispatchWithResult(CoreCommand.RetryProfilePersistence) == CoreCommandResult.Success
            assertTrue("Core must support retrying authoritative profile persistence without replaying addon actions", accepted)
            fixture.await { fixture.profileEntered.count == 0L }
            assertTrue(fixture.core.state.value.errors.any { it.requestKey == "runtime-profile" })
            fixture.profileGate.countDown()
            fixture.await { fixture.core.state.value.errors.none { it.requestKey == "runtime-profile" } }
            assertEquals(before, Json.parseToJsonElement(fixture.values.getValue("profile")))
            assertEquals(before, Json.parseToJsonElement(fixture.host.snapshot()).jsonObject.obj("ctx").obj("profile"))
        }
    }
    @Test fun stoppingDuringNativeMetadataCancelsStartupWithoutPreparingEngine() = runBlocking {
        assumeTrue(System.getProperty("kleer.nativeHostTest", "false") == "true")
        Fixture().use { fixture ->
            val selection = fixture.sources()
            val engine = Engine()
            val results = java.util.concurrent.CopyOnWriteArrayList<CoreCommandResult>()
            val cancelled = CompletableDeferred<CoreErrorCategory?>()
            val controller = PlaybackController(fixture.scope, { engine }, { command ->
                try { fixture.core.dispatchWithResult(command).also { if (command is CoreCommand.StartPlayback) results += it } }
                catch (failure: CancellationException) {
                    cancelled.complete(fixture.core.state.value.errors.firstOrNull { it.operation == CoreOperation.PLAYBACK }?.category)
                    throw failure
                }
            })
            controller.play(selection)
            fixture.await { fixture.metadataCount() == 2L }
            controller.stop()
            fixture.await { Json.parseToJsonElement(fixture.host.snapshot()).jsonObject.obj("player").obj("selected").isEmpty() }
            assertFalse(engine.prepared)
            assertEquals(PlaybackPhase.IDLE, controller.state.value.phase)
            // The cancelled start resumes on the test scheduler, which only fixture.await runs.
            fixture.await { cancelled.isCompleted }
            assertEquals(CoreErrorCategory.CANCELLED, cancelled.await())
            fixture.get("/release/player-failure")
            fixture.get("/release/player-recovery")
            controller.play(selection)
            fixture.await { engine.prepared }
            assertEquals(CoreCommandResult.Success, results.last())
            controller.stop(); fixture.scheduler.runCurrent()
        }
    }

}
