package app.kleer.desktop.mpv

import app.kleer.core.ImportedMedia
import app.kleer.core.ImportedSource
import app.kleer.core.SelectedStream
import app.kleer.desktop.DesktopNative
import app.kleer.desktop.Platform
import app.kleer.playback.EngineEvent
import app.kleer.playback.PlaybackRequest
import app.kleer.playback.TorrentPlaybackStatus
import app.kleer.playback.torrent.LibtorrentBackend
import app.kleer.playback.torrent.TorrentSession
import app.kleer.playback.torrent.TorrentSessionCoordinator
import app.kleer.playback.torrent.TorrentStorage
import com.sun.jna.Memory
import com.sun.jna.NativeLibrary
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.swing.Swing
import org.libtorrent4j.*
import org.libtorrent4j.swig.settings_pack
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** One isolated seeder and one real native reader. Both use loopback TCP only, with no tracker or discovery. */
class MacTorrentPlaybackTest {
    // Query only. The default mmap backend takes over both handlers on first disk access,
    // and the resulting crash can happen much later, even after leaving the player.
    private fun faultHandlers() = Memory(64).use { action ->
        val sigaction = NativeLibrary.getProcess().getFunction("sigaction")
        listOf(10, 11).map { signal -> // Darwin SIGBUS and SIGSEGV
            check(sigaction.invokeInt(arrayOf(signal, null, action)) == 0)
            action.getPointer(0) // The handler is the first member of Darwin's struct sigaction.
        }
    }

    private fun settings() = SettingsPack().apply {
        listenInterfaces("127.0.0.1:0")
        setString(settings_pack.string_types.outgoing_interfaces.swigValue(), "127.0.0.1")
        setString(settings_pack.string_types.dht_bootstrap_nodes.swigValue(), "")
        setString(settings_pack.string_types.webtorrent_stun_server.swigValue(), "")
        for (key in listOf(settings_pack.bool_types.enable_dht, settings_pack.bool_types.enable_lsd,
            settings_pack.bool_types.enable_upnp, settings_pack.bool_types.enable_natpmp,
            settings_pack.bool_types.enable_incoming_utp, settings_pack.bool_types.enable_outgoing_utp)) {
            setBoolean(key.swigValue(), false)
        }
    }

    @Test fun importedTorrentPreparesWhileHeldThenPlaysAndSeeks() {
        if (!Platform.mac) return
        DesktopNative.prepareTorrent()
        val handlers = faultHandlers()
        val root = createTempDirectory("kleer-local-peer").toFile()
        val seed = SessionManager()
        val sessions = TorrentSessionCoordinator { cache, source ->
            val backend = LibtorrentBackend(::settings, { params ->
                params.setFlags(params.flags.or_(TorrentFlags.DISABLE_DHT).or_(TorrentFlags.DISABLE_LSD)
                    .or_(TorrentFlags.DISABLE_PEX))
                params.peers(listOf(TcpEndpoint("127.0.0.1", seed.swig().listen_port())))
            })
            TorrentSession(source, TorrentStorage(cache), backend)
        }
        lateinit var player: Mpv
        val engine = MpvEngine(root.resolve("cache"), sessions) {
            Mpv.create().apply { option("ao", "null"); player = this }
        }
        val events = CopyOnWriteArrayList<EngineEvent>()
        val frames = AtomicInteger()
        runBlocking {
            try {
                val bytes = File("../fixtures/torrents/test-pattern.torrent").readBytes()
                val info = TorrentInfo(bytes)
                check(info.isPrivate)
                val metadata = bytes.toString(Charsets.ISO_8859_1)
                check(listOf("8:announce", "13:announce-list", "8:url-list", "9:httpseeds").none { it in metadata })
                File("../fixtures/media/test-pattern.mp4").copyTo(root.resolve("test-pattern.mp4"))
                seed.start(SessionParams(settings()).apply { setPosixDiskIO() })
                val params = AddTorrentParams().apply {
                    setTorrentInfo(info)
                    setSavePath(root.absolutePath)
                    setFlags(flags.and_(TorrentFlags.PAUSED.or_(TorrentFlags.AUTO_MANAGED).inv())
                        .or_(TorrentFlags.DISABLE_DHT).or_(TorrentFlags.DISABLE_LSD).or_(TorrentFlags.DISABLE_PEX))
                }
                seed.swig().async_add_torrent(params.swig())
                withTimeout(10_000) { while (seed.find(info.infoHash())?.status()?.isSeeding != true) delay(25) }
                val media = ImportedMedia("fixture", "Local video", info.infoHash().toHex(), 0, ImportedSource.torrent(bytes))
                val selection = SelectedStream("other", media.id, media.descriptor(), 0, null, media)
                var renderer: MacVideo? = null
                suspend fun await(condition: () -> Boolean) = withTimeout(12_000) {
                    while (!condition()) {
                        check(events.none { it is EngineEvent.Failed }) { "Playback failed" }
                        val next = MacVideo.current.get()
                        if (renderer !== next) {
                            renderer = next
                            next?.resize(960, 540, direct = next.accelerated) { frames.incrementAndGet() }
                        }
                        delay(10)
                    }
                }
                withContext(Dispatchers.Swing) {
                    engine.prepare(PlaybackRequest(selection, emptyList())) { events.add(it) }
                    engine.holdStart()
                }
                await { events.contains(EngineEvent.Paused) && frames.get() > 0 }
                assertTrue(events.none { it == EngineEvent.Playing })
                assertTrue(engine.transferredBytes > 0)
                assertEquals(125_000L, engine.durationMs)
                // Unsupported mpv options are ignored during setup. Check the effective
                // limits, including the separate budget for a rewind.
                assertEquals(128L * 1024 * 1024, player.get("demuxer-max-bytes")?.toLong())
                assertEquals(112L * 1024 * 1024, player.get("demuxer-max-back-bytes")?.toLong())
                assertEquals(handlers, faultHandlers(), "Torrent disk I/O replaced JVM fault handlers")
                withContext(Dispatchers.Swing) { engine.play() }
                await { events.contains(EngineEvent.Playing) && engine.positionMs > 100 }
                val before = frames.get()
                withContext(Dispatchers.Swing) { engine.seekTo(90_000) }
                await { engine.positionMs in 90_001..95_000 && frames.get() > before }
                withContext(Dispatchers.Swing) { engine.pause() }
                await { events.any { it is EngineEvent.SourceStatus && it.status == TorrentPlaybackStatus.PAUSED } }
                withContext(Dispatchers.Swing) { engine.play() }
                await { engine.positionMs > 91_000 }
            } finally {
                withContext(Dispatchers.Swing) { engine.release() }
                sessions.closeCurrent()
                seed.stop()
                withTimeout(5_000) { while (MacVideo.current.get() != null) delay(10) }
                root.deleteRecursively()
            }
        }
    }
}
