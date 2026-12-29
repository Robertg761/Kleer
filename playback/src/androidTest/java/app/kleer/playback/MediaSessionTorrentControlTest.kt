package app.kleer.playback

import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.kleer.core.CoreCommand
import app.kleer.core.CoreCommandResult
import app.kleer.core.SelectedStream
import app.kleer.core.StreamDescriptor
import app.kleer.playback.torrent.*
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.*
import org.libtorrent4j.swig.settings_pack

/** Actual MediaSession IPC, Media3Engine, controller, and local native session; no public peers. */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class MediaSessionTorrentControlTest {
    @get:Rule val foreground = ActivityScenarioRule(PlaybackTestActivity::class.java)

    @Test fun systemStopDispatchesCoreStopAndReleasesNativeWhilePieceUnavailable() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start()
            fixture.awaitRequestedPiece()
            val before = fixture.coreStops.get()
            fixture.main { fixture.remote.stop() }
            await { fixture.coreStops.get() > before }
            await { !fixture.manager.isRunning && !fixture.storage.directory.exists() }
            // System stop parks: native resources are released, the place is kept for Play.
            fixture.main {
                assertEquals(PlaybackPhase.PAUSED, fixture.owner.state.value.phase)
                assertTrue(fixture.owner.state.value.parked)
            }
        } finally { fixture.close() }
    }

    @Test fun appAndSystemPlayPauseShareNativeIntentDuringBuffering() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start()
            fixture.awaitRequestedPiece()
            fixture.main { fixture.owner.pause() }
            await { fixture.nativePaused() }
            fixture.main { fixture.remote.play() }
            await { !fixture.nativePaused() && fixture.torrent.state.value != TorrentSessionState.Paused }
            fixture.main { assertTrue(fixture.owner.state.value.playWhenReady) }
            fixture.main { fixture.remote.pause() }
            await { fixture.nativePaused() && fixture.torrent.state.value == TorrentSessionState.Paused }
            fixture.main { assertFalse(fixture.owner.state.value.playWhenReady) }
            fixture.main { fixture.owner.resume() }
            await { !fixture.nativePaused() && fixture.torrent.state.value != TorrentSessionState.Paused }
            fixture.main { assertEquals(Player.STATE_BUFFERING, fixture.nativePlayer.playbackState) }
            assertTrue("An unavailable piece must remain unavailable", !fixture.handle.havePiece(0))
        } finally { fixture.close() }
    }

    @Test fun initialSetupAndLateSubtitleReloadAreNotSystemStop() = runBlocking {
        val fixture = Fixture()
        val subtitles = MockWebServer().apply { start(); enqueue(MockResponse().setBody("WEBVTT\n\n")) }
        val subtitleUrl = subtitles.url("/late.vtt").toString()
        try {
            fixture.start()
            fixture.awaitRequestedPiece()
            val before = fixture.coreStops.get()
            fixture.main {
                fixture.engine.addSubtitles(listOf(ExternalSubtitle("late", "en", subtitleUrl)))
                fixture.engine.selectSubtitle("external:late")
            }
            delay(300)
            assertEquals(before, fixture.coreStops.get())
            assertTrue(fixture.manager.isRunning)
            assertTrue(fixture.storage.directory.exists())
            fixture.main { assertNotEquals(PlaybackPhase.IDLE, fixture.owner.state.value.phase) }
        } finally { try { fixture.close() } finally { subtitles.shutdown() } }
    }

    private class Fixture {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        private val context = instrumentation.targetContext
        private val root = File(context.cacheDir, "media-controls-${System.nanoTime()}").apply { mkdirs() }
        private val metadata: ByteArray
        private val info: TorrentInfo
        val manager = SessionManager()
        val storage = TorrentStorage(File(root, "playback"))
        val torrent: TorrentSession
        lateinit var handle: TorrentHandle
        val coreStops = AtomicInteger()
        lateinit var owner: PlaybackController
        lateinit var engine: Media3Engine
        lateinit var nativePlayer: ExoPlayer
        lateinit var remote: MediaController
        private var mediaSession: MediaSession? = null
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private var startedOwner = false
        private var connected = false

        init {
            // Generate valid metainfo locally, then deliberately provide no seed for payload bytes.
            val original = File(root, "unavailable.mp4").apply { writeBytes(ByteArray(32 * 1024) { (it % 251).toByte() }) }
            metadata = TorrentBuilder().path(original).pieceSize(16_384).flags(TorrentBuilder.V1_ONLY)
                .creationDate(0).setPrivate(true).generate().entry().bencode()
            info = TorrentInfo(metadata)
            val backend = LibtorrentBackend(settings = {
                SettingsPack().apply {
                    listenInterfaces("127.0.0.1:0")
                    for (setting in listOf(settings_pack.bool_types.enable_dht, settings_pack.bool_types.enable_lsd,
                        settings_pack.bool_types.enable_upnp, settings_pack.bool_types.enable_natpmp)) setBoolean(setting.swigValue(), false)
                    setString(settings_pack.string_types.dht_bootstrap_nodes.swigValue(), "")
                    setString(settings_pack.string_types.webtorrent_stun_server.swigValue(), "")
                }
            }, configure = { params ->
                params.setFlags(params.flags.or_(TorrentFlags.DISABLE_DHT).or_(TorrentFlags.DISABLE_LSD).or_(TorrentFlags.DISABLE_PEX))
            }, manager = manager)
            torrent = TorrentSession(TorrentSource.localTorrent(metadata, 0), storage, backend)
        }
        suspend fun start() {
            withContext(Dispatchers.IO) { torrent.start() }
            withTimeout(10_000) { torrent.awaitReady() }
            handle = checkNotNull(manager.find(info.infoHash()))
            val registered = CompletableFuture<ExoPlayer>()
            main {
                owner = PlaybackController(scope, {
                    Media3Engine(context, { player ->
                        if (player != null) registered.complete(player)
                    }, { _, _ -> torrent }).also { engine = it }
                }, dispatch = { command ->
                    if (command == CoreCommand.StopPlayback) coreStops.incrementAndGet()
                    CoreCommandResult.Success
                })
                startedOwner = true
                owner.play(SelectedStream("movie", "controlled", StreamDescriptor("fixture", buildJsonObject {
                    put("infoHash", info.infoHash().toHex()); put("fileIdx", 0)
                }), 90_000))
            }
            nativePlayer = registered.get(10, TimeUnit.SECONDS)
            val connectedFuture = CompletableFuture<MediaController>()
            main {
                mediaSession = MediaSession.Builder(context, nativePlayer).setId("fixture-${System.nanoTime()}").build()
                val pending = MediaController.Builder(context, checkNotNull(mediaSession).token).buildAsync()
                pending.addListener({ try { connectedFuture.complete(pending.get()) } catch (error: Exception) { connectedFuture.completeExceptionally(error) } }, Runnable::run)
            }
            remote = connectedFuture.get(10, TimeUnit.SECONDS)
            connected = true
        }
        suspend fun awaitRequestedPiece() = await { handle.piecePriority(0) != Priority.IGNORE }
        fun nativePaused(): Boolean = handle.status().flags().and_(TorrentFlags.PAUSED).non_zero()
        fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)
        suspend fun close() {
            main {
                if (connected) remote.release()
                mediaSession?.release(); mediaSession = null
                if (startedOwner) owner.stop()
                scope.cancel()
            }
            torrent.close()
            withContext(Dispatchers.IO) { manager.stop() }
            assertTrue(root.deleteRecursively())
        }
    }
    private companion object {
        suspend fun await(condition: () -> Boolean) = withTimeout(10_000) { while (!condition()) delay(25) }
    }
}
