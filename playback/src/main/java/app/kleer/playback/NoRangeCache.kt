package app.kleer.playback

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import android.net.Uri
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import okhttp3.Request
import okhttp3.Response

/**
 * Thrown by [RangeIgnoredDetector] once [NoRangeCache] has taken over a full-file response, so the
 * data source that asked for a range serves it from the cache instead of skipping through the body.
 */
internal class RangeHandedOver : IOException("Server ignores Range; served from the progressive cache")

internal fun Throwable.isRangeHandover(): Boolean = generateSequence(this) { it.cause }.take(8).any { it is RangeHandedOver }

/**
 * A progressive file from a server that ignores HTTP Range. Without it every jump into the file (MKV
 * Cues, TS duration, AVI index, each seek) re-downloads from byte 0 and throws the prefix away; a forward
 * seek then costs everything before it again, and a backward seek costs the whole prefix.
 *
 * Here one linear download from byte 0 feeds a ring file of [capacity][adopt] bytes in [directory]. A
 * read inside the retained window ([retainedFrom], [downloaded]) is served from disk at once; a read
 * beyond waits while the same download continues (no restart); a read before the window, after more than
 * the ring has been downloaded since, restarts the download from 0, which is what every seek cost
 * before. When nobody waits, the download stays at most [aheadBytes] (or half the ring) past the newest
 * read, so a paused player does not fetch the whole file.
 *
 * The first response (the one that revealed the server ignores Range, sent from byte 0) is adopted, so
 * detection costs no extra request. Reconnects after a network error resend the request without Range
 * and skip to where the download stopped. Thread-safe; file I/O happens under the lock, network reads
 * outside it.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class NoRangeCache(
    private val directory: File,
    private val execute: (Request) -> Response,
    private val capacityFor: (File) -> Long = ::defaultNoRangeCapacity,
    private val aheadBytes: Long = DEFAULT_AHEAD_BYTES,
    private val retryDelayMs: (Int) -> Long = { attempt -> 1_000L * attempt },
    private val minCapacity: Long = MIN_CAPACITY_BYTES,
) : Closeable {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    private var request: Request? = null
    // Not a FileChannel: Media3 interrupts its loading thread to cancel a load (every seek), and an
    // interrupt during channel I/O closes the channel for good, failing every later read.
    private var store: RandomAccessFile? = null
    private var file: File? = null
    private var thread: Thread? = null
    private var initialBody: InputStream? = null
    private var ring = 0L

    // All guarded by [lock].
    private var active = false
    private var closed = false
    private var downloaded = 0L
    private var totalLength = C.LENGTH_UNSET.toLong()
    private var ended = false
    private var failure: IOException? = null
    private var failures = 0
    private var restartPending = false
    private var newestRead = 0L
    private val waiting = HashMap<Any, Long>()

    /** Response headers of the adopted response, for extractor sniffing (Content-Type). */
    @Volatile var responseHeaders: Map<String, List<String>> = emptyMap()
        private set

    val isActive: Boolean get() = lock.withLock { active }

    /** Bytes kept on disk; the window is (downloaded − ring, downloaded]. Visible for tests. */
    internal val capacity: Long get() = lock.withLock { ring }

    private val retainedFrom: Long get() = (downloaded - ring).coerceAtLeast(0L)

    /**
     * Take over [response], the full file (from byte 0) sent for a ranged [sent] request. Returns false,
     * leaving the response to the caller, when the cache is already running, closed, or there is not
     * enough free space; the caller then falls back to Media3's own skipping.
     */
    fun adopt(sent: Request, response: Response): Boolean {
        val body = response.body ?: return false
        lock.withLock {
            if (active || closed) return false
            val length = body.contentLength().takeIf { it > 0 } ?: C.LENGTH_UNSET.toLong()
            directory.mkdirs()
            val available = try { capacityFor(directory) } catch (_: Exception) { 0L }
            if (available < minCapacity) return false
            val opened = try {
                val created = File.createTempFile("source", ".part", directory)
                created to RandomAccessFile(created, "rw")
            } catch (_: IOException) { return false }
            file = opened.first
            store = opened.second
            ring = if (length > 0) minOf(available, length) else available
            totalLength = length
            request = sent.newBuilder().removeHeader("Range").header("Accept-Encoding", "identity").build()
            responseHeaders = response.headers.toMultimap()
            initialBody = body.byteStream()
            active = true
            thread = Thread(::download, "Kleer no-Range cache").apply { isDaemon = true; start() }
            return true
        }
    }

    /**
     * A reader starts at [position]. Returns the bytes to the end of the file, or [C.LENGTH_UNSET] when
     * the server sent no length. A position before the retained window restarts the download.
     */
    fun open(position: Long): Long = lock.withLock {
        check(active) { "Cache not active" }
        if (closed) throw IOException("Cache closed")
        if (failure != null) { failure = null; failures = 0 } // A new load retries after a failed download.
        if (totalLength >= 0 && position > totalLength) {
            throw DataSourceException(androidx.media3.common.PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        if (position < retainedFrom) restart()
        newestRead = position
        changed.signalAll()
        if (totalLength >= 0) totalLength - position else C.LENGTH_UNSET.toLong()
    }

    /** Reads up to [length] bytes at [position], waiting for the download if needed; [C.RESULT_END_OF_INPUT] at the end. */
    fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val token = Any()
        lock.withLock {
            newestRead = position
            try {
                while (true) {
                    if (closed) throw IOException("Cache closed")
                    if (position < retainedFrom) restart()
                    if (position < downloaded) {
                        // Wake a parked download as the reader advances, so it keeps pace with playback instead of
                        // idling until the whole read-ahead is used up (an idle socket is one servers time out).
                        if (needsMore()) changed.signalAll()
                        return readRetained(position, buffer, offset, length)
                    }
                    if (ended) return C.RESULT_END_OF_INPUT
                    failure?.let { throw it }
                    waiting[token] = position
                    changed.signalAll()
                    try { changed.await() } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException()
                    }
                }
            } finally {
                waiting.remove(token)
            }
        }
    }

    override fun close() {
        val running = lock.withLock {
            if (closed) return
            closed = true
            changed.signalAll()
            thread
        }
        running?.interrupt()
        try { initialBody?.close() } catch (_: IOException) {}
        lock.withLock {
            try { store?.close() } catch (_: IOException) {}
            file?.delete()
        }
    }

    // Caller holds the lock.
    private fun restart() {
        downloaded = 0
        ended = false
        failure = null
        failures = 0
        restartPending = true
        changed.signalAll()
    }

    // Caller holds the lock.
    private fun readRetained(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        val slot = position % ring
        val count = minOf(length.toLong(), downloaded - position, ring - slot).toInt()
        val file = checkNotNull(store)
        file.seek(slot)
        file.readFully(buffer, offset, count)
        return count
    }

    // Caller holds the lock.
    private fun needsMore(): Boolean {
        if (ended || failure != null) return false
        val wanted = waiting.values.maxOrNull()
        if (wanted != null && wanted >= downloaded) return true
        // Never overwrite what the newest reader has not consumed yet.
        val ahead = minOf(aheadBytes, ring / 2)
        return downloaded < newestRead + ahead
    }

    private fun download() {
        var body: InputStream? = lock.withLock { initialBody.also { initialBody = null } }
        var bodyPosition = 0L
        val chunk = ByteArray(CHUNK_BYTES)
        while (true) {
            val target = lock.withLock {
                while (!closed && !restartPending && !needsMore()) {
                    try { changed.await() } catch (_: InterruptedException) { if (closed) break }
                }
                if (closed) null else {
                    if (restartPending) {
                        restartPending = false
                        try { body?.close() } catch (_: IOException) {}
                        body = null
                    }
                    downloaded
                }
            } ?: break
            try {
                val stream = body ?: openStream().also { body = it; bodyPosition = 0 }
                if (bodyPosition < target) {
                    // A reconnect starts at 0 again: discard up to where the download stopped.
                    val skipped = stream.read(chunk, 0, minOf(chunk.size.toLong(), target - bodyPosition).toInt())
                    if (skipped < 0) throw IOException("Stream ended before the cached position")
                    bodyPosition += skipped
                    continue
                }
                val read = stream.read(chunk)
                lock.withLock {
                    if (closed) return@withLock
                    if (restartPending || downloaded != target) return@withLock // A restart dropped this chunk.
                    if (read < 0) {
                        ended = true
                        if (totalLength < 0) totalLength = downloaded
                    } else {
                        try { write(chunk, read) } catch (error: IOException) {
                            // The disk, not the server: downloading the file again cannot help.
                            failure = IOException("The playback cache could not be written", error)
                            changed.signalAll()
                            return@withLock
                        }
                        failures = 0
                    }
                    changed.signalAll()
                }
                if (read < 0) { try { stream.close() } catch (_: IOException) {}; body = null }
                else bodyPosition += read
            } catch (error: IOException) {
                try { body?.close() } catch (_: IOException) {}
                body = null
                val attempt = lock.withLock {
                    if (closed) return
                    failures++
                    if (failures > MAX_RECONNECTS) { failure = error; changed.signalAll() }
                    failures
                }
                if (attempt <= MAX_RECONNECTS) {
                    try { Thread.sleep(retryDelayMs(attempt)) } catch (_: InterruptedException) { if (lock.withLock { closed }) return }
                }
            }
        }
        try { body?.close() } catch (_: IOException) {}
    }

    private fun openStream(): InputStream {
        val response = execute(checkNotNull(request))
        if (!response.isSuccessful) {
            response.close()
            throw IOException("HTTP ${response.code} while reconnecting")
        }
        // A server that suddenly honours a Range-free request with 206 is still sending from byte 0.
        return checkNotNull(response.body).byteStream()
    }

    // Caller holds the lock.
    private fun write(data: ByteArray, count: Int) {
        val destination = checkNotNull(store)
        var written = 0
        while (written < count) {
            val slot = (downloaded + written) % ring
            val part = minOf((count - written).toLong(), ring - slot).toInt()
            destination.seek(slot)
            destination.write(data, written, part)
            written += part
        }
        downloaded += count
    }

    companion object {
        const val CHUNK_BYTES = 64 * 1024
        const val MAX_RECONNECTS = 3
        const val MIN_CAPACITY_BYTES = 64L * 1024 * 1024
        const val MAX_CAPACITY_BYTES = 4L * 1024 * 1024 * 1024
        const val DEFAULT_AHEAD_BYTES = 128L * 1024 * 1024
        /** Space left for the rest of the device whatever the cache takes. */
        const val FREE_SPACE_FLOOR_BYTES = 1024L * 1024 * 1024

        /** Removes files left by earlier processes; an open file of a running cache stays readable once unlinked. */
        fun clearStale(directory: File) {
            directory.listFiles()?.forEach { if (it.name.endsWith(".part")) it.delete() }
        }
    }
}

