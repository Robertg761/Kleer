package app.kleer.playback

import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.kleer.core.*
import app.kleer.playback.torrent.*
import app.kleer.testfixture.LocalTorrentFixture
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.*

/** Real native sessions + production core/controller/engine. No surface: audio decode, NOT rendered video evidence. */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class TorrentDecoderJourneyTest {
    @get:Rule val foreground = ActivityScenarioRule(PlaybackTestActivity::class.java)

    @Test fun unavailablePieceRecoversAndDecodesEofMetadataWithoutSurface() = run(false)
    @Test fun cancelledUnavailablePieceCannotCreateLatePlayerOrKeepNativeStorage() = run(true)

    private fun run(cancelWhileWaiting: Boolean) = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val fixture = LocalTorrentFixture(context, instrumentation.context.assets.open("torrent-journey/test-pattern.mp4").use { it.readBytes() })
        val root = File(context.cacheDir, "decoder-journey-${UUID.randomUUID()}").apply { mkdirs() }
        val captures = CopyOnWriteArrayList<Captured>()
        val coordinator = TorrentSessionCoordinator { _, source ->
            require(source is TorrentSource.InfoHash && source.infoHash == fixture.hash && source.fileIndex == 0)
            require(source.sources == listOf("tracker:${fixture.trackerUrl}"))
            val storage = TorrentStorage(root)
            val manager = SessionManager()
            val backend = LibtorrentBackend({ LocalTorrentFixture.loopbackSettings() }, { params ->
                params.setFlags(params.flags.or_(TorrentFlags.DISABLE_DHT).or_(TorrentFlags.DISABLE_LSD).or_(TorrentFlags.DISABLE_PEX))
            }, stalledAfterMs = 1_000, manager = manager)
            TorrentSession(source, storage, backend).also { captures += Captured(it, storage, manager) }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val engineCreations = AtomicInteger()
        val playerCreations = AtomicInteger()
        val audioDecoders = AtomicInteger()
        var native: ExoPlayer? = null
        var controller: PlaybackController? = null
        var core: CoreFacade? = null
        var originalKeys = emptySet<String>()
        var originallyEnabled = emptyList<String>()
        try {
            fixture.start()
            val readyCore = CoreFacade.open(context).also { core = it }
            originalKeys = readyCore.state.value.addons.map { it.key }.toSet()
            originallyEnabled = readyCore.state.value.addons.filter { it.enabled }.map { it.key }
            originallyEnabled.forEach { assertEquals(CoreCommandResult.Success, readyCore.dispatchWithResult(CoreCommand.SetAddonEnabled(it, false))) }
            assertEquals(CoreCommandResult.Success, readyCore.dispatchWithResult(CoreCommand.InstallAddon(fixture.manifestUrl)))
            LocalTorrentFixture.await { readyCore.state.value.addons.any { it.manifestId == fixture.addonId } }
            assertEquals(CoreCommandResult.Success, readyCore.dispatchWithResult(CoreCommand.LoadDetails("movie", fixture.id)))
            assertEquals(CoreCommandResult.Success, readyCore.dispatchWithResult(CoreCommand.LoadStreams("movie", fixture.id, fixture.id)))
            LocalTorrentFixture.await { readyCore.state.value.streams.any { it.streams.size == 2 } }
            val addonKey = readyCore.state.value.addons.single { it.manifestId == fixture.addonId }.key
            val stream = readyCore.state.value.streams.single { it.addonKey == addonKey }.streams.single { it.payload["infoHash"] != null }
            val selected = SelectedStream("movie", fixture.id, stream, 0, fixture.id)
            assertTrue(captures.isEmpty()); assertEquals(0, fixture.announces.get())
            withContext(Dispatchers.Main) {
                controller = PlaybackController(scope, {
                    engineCreations.incrementAndGet()
                    Media3Engine(context, { current ->
                        native = current
                        if (current != null) {
                            playerCreations.incrementAndGet()
                            current.addAnalyticsListener(object : AnalyticsListener {
                                override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                                    initializedTimestampMs: Long, initializationDurationMs: Long) { audioDecoders.incrementAndGet() }
                            })
                        }
                    }, { cacheRoot, source ->
                        val session = coordinator.open(cacheRoot, source)
                        session.awaitReady() // Actual native magnet metadata and validated file layout.
                        fixture.pauseSeed() // Before Media3 can request its first verified piece.
                        val capture = captures.single()
                        val handle = requireNotNull(capture.manager.find(fixture.info.infoHash()))
                        assertEquals(0L, handle.status().totalPayloadDownload())
                        assertFalse(handle.havePiece(fixture.info.numPieces() - 1))
                        session
                    })
                }, readyCore::dispatchWithResult, runtimeErrors = readyCore.state.map { it.errors })
                controller!!.play(selected) // Only this explicit action can acknowledge core and open native media.
            }
            val player = requireNotNull(controller)
            LocalTorrentFixture.await(45_000) {
                assertNotEquals(PlaybackPhase.FAILED, player.state.value.phase)
                player.state.value.sourceStatus == TorrentPlaybackStatus.STALLED
            }
            assertEquals(1, engineCreations.get()); assertEquals(1, playerCreations.get())
            assertEquals(0, audioDecoders.get())
            assertEquals(0L, player.state.value.durationMs)
            assertEquals(0L, player.state.value.positionMs)
            assertTrue(captures.single().manager.isRunning)
            if (cancelWhileWaiting) {
                withContext(Dispatchers.Main) { player.stop() }
                assertEquals(CoreCommandResult.Success, player.awaitStopped())
                LocalTorrentFixture.await { captures.all { !it.manager.isRunning && !it.storage.directory.exists() } }
                fixture.resumeSeed()
                delay(1_500) // Bounded late-callback observation after actual native destructor/cleanup.
                assertEquals(1, playerCreations.get()); assertEquals(PlaybackPhase.IDLE, player.state.value.phase)
                assertNull(native)
                assertEquals(0, audioDecoders.get())
            } else {
                fixture.resumeSeed()
                val handle = requireNotNull(captures.single().manager.find(fixture.info.infoHash()))
                handle.swig().connect_peer(TcpEndpoint("127.0.0.1", fixture.seedPort).swig())
                LocalTorrentFixture.await(45_000) {
                    assertNotEquals("Actual Media3 decode failed", PlaybackPhase.FAILED, player.state.value.phase)
                    player.state.value.phase == PlaybackPhase.PLAYING && player.state.value.positionMs >= 1_000
                }
                assertTrue(audioDecoders.get() > 0)
                withContext(Dispatchers.Main) {
                    val counters = requireNotNull(native?.audioDecoderCounters)
                    counters.ensureUpdated()
                    assertTrue("Actual audio output buffers required", counters.renderedOutputBufferCount > 0)
                    assertFalse("Extractor must expose actual tracks", native!!.currentTracks.isEmpty)
                }
                assertTrue(player.state.value.durationMs in 124_000..126_000)
                assertTrue("EOF metadata was actually downloaded", handle.havePiece(fixture.info.numPieces() - 1))
                assertTrue(handle.status().totalPayloadDownload() > 0)
                assertEquals(0, fixture.httpReads.get())
                withContext(Dispatchers.Main) { player.seekTo(90_000) }
                LocalTorrentFixture.await { player.state.value.positionMs >= 90_000 }
                withContext(Dispatchers.Main) { player.pause() }
                LocalTorrentFixture.await { readyCore.state.value.library.any { it.id == fixture.id && it.positionMs >= 90_000 } }
                assertNull(player.state.value.progressFailure)
                withContext(Dispatchers.Main) { player.stop() }
                assertEquals(CoreCommandResult.Success, player.awaitStopped())
                LocalTorrentFixture.await { captures.all { !it.manager.isRunning && !it.storage.directory.exists() } }
            }
        } catch (timeout: TimeoutCancellationException) {
            // Log once before cleanup, using only counters, enum names and native numeric state.
            // This distinguishes core admission, metadata resolution and actual decoder waits.
            val playback = controller?.state?.value
            val sessions = captures.take(2).map { captured ->
                val status = runCatching {
                    if (captured.manager.isRunning) captured.manager.find(fixture.info.infoHash())?.status() else null
                }.getOrNull()
                "session=${captured.session.state.value.javaClass.simpleName}" +
                    ",running=${captured.manager.isRunning},native=${status?.state()}" +
                    ",metadata=${status?.hasMetadata()},peers=${status?.numPeers()}" +
                    ",wanted=${status?.totalWanted()},payload=${status?.totalPayloadDownload()}" +
                    ",error=${status?.errorCode()?.value}"
            }
            val diagnostic = "phase=${playback?.phase} source=${playback?.sourceStatus} " +
                "engines=${engineCreations.get()} players=${playerCreations.get()} decoders=${audioDecoders.get()} " +
                "announces=${fixture.announces.get()} httpReads=${fixture.httpReads.get()} " +
                "coreErrors=${core?.state?.value?.errors?.take(4)?.map { it.category }} sessions=$sessions"
            android.util.Log.e("TorrentDecoderProbe", diagnostic)
            timeout.addSuppressed(AssertionError(diagnostic))
            throw timeout
        } finally {
            withContext(NonCancellable + Dispatchers.Main) { controller?.stop() }
            withContext(NonCancellable) { coordinator.closeCurrent() }
            scope.cancel()
            core?.let { owner ->
                owner.state.value.addons.filter { it.key !in originalKeys }.forEach { owner.dispatch(CoreCommand.RemoveAddon(it.key)) }
                originallyEnabled.forEach { owner.dispatch(CoreCommand.SetAddonEnabled(it, true)) }
                owner.close()
            }
            fixture.close()
            check(root.deleteRecursively())
        }
    }
    private class Captured(val session: TorrentSession, val storage: TorrentStorage, val manager: SessionManager)
}
