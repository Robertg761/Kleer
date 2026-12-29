package app.kleer.playback.torrent

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.*
import org.libtorrent4j.alerts.*
import org.libtorrent4j.swig.settings_pack

/** Two sessions are deliberate test peers; production owns only one active session. */
@RunWith(AndroidJUnit4::class)
class NativeTorrentTest {
    @Test fun downloadedNonFirstAndShortFinalPiecesHaveExactOwnedBytes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val original = instrumentation.context.assets.open("torrent-fixtures/test-pattern.mp4").use { it.readBytes() }
        assertEquals("1fa22e342e472f7fe712bcb4a5486685b77c473ce7a9f36ecce138644700c6f4", sha256(original))
        val metadata = instrumentation.context.assets.open("torrent-fixtures/test-pattern.torrent").use { it.readBytes() }
        assertEquals("2.1.0-39", LibTorrent.libtorrent4jVersion())
        assertTrue("Native version must be callable", LibTorrent.version().isNotBlank())
        assertTrue("Native revision must be callable", LibTorrent.revision().isNotBlank())
        val info = TorrentInfo(metadata)
        assertEquals(67, info.numPieces())
        assertEquals(11_447, info.pieceSize(66))
        assertTrue(info.isPrivate)
        val root = File(instrumentation.targetContext.cacheDir, "native-torrent-${System.nanoTime()}")
        val seed = File(root, "seed").apply { mkdirs() }
        val leech = File(root, "leech").apply { mkdirs() }
        File(seed, "test-pattern.mp4").writeBytes(original)
        assertEquals(0, leech.listFiles()!!.size)
        val seeder = SessionManager()
        val leecher = SessionManager()
        val seedAdded = CompletableFuture<Unit>()
        val leechAdded = CompletableFuture<Unit>()
        val copies = LinkedBlockingQueue<Result<kotlin.Pair<Int, ByteArray>>>()
        val verifiedDownloaded = AtomicInteger()
        seeder.addListener(listener { alert ->
            if (alert is AddTorrentAlert) completeAdd(alert, seedAdded)
        })
        leecher.addListener(listener { alert ->
            when (alert) {
                is AddTorrentAlert -> completeAdd(alert, leechAdded)
                is PieceFinishedAlert -> verifiedDownloaded.incrementAndGet()
                is ReadPieceAlert -> {
                    // Never retain an alert/pointer, or stop a session, on the alert thread.
                    copies.offer(runCatching {
                        check(!alert.error().isError) { "Native piece read failed: ${alert.error().message}" }
                        check(alert.piece() == 1 || alert.piece() == 66)
                        check(alert.size() == info.pieceSize(alert.piece()))
                        check(alert.bufferPtr() != 0L)
                        android.util.Log.i("NativeTorrentTest", "Verified read callback piece=${alert.piece()} size=${alert.size()} taggedPointer=${alert.bufferPtr() < 0}; copying synchronously")
                        val originalCopy = NativePieceCopy.copy(alert.bufferPtr(), alert.size())
                        val destination = ByteArray(alert.size()) { 99 }
                        assertSame(destination, NativePieceCopy.copy(alert.bufferPtr(), alert.size(), destination))
                        assertArrayEquals(originalCopy, destination)
                        assertThrows(IllegalArgumentException::class.java) {
                            NativePieceCopy.copy(alert.bufferPtr(), alert.size(), ByteArray(alert.size() - 1))
                        }
                        destination.fill(0)
                        alert.piece() to originalCopy
                    })
                }
            }
        })
        try {
            seeder.start(SessionParams(localSettings()))
            leecher.start(SessionParams(localSettings()))
            add(seeder, info, seed)
            add(leecher, info, leech)
            seedAdded.get(30, TimeUnit.SECONDS)
            leechAdded.get(30, TimeUnit.SECONDS)
            // Alert.handle() is borrowed; find() returns a separately owned native handle.
            val source = checkNotNull(seeder.find(info.infoHash()))
            val destination = checkNotNull(leecher.find(info.infoHash()))
            await("seeder checks original fixture") { source.havePiece(1) && source.havePiece(66) }
            val port = seeder.swig().listen_port()
            assertTrue("Loopback listening port must be unprivileged", port > 1023)
            destination.swig().connect_peer(TcpEndpoint("127.0.0.1", port).swig())
            await("leecher downloads and verifies pieces from local peer") {
                destination.havePiece(1) && destination.havePiece(66) && verifiedDownloaded.get() > 0
            }
            assertTrue("Leecher must download payload", destination.status().totalPayloadDownload() > 0)
            for (index in listOf(1, 66)) {
                destination.readPiece(index)
                val result = copies.poll(30, TimeUnit.SECONDS) ?: error("No verified read callback for piece $index")
                val (actualIndex, bytes) = result.getOrThrow()
                assertEquals(index, actualIndex)
                val expected = original.copyOfRange(index * 16_384, minOf((index + 1) * 16_384, original.size))
                assertArrayEquals("Downloaded piece $index must be byte-exact", expected, bytes)
                // The original owned array survives later alert pumps and a second native read.
                destination.readPiece(index)
                val again = copies.poll(30, TimeUnit.SECONDS)!!.getOrThrow().second
                again.fill(0)
                assertArrayEquals("Owned copies must not alias", expected, bytes)
            }
        } finally {
            // Instrumentation thread, never alert callback: stop joins native alert loops.
            try { leecher.stop() } finally { seeder.stop() }
            assertTrue("Private fixture cleanup after native shutdown", root.deleteRecursively())
        }
    }

    @Test fun invalidBuffersAreRejectedBeforeDereference() {
        for ((pointer, length) in listOf(0L to 1, 0L to 0, 1L to -1, 1L to (32 * 1024 * 1024 + 1))) {
            assertThrows(IllegalArgumentException::class.java) { NativePieceCopy.copy(pointer, length) }
        }
        if (!android.os.Process.is64Bit()) {
            assertThrows(IllegalArgumentException::class.java) { NativePieceCopy.copy(1L shl 32, 0) }
        } else {
            // Android may tag native heap pointers; jlong preserves their bits.
            assertArrayEquals(byteArrayOf(), NativePieceCopy.copy(Long.MIN_VALUE, 0))
        }
        // A non-null address with zero length is never dereferenced.
        assertArrayEquals(byteArrayOf(), NativePieceCopy.copy(1L, 0))
        val leftover = byteArrayOf(99)
        assertThrows(IllegalArgumentException::class.java) { NativePieceCopy.copy(1L, 0, leftover) }
        assertEquals(99, leftover.single().toInt())
    }

    private fun localSettings() = SettingsPack().apply {
        listenInterfaces("127.0.0.1:0")
        for (setting in listOf(settings_pack.bool_types.enable_dht, settings_pack.bool_types.enable_lsd,
            settings_pack.bool_types.enable_upnp, settings_pack.bool_types.enable_natpmp,
            settings_pack.bool_types.enable_incoming_utp, settings_pack.bool_types.enable_outgoing_utp)) {
            setBoolean(setting.swigValue(), false)
        }
        setBoolean(settings_pack.bool_types.enable_incoming_tcp.swigValue(), true)
        setBoolean(settings_pack.bool_types.enable_outgoing_tcp.swigValue(), true)
        setString(settings_pack.string_types.dht_bootstrap_nodes.swigValue(), "")
        setString(settings_pack.string_types.webtorrent_stun_server.swigValue(), "")
        setString(settings_pack.string_types.outgoing_interfaces.swigValue(), "127.0.0.1")
    }

    private fun add(manager: SessionManager, info: TorrentInfo, directory: File) {
        val params = AddTorrentParams().apply {
            setTorrentInfo(info)
            setSavePath(directory.absolutePath)
            setStorageMode(StorageMode.STORAGE_MODE_SPARSE)
            setFlags(getFlags().and_(TorrentFlags.PAUSED.or_(TorrentFlags.AUTO_MANAGED).inv())
                .or_(TorrentFlags.DISABLE_DHT).or_(TorrentFlags.DISABLE_LSD).or_(TorrentFlags.DISABLE_PEX))
        }
        manager.swig().async_add_torrent(params.swig())
    }

    private fun completeAdd(alert: AddTorrentAlert, target: CompletableFuture<Unit>) {
        if (alert.error().isError) target.completeExceptionally(AssertionError(alert.error().message))
        else target.complete(Unit)
    }
    private fun listener(block: (Alert<*>) -> Unit) = object : AlertListener {
        override fun types(): IntArray? = null
        override fun alert(alert: Alert<*>) = block(alert)
    }
    private fun await(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 60_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out: $description" }
            SystemClock.sleep(50)
        }
    }
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}
