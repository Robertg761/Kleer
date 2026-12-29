package app.kleer.playback.torrent

import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Returns an owned, immutable, complete verified piece. Never return sparse-file bytes.
 * prioritize REPLACES only this reader's range, including obsolete native deadlines.
 * cancelReader must promptly settle this reader's suspended requests and clear its priorities;
 * it must preserve the session and other readers. Late native alerts are discarded by ID.
 */
interface VerifiedPieceSource {
    suspend fun readVerifiedPiece(readerId: Long, index: Int): ByteArray
    fun prioritize(readerId: Long, firstPiece: Int, lastPiece: Int)
    fun cancelReader(readerId: Long)
}

/** Opt in explicitly. A wrapper that delegates [VerifiedPieceSource] can still intercept every read. */
internal interface ReusablePieceSource : VerifiedPieceSource {
    /**
     * [destination] is an exclusively owned, evicted piece of the exact size requested. A source
     * can overwrite it in full with verified bytes or ignore it and return a fresh owned array.
     * The cache gives up the array even if this request is cancelled or fails.
     */
    suspend fun readVerifiedPiece(readerId: Long, index: Int, destination: ByteArray?): ByteArray
    override suspend fun readVerifiedPiece(readerId: Long, index: Int): ByteArray =
        readVerifiedPiece(readerId, index, null)
}

/**
 * One cache per source/layout (a Factory owns one); never share across torrents.
 * Only one miss may allocate an owned piece at a time. Reserve space before asking the source.
 * At most 1024 entries also bounds metadata overhead for malformed tiny-piece layouts.
 * Cached arrays never escape: the consumer copies directly under the cache monitor.
 * A pathological non-cooperative cancelled source retains the miss permit until it returns;
 * newer misses cannot accumulate unbounded buffers behind it. Cache hits remain available.
 */
internal class VerifiedPieceCache(private val targetBytes: Int = CACHE_TARGET_BYTES) {
    init { require(targetBytes in 1..CACHE_TARGET_BYTES) }

    private val monitor = Any()
    private val miss = Mutex()
    private val pieces = LinkedHashMap<Int, ByteArray>(16, 0.75f, true)
    private var lastKey: Int? = null
    private var bytes = 0L

    inline fun ifCached(index: Int, consume: (ByteArray) -> Unit) {
        synchronized(monitor) {
            // Reuse the boxed map key across small reads, even for piece indices above 127.
            if (lastKey != index) lastKey = index
            pieces[lastKey]?.let(consume)
        }
    }

    suspend fun usePiece(index: Int, expectedBytes: Int, source: VerifiedPieceSource, readerId: Long, consume: (ByteArray) -> Int): Int {
        ifCached(index) { return consume(it) }
        return miss.withLock {
            currentCoroutineContext().ensureActive()
            var destination: ByteArray? = null
            synchronized(monitor) {
                pieces[index]?.let { return@withLock consume(it) }
                val limit = maxOf(targetBytes, expectedBytes).toLong()
                val iterator = pieces.entries.iterator()
                while ((bytes + expectedBytes > limit || pieces.size >= 1024) && iterator.hasNext()) {
                    val evicted = iterator.next().value
                    bytes -= evicted.size
                    iterator.remove()
                    // All hits finish copying under this same monitor. Only a removed entry
                    // can change hands, and a short final piece must never inherit a long tail.
                    if (evicted.size == expectedBytes) destination = evicted
                }
            }
            val owned = if (source is ReusablePieceSource) {
                source.readVerifiedPiece(readerId, index, destination)
            } else {
                source.readVerifiedPiece(readerId, index)
            }
            currentCoroutineContext().ensureActive()
            if (owned.size != expectedBytes) throw TorrentReadException(TorrentReadFailure.INVALID_PIECE, "Verified piece has an unexpected byte length")
            synchronized(monitor) {
                // consume checks the reader generation before any caller buffer mutation.
                val result = consume(owned)
                pieces[index] = owned
                bytes += owned.size
                result
            }
        }
    }
}

