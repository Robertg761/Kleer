package app.kleer.testfixture

import android.content.Context
import java.io.File
import java.net.InetAddress
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import okio.Buffer
import org.libtorrent4j.*
import org.libtorrent4j.swig.settings_pack

/** Actual v1 torrent with peer metadata exchange, loopback seeder, addon and HTTP server. No fake pieces. */
class LocalTorrentFixture(private val context: Context, private val original: ByteArray) {
    val id = "kleer-torrent:${UUID.randomUUID()}"
    val addonId = "org.kleer.journey.${UUID.randomUUID()}"
    private val root = File(context.cacheDir, "controlled-seed-${UUID.randomUUID()}")
    val server = MockWebServer()
    val seeder = SessionManager()
    private var serverStarted = false
    val paths = CopyOnWriteArrayList<String>()
    val announces = AtomicInteger()
    val httpReads = AtomicInteger()
    lateinit var media: ByteArray; private set
    lateinit var metadata: ByteArray; private set
    lateinit var info: TorrentInfo; private set
    lateinit var seedHandle: TorrentHandle; private set
    val hash get() = info.infoHash().toHex()
    val manifestUrl get() = server.url("/manifest.json").toString()
    val trackerUrl get() = server.url("/announce").toString()
    val seedPort get() = seeder.swig().listen_port()