/** Half the free space above a 1 GiB floor, at most 4 GiB. */
internal fun defaultNoRangeCapacity(directory: File): Long =
    noRangeCapacity(directory.usableSpace)

internal fun noRangeCapacity(usableBytes: Long): Long =
    ((usableBytes - NoRangeCache.FREE_SPACE_FLOOR_BYTES) / 2).coerceIn(0L, NoRangeCache.MAX_CAPACITY_BYTES)

/**
 * Keeps the last source's [NoRangeCache] for a short while after its player is released. Every start
 * (Replay, Try again, a new episode of the same link) builds a new engine; without this the new one
 * would download the whole file again from a server that ignores Range, while the old cache file,
 * possibly complete, is deleted. Holds one cache; a different link or [KEEP_MS] of disuse closes it.
 */
internal class NoRangeCacheShelf(private val keepMs: Long, private val scheduler: ScheduledExecutorService) {
    private var key: String? = null
    private var cache: NoRangeCache? = null
    private var expiry: ScheduledFuture<*>? = null

    /** Shelve [cache] for [key] (the link and its headers), replacing any shelved cache. An unused cache is closed. */
    @Synchronized fun retain(key: String, cache: NoRangeCache) {
        if (this.cache === cache) return
        discard()
        if (!cache.isActive) { cache.close(); return }
        this.key = key
        this.cache = cache
        expiry = scheduler.schedule({ expire(cache) }, keepMs, TimeUnit.MILLISECONDS)
    }