/** Seekable selected-file view. close and seek may interrupt a read from another thread. */
class PieceReader internal constructor(
    private val layout: TorrentLayout,
    private val file: TorrentFile,
    private val source: VerifiedPieceSource,
    private val cache: VerifiedPieceCache,
) {
    constructor(layout: TorrentLayout, file: TorrentFile, source: VerifiedPieceSource) : this(layout, file, source, VerifiedPieceCache())

    private class Generation(val id: Long) {
        val job = SupervisorJob()
        val stopped = CompletableDeferred<Unit>()
        var sentWindow: LongRange? = null // Guarded by monitor.
    }
    private val monitor = Any()
    private val reads = Mutex()
    private var generation: Generation? = null
    private var closed = false
    private var position = 0L
    private var remaining = 0L

    init {
        layout.validate()
        if (file !in layout.files) throw TorrentReadException(TorrentReadFailure.INVALID_FILE, "Selected file is absent from the torrent layout")
    }

    /** length -1 means unknown. A known length is clipped to the selected file's end. */
    fun seek(position: Long, length: Long = -1): Long = synchronized(monitor) {
        if (closed) closedError()
        if (position < 0 || position > file.size || length < -1 || (length >= 0 && position > Long.MAX_VALUE - length)) {
            throw TorrentReadException(TorrentReadFailure.INVALID_RANGE, "Requested torrent byte range is invalid")
        }
        generation?.let(::stopGeneration)
        val nextId = ids.incrementAndGet()
        if (nextId <= 0) throw TorrentReadException(TorrentReadFailure.CLOSED, "Reader identity space exhausted")
        val next = Generation(nextId)
        generation = next
        this.position = position
        remaining = if (length == -1L) file.size - position else minOf(length, file.size - position)
        if (remaining > 0) prioritize(next)
        remaining
    }

    /** Media3's blocking entry point. Only a miss or contention needs a coroutine. */
    internal fun readBlocking(buffer: ByteArray, offset: Int, length: Int): Int {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        return readOrWait(buffer, offset, length) { current ->
            runBlocking { readSlow(current, buffer, offset, length) }
        }
    }

    suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        currentCoroutineContext().ensureActive()
        return readOrWait(buffer, offset, length) { current -> readSlow(current, buffer, offset, length) }
    }

    private inline fun readOrWait(buffer: ByteArray, offset: Int, length: Int, fallback: (Generation) -> Int): Int {
        require(offset >= 0 && length >= 0 && offset <= buffer.size && length <= buffer.size - offset) { "Invalid destination byte range" }
        val current = synchronized(monitor) {
            if (closed) closedError()
            val gen = generation ?: throw TorrentReadException(TorrentReadFailure.INVALID_RANGE, "Reader has not been positioned")
            if (length == 0) return 0
            if (remaining == 0L) return -1
            gen
        }
        if (reads.tryLock()) {
            try {
                val absolute = readPosition(current)
                if (absolute < 0) return -1
                cache.ifCached((absolute / layout.pieceLength).toInt()) { piece ->
                    return copySlice(current, absolute, piece, buffer, offset, length)
                }
            } finally {
                reads.unlock()
            }
        }
        // Another read may advance the position before we reacquire reads. A seek must
        // cancel this read, so keep its original generation even across the fallback.
        return fallback(current)
    }

    private suspend fun readSlow(current: Generation, buffer: ByteArray, offset: Int, length: Int): Int {
        // The operation belongs to this reader, not the caller's structured job: cancellation
        // must release Media3 immediately even if a broken source ignores cancellation.
        val operation = CoroutineScope(currentCoroutineContext().minusKey(Job) + current.job).async {
            reads.withLock {
                val absolute = readPosition(current)
                if (absolute < 0) return@withLock -1
                val pieceIndex = (absolute / layout.pieceLength).toInt()
                val pieceStart = pieceIndex.toLong() * layout.pieceLength
                val expected = minOf(layout.pieceLength.toLong(), layout.totalSize - pieceStart).toInt()
                cache.usePiece(pieceIndex, expected, source, current.id) { piece ->
                    copySlice(current, absolute, piece, buffer, offset, length)
                }
            }
        }
        return try {
            select {
                current.stopped.onAwait { throw CancellationException("Torrent reader was closed or repositioned") }
                operation.onAwait { it }
            }
        } finally {
            operation.cancel()
        }
    }

    // Called with reads held. Release the reader monitor before entering the cache.
    private fun readPosition(current: Generation): Long = synchronized(monitor) {
        checkCurrent(current)
        if (remaining == 0L) return -1L
        prioritize(current)
        file.offset + position // validated offset + size bounds this addition
    }

    // Both paths take the cache monitor first, then recheck the generation before writing.
    private fun copySlice(current: Generation, absolute: Long, piece: ByteArray, buffer: ByteArray, offset: Int, length: Int): Int =
        synchronized(monitor) {
            checkCurrent(current)
            val within = (absolute % layout.pieceLength).toInt()
            val count = minOf(length.toLong(), remaining, (piece.size - within).toLong()).toInt()
            piece.copyInto(buffer, offset, within, within + count)
            position += count
            remaining -= count
            count
        }

    fun close() = synchronized(monitor) {
        if (!closed) {
            closed = true
            generation?.let(::stopGeneration)
            generation = null
        }
    }

    private fun prioritize(current: Generation) {
        val absolute = file.offset + position
        val first = absolute / layout.pieceLength
        val lastInRange = (absolute + remaining - 1) / layout.pieceLength
        // Full pieces beyond the current piece must fit in the 8 MiB lookahead budget.
        val last = minOf(lastInRange, first + LOOKAHEAD_BYTES / layout.pieceLength)
        // The window moves only when the reader crosses a piece. Extractors read a few bytes at a time,
        // and each grant re-posts a priority and a deadline per window piece to libtorrent's network thread.
        if (current.sentWindow?.let { it.first == first && it.last == last } == true) return
        source.prioritize(current.id, first.toInt(), last.toInt())
        current.sentWindow = first..last // Only after success: a refused grant is retried by the next read.
    }
    private fun checkCurrent(current: Generation) {
        if (closed || generation !== current || current.stopped.isCompleted) throw CancellationException("Stale torrent reader")
    }
    private fun stopGeneration(current: Generation) {
        current.stopped.complete(Unit)
        current.job.cancel()
        source.cancelReader(current.id)
    }
    private fun closedError(): Nothing = throw TorrentReadException(TorrentReadFailure.CLOSED, "Torrent reader is closed")

    private companion object { val ids = AtomicLong(0) }
}
