package app.kleer.desktop.mpv

import app.kleer.playback.torrent.PieceReader
import app.kleer.playback.torrent.TorrentFile
import app.kleer.playback.torrent.TorrentLayout
import app.kleer.playback.torrent.VerifiedPieceCache
import app.kleer.playback.torrent.VerifiedPieceSource
import app.kleer.playback.torrent.validate
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking

/**
 * Serves one selected torrent file to mpv over loopback HTTP with Range support. Every byte comes from verified
 * pieces through [PieceReader], exactly as the Android data source reads them; the address carries a random token
 * and the server answers nothing else.
 */
internal class TorrentHttpStream(layout: TorrentLayout, private val file: TorrentFile, private val source: VerifiedPieceSource,
    extension: String?) : Closeable {
    private val layout = layout.copy(files = layout.files.toList()).also { it.validate() }
    private val cache = VerifiedPieceCache()
    private val active = AtomicReference<PieceReader?>()
    private val token = ByteArray(24).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
    private val path = "/$token/video${extension?.let { ".$it" }.orEmpty()}"
    private val workers = Executors.newCachedThreadPool { task -> Thread(task, "kleer-torrent-http").apply { isDaemon = true } }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 16).apply {
        executor = workers
        createContext("/") { exchange -> exchange.use { serve(it) } }
        start()
    }
    /** Bytes handed to mpv so far. */
    val transferred = AtomicLong(0)
    val fileSize get() = file.size
    val url: String get() = "http://127.0.0.1:${server.address.port}$path"

    private fun serve(exchange: HttpExchange) {
        if (exchange.requestURI.rawPath != path || exchange.requestMethod !in setOf("GET", "HEAD")) {
            exchange.sendResponseHeaders(404, -1); return
        }
        val size = file.size
        val header = exchange.requestHeaders.getFirst("Range")
        val range = header?.let(::parseRange)
        val start = range?.first ?: 0L
        val end = (range?.second ?: (size - 1)).coerceAtMost(size - 1)
        if (header != null && (range == null || start >= size || end < start)) {
            exchange.responseHeaders.add("Content-Range", "bytes */$size")
            exchange.sendResponseHeaders(416, -1); return
        }
        val length = end - start + 1
        exchange.responseHeaders.add("Accept-Ranges", "bytes")
        exchange.responseHeaders.add("Content-Type", "application/octet-stream")
        if (range != null) exchange.responseHeaders.add("Content-Range", "bytes $start-$end/$size")
        if (exchange.requestMethod == "HEAD") {
            exchange.responseHeaders.add("Content-Length", length.toString())
            exchange.sendResponseHeaders(if (range != null) 206 else 200, -1); return
        }
        val reader = PieceReader(layout, file, source, cache)
        try {
            // One mpv demuxer consumes this private URL. A seek opens the next range before
            // the old response can detect a closed socket. Cancel its piece wait and priorities
            // now, or a missing piece holds the shared cache lock across the whole seek.
            active.getAndSet(reader)?.close()
            exchange.sendResponseHeaders(if (range != null) 206 else 200, length)
            reader.seek(start, length)
            val buffer = ByteArray(minOf(256 * 1024, layout.pieceLength))
            runBlocking {
                var remaining = length
                val out = exchange.responseBody
                while (remaining > 0) {
                    val count = reader.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (count <= 0) break
                    out.write(buffer, 0, count)
                    remaining -= count
                    transferred.addAndGet(count.toLong())
                }
            }
        } catch (_: IOException) {
            // mpv closed the connection to seek elsewhere; normal.
        } catch (_: Exception) {
            // The session ended or failed; the engine reports that through the session's state.
        } finally {
            active.compareAndSet(reader, null)
            reader.close()
        }
    }

    private fun parseRange(header: String): Pair<Long, Long?>? {
        val match = Regex("""bytes=(\d*)-(\d*)""").matchEntire(header.trim()) ?: return null
        val (from, to) = match.destructured
        if (from.isEmpty()) {
            val suffix = to.toLongOrNull() ?: return null
            return (file.size - suffix).coerceAtLeast(0) to null
        }
        val start = from.toLongOrNull() ?: return null
        val end = if (to.isEmpty()) null else to.toLongOrNull() ?: return null
        return start to end
    }

    override fun close() {
        active.getAndSet(null)?.close()
        server.stop(0)
        workers.shutdownNow()
    }
}