    /** The shelved cache for [key], now the caller's; anything else shelved is closed. */
    @Synchronized fun take(key: String): NoRangeCache? {
        val held = cache?.takeIf { this.key == key } ?: run { discard(); return null }
        expiry?.cancel(false)
        this.cache = null; this.key = null; expiry = null
        return held
    }

    @Synchronized fun discard() {
        expiry?.cancel(false)
        cache?.close()
        cache = null; key = null; expiry = null
    }

    @Synchronized private fun expire(expired: NoRangeCache) { if (cache === expired) discard() }

    companion object {
        const val KEEP_MS = 10 * 60_000L
        val shared by lazy {
            NoRangeCacheShelf(KEEP_MS, Executors.newSingleThreadScheduledExecutor { task ->
                Thread(task, "Kleer no-Range shelf").apply { isDaemon = true }
            })
        }
    }
}

/**
 * Media3's HTTP source until the server is found to ignore Range, then [NoRangeCache]. Only for
 * progressive files: the switch happens inside [open], when [RangeIgnoredDetector] hands the full-file
 * response to the cache, so Media3 never sees the error and never skips through the body itself.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class NoRangeAwareDataSource(private val upstream: DataSource, private val cache: NoRangeCache,
    nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() }) : DataSource {
    // Upstream reads only: the cache downloads on its own thread and is never left waiting on the player.
    private val idle = StaleConnectionGuard(nowMs = nowMs)
    private var spec: DataSpec? = null
    private var consumed = 0L
    /** Reports cache reads; upstream reports its own transfers, so each byte is counted once. */
    private val reporter = object : BaseDataSource(true) {
        override fun open(dataSpec: DataSpec): Long = throw UnsupportedOperationException()
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = throw UnsupportedOperationException()
        override fun getUri(): Uri? = null
        override fun close() {}
        fun initializing(dataSpec: DataSpec) = transferInitializing(dataSpec)
        fun started(dataSpec: DataSpec) = transferStarted(dataSpec)
        fun transferred(bytes: Int) = bytesTransferred(bytes)
        fun ended() = transferEnded()
    }
    private var cached = false
    private var opened = false
    private var uri: Uri? = null
    private var position = 0L
    private var remaining = C.LENGTH_UNSET.toLong()

    override fun addTransferListener(transferListener: TransferListener) {
        reporter.addTransferListener(transferListener)
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        if (!cache.isActive) {
            try {
                return upstream.open(dataSpec).also { cached = false; spec = dataSpec; consumed = 0; idle.touched() }
            } catch (error: IOException) {
                if (!error.isRangeHandover()) throw error
                try { upstream.close() } catch (_: IOException) {}
            }
        }
        cached = true
        reporter.initializing(dataSpec)
        val available = cache.open(dataSpec.position)
        position = dataSpec.position
        remaining = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            else -> available
        }
        opened = true
        reporter.started(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (!cached) {
            // The player stopped reading for a while (buffer full, or the viewer paused): do not continue a
            // connection the server may have given up on. An error here is an ordinary load error, retried upstream.
            val opened = spec
            if (opened != null && length > 0 && idle.stale()) {
                try { upstream.close() } catch (_: IOException) {}
                upstream.open(opened.subrange(consumed))
            }
            val read = upstream.read(buffer, offset, length)
            if (read > 0) consumed += read
            idle.touched()
            return read
        }
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val wanted = if (remaining == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), remaining).toInt()
        val read = cache.read(position, buffer, offset, wanted)
        if (read == C.RESULT_END_OF_INPUT) return read
        position += read
        if (remaining != C.LENGTH_UNSET.toLong()) remaining -= read
        reporter.transferred(read)
        return read
    }

    override fun getUri(): Uri? = if (cached) uri else upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = if (cached) cache.responseHeaders else upstream.responseHeaders

    override fun close() {
        if (!cached) { upstream.close(); return }
        if (opened) { opened = false; reporter.ended() }
    }

    class Factory(private val upstream: DataSource.Factory, private val cache: NoRangeCache) : DataSource.Factory {
        override fun createDataSource(): DataSource = NoRangeAwareDataSource(upstream.createDataSource(), cache)
    }
}