    suspend fun start() = withContext(Dispatchers.IO) {
        check(root.mkdirs())
        media = EofMoovFixture.derive(original)
        val video = File(root, "controlled-eof.mp4").apply { writeBytes(media) }
        // Magnet/infoHash journeys need BEP9 metadata exchange. Pinned libtorrent disables its
        // ut_metadata extension for private torrents. Isolation comes from loopback sockets and
        // disabled DHT/LSD/PEX, not the private metadata flag.
        metadata = TorrentBuilder().path(video).pieceSize(16_384).flags(TorrentBuilder.V1_ONLY)
            .creationDate(0).setPrivate(false).generate().entry().bencode()
        info = TorrentInfo(metadata)
        check(!info.isPrivate) { "Hash-only fixture requires peer metadata exchange" }
        check(info.numFiles() == 1 && info.files().fileSize(0) == media.size.toLong())
        seeder.start(SessionParams(loopbackSettings()))
        val params = AddTorrentParams().apply {
            setTorrentInfo(info); setSavePath(root.absolutePath); setStorageMode(StorageMode.STORAGE_MODE_SPARSE)
            setFlags(getFlags().and_(TorrentFlags.PAUSED.or_(TorrentFlags.AUTO_MANAGED).inv())
                .or_(TorrentFlags.DISABLE_DHT).or_(TorrentFlags.DISABLE_LSD).or_(TorrentFlags.DISABLE_PEX))
        }
        seeder.swig().async_add_torrent(params.swig())
        await { seeder.find(info.infoHash())?.status()?.isSeeding == true }
        seedHandle = requireNotNull(seeder.find(info.infoHash()))
        check(seedPort > 1023)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = requireNotNull(request.requestUrl).encodedPath
                paths += path
                return when {
                    path == "/manifest.json" -> json("""{"id":"$addonId","version":"1.0.0","name":"Controlled torrent addon","resources":["catalog","meta","stream"],"types":["movie"],"idPrefixes":["kleer-torrent:"],"catalogs":[{"type":"movie","id":"controlled","name":"Controlled catalog"}]}""")
                    path == "/catalog/movie/controlled.json" -> json("""{"metas":[{"id":"$id","type":"movie","name":"Controlled EOF video"}]}""")
                    path.startsWith("/meta/movie/") -> json("""{"meta":{"id":"$id","type":"movie","name":"Controlled EOF video","description":"Original generated test media","videos":[{"id":"$id","title":"Play controlled movie"}]}}""")
                    path.startsWith("/stream/movie/") -> json("""{"streams":[{"name":"Controlled torrent","infoHash":"$hash","fileIdx":0,"sources":["tracker:$trackerUrl"]},{"name":"Controlled direct","url":"${server.url("/video.mp4")}"}]}""")
                    path == "/video.mp4" -> range(request)
                    path == "/announce" -> tracker(request)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        serverStarted = true
    }
    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    private fun range(request: RecordedRequest): MockResponse {
        httpReads.incrementAndGet()
        if (request.method != "GET") return MockResponse().setResponseCode(405)
        val range = request.getHeader("Range")
        val match = range?.let { Regex("bytes=(\\d+)-(\\d*)").matchEntire(it) }
        if (range != null && match == null) return MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */${media.size}")
        val start = match?.groupValues?.get(1)?.toLongOrNull() ?: 0
        val end = (match?.groupValues?.get(2)?.takeIf { it.isNotEmpty() }?.toLongOrNull() ?: (media.size - 1).toLong()).coerceAtMost((media.size - 1).toLong())
        if (start !in 0 until media.size.toLong() || end < start) return MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */${media.size}")
        return MockResponse().setResponseCode(if (range == null) 200 else 206)
            .setHeader("Content-Type", "video/mp4").setHeader("Accept-Ranges", "bytes")
            .apply { if (range != null) setHeader("Content-Range", "bytes $start-$end/${media.size}") }
            .setBody(Buffer().write(media, start.toInt(), (end - start + 1).toInt()))
    }
    private fun tracker(request: RecordedRequest): MockResponse {
        val raw = request.path.orEmpty().substringAfter('?', "").split('&').singleOrNull { it.startsWith("info_hash=") }
            ?.substringAfter('=') ?: return MockResponse().setResponseCode(400)
        val received = URLDecoder.decode(raw, "ISO-8859-1").toByteArray(Charsets.ISO_8859_1)
        val expected = hash.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        if (!received.contentEquals(expected)) return MockResponse().setResponseCode(400)
        announces.incrementAndGet()
        val peers = byteArrayOf(127, 0, 0, 1, (seedPort shr 8).toByte(), seedPort.toByte())
        return MockResponse().setHeader("Content-Type", "text/plain").setBody(Buffer()
            .writeUtf8("d8:intervali1e12:min intervali1e5:peers6:").write(peers).writeUtf8("e"))
    }
    suspend fun pauseSeed() {
        seedHandle.pause()
        await { seedHandle.flags.and_(TorrentFlags.PAUSED).non_zero() }
    }
    fun resumeSeed() { seedHandle.resume() }
    suspend fun close() = withContext(NonCancellable + Dispatchers.IO) {
        try { if (serverStarted) server.shutdown() } finally { seeder.stop(); check(!root.exists() || root.deleteRecursively()) }
    }
    companion object {
        fun loopbackSettings() = SettingsPack().apply {
            listenInterfaces("127.0.0.1:0")
            for (setting in listOf(settings_pack.bool_types.enable_dht, settings_pack.bool_types.enable_lsd,
                settings_pack.bool_types.enable_upnp, settings_pack.bool_types.enable_natpmp,
                settings_pack.bool_types.enable_incoming_utp, settings_pack.bool_types.enable_outgoing_utp)) setBoolean(setting.swigValue(), false)
            setBoolean(settings_pack.bool_types.enable_incoming_tcp.swigValue(), true)
            setBoolean(settings_pack.bool_types.enable_outgoing_tcp.swigValue(), true)
            setString(settings_pack.string_types.dht_bootstrap_nodes.swigValue(), "")
            setString(settings_pack.string_types.webtorrent_stun_server.swigValue(), "")
            setString(settings_pack.string_types.outgoing_interfaces.swigValue(), "127.0.0.1")
        }
        suspend fun await(timeout: Long = 30_000, condition: () -> Boolean) = withTimeout(timeout) {
            while (!condition()) delay(50)
        }
    }
}
