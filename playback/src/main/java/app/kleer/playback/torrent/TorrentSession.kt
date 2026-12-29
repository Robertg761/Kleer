package app.kleer.playback.torrent
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong
import org.libtorrent4j.TorrentInfo

class TorrentSelection(val layout: TorrentLayout, val file: TorrentFile, val canonicalInfoHash: String) {
 override fun toString() = "TorrentSelection([private])"
}
data class TorrentProgress(val peers: Int, val seeds: Int, val rateBytesPerSecond: Long)
sealed interface TorrentSessionState {
 data object FindingPeers: TorrentSessionState
 data object Buffering: TorrentSessionState
 data object Ready: TorrentSessionState
 data object Stalled: TorrentSessionState
 data object Paused: TorrentSessionState
 data object Closed: TorrentSessionState
 data class Failed(val failure: TorrentSessionFailure): TorrentSessionState
}
internal interface TorrentBackend {
 interface Events {
  fun metadata(layout: TorrentLayout, canonicalInfoHash: String)
  fun piece(ticket: Long,index: Int,bytes: ByteArray)
  fun stalled(stalled: Boolean)
  fun failure(failure: TorrentSessionFailure)
  fun checkStorage(): Boolean
  /** Swarm statistics, about once a second. */
  fun progress(peers: Int, seeds: Int, rateBytesPerSecond: Long) {}
 }
 fun start(source: TorrentSource,directory: File,events: Events)
 fun select(selection: TorrentSelection)
 fun prioritize(ranges: Map<Long,IntRange>)
 /** Pieces background reads want: low priority, no deadline, and never a reason for a pause fence. */
 fun prioritizeBackground(pieces: Set<Int>) {}
 /**
  * Pieces past the newest reader's window to download from spare capacity (ReadAheadPolicy), or null for none.
  * Low priority, no deadline, granted only within the write budget's read-ahead share (planReadAhead), and
  * never a reason for a pause fence. Sent after prioritize when a window moves, and before it when a reader stops:
  * the backend's tick never pairs a range with the windows left after its reader stopped.
  */
 fun readAhead(range: IntRange?) {}
 fun request(ticket: Long,index: Int,destination: ByteArray? = null)
 /** A read nobody is watching: served after playback reads and never reported as a stall. */
 fun requestBackground(ticket: Long,index: Int) = request(ticket, index)
 fun cancelRequest(ticket: Long)
 fun pause()
 fun resume()
 /** The default network or its addresses changed. Must not block or call native code on the caller's thread. */
 fun networkChanged() {}
 fun stop()
}
/** Each read has a ticket in addition to its reader generation; native alerts never identify readers. */
class TorrentSession internal constructor(
    private val source: TorrentSource,
    private val storage: TorrentStorage,
    private val backend: TorrentBackend,
) : ReusablePieceSource {
    private val monitor = Any()
    private val closeMutex = Mutex()
    private val mutableState = MutableStateFlow<TorrentSessionState>(TorrentSessionState.FindingPeers)
    val state: StateFlow<TorrentSessionState> = mutableState.asStateFlow()
    private val mutableProgress = MutableStateFlow<TorrentProgress?>(null)
    /** Connected peers and download speed, for "is anyone sharing this?" feedback while loading. */
    val progress: StateFlow<TorrentProgress?> = mutableProgress.asStateFlow()
    private val ready = CompletableDeferred<TorrentSelection>()
    private var selection: TorrentSelection? = null
    @Volatile private var terminal = false // Read without the monitor only by networkChanged.
    private var paused = false
    private var released = false
    private val ranges = mutableMapOf<Long, IntRange>()
    private val background = mutableMapOf<Long, IntRange>()
    // Read-ahead (ReadAheadPolicy): each reader's first piece, the last range sent, and its inputs.
    private val origins = mutableMapOf<Long, Int>()
    private var aheadSent: IntRange? = null
    private var spareBytes = 0L
    @Volatile private var playbackRate = 0L
    /** [background] waiters belong to readBackground: they never change Buffering/Ready/Stalled. */
    private data class Waiter(val reader: Long, val index: Int, val result: CompletableDeferred<ByteArray>, val background: Boolean = false)
    private val waiters = mutableMapOf<Long, Waiter>()

    private val events = object : TorrentBackend.Events {
        override fun metadata(layout: TorrentLayout, canonicalInfoHash: String) = synchronized(monitor) {
            if (terminal || selection != null) return@synchronized
            try {
                if (!canonicalInfoHash.matches(Regex("[0-9a-f]{40}"))) throw TorrentSessionException(TorrentSessionFailure.INVALID_SOURCE)
                val selected = TorrentSelection(layout, selectTorrentFile(layout, source.fileIndex, source.filenameHint,
                    source.fileMustInclude, source.episodeHint), canonicalInfoHash)
                storage.checkSpace()
                backend.select(selected)
                selection = selected
                mutableState.value = if (paused) TorrentSessionState.Paused else TorrentSessionState.Buffering
                ready.complete(selected)
            } catch (e: TorrentSessionException) { fail(e.failure) }
            catch (e: TorrentReadException) { fail(when (e.failure) {
                TorrentReadFailure.UNSUPPORTED_FORMAT -> TorrentSessionFailure.UNSUPPORTED_FORMAT
                TorrentReadFailure.DISC_WITHOUT_MAIN -> TorrentSessionFailure.DISC_WITHOUT_MAIN
                TorrentReadFailure.NO_VIDEO -> TorrentSessionFailure.NO_VIDEO
                else -> TorrentSessionFailure.INVALID_FILE
            }) }
            catch (_: Exception) { fail(TorrentSessionFailure.NATIVE) }
            Unit
        }
        override fun piece(ticket: Long, index: Int, bytes: ByteArray) = synchronized(monitor) {
            if (terminal) return@synchronized
            val waiter = waiters.remove(ticket) ?: return@synchronized
            val layout = selection?.layout ?: return@synchronized
            val expected = minOf(layout.pieceLength.toLong(), layout.totalSize - index.toLong() * layout.pieceLength)
            if (waiter.index != index || expected != bytes.size.toLong()) {
                waiter.result.completeExceptionally(TorrentSessionException(TorrentSessionFailure.NATIVE))
                fail(TorrentSessionFailure.NATIVE)
            } else {
                waiter.result.complete(bytes)
                if (!paused && !waiter.background) mutableState.value = TorrentSessionState.Ready
            }
            Unit
        }
        override fun stalled(stalled: Boolean) = synchronized(monitor) {
            if (!terminal && !paused) {
                mutableState.value = when {
                    stalled -> TorrentSessionState.Stalled
                    mutableState.value == TorrentSessionState.Ready && waiters.values.all { it.background } -> TorrentSessionState.Ready
                    selection == null -> TorrentSessionState.FindingPeers
                    else -> TorrentSessionState.Buffering
                }
            }
        }
        override fun failure(failure: TorrentSessionFailure) = synchronized(monitor) { fail(failure) }
        override fun progress(peers: Int, seeds: Int, rateBytesPerSecond: Long) {
            if (!terminal) mutableProgress.value = TorrentProgress(peers.coerceAtLeast(0), seeds.coerceAtLeast(0), rateBytesPerSecond)
        }
        override fun checkStorage(): Boolean = synchronized(monitor) {
            if (terminal) false
            else try { storage.checkSpace(); true }
            catch (_: Exception) { fail(TorrentSessionFailure.STORAGE); false }
        }
    }

    internal fun start() = synchronized(monitor) {
        if (terminal) throw CancellationException("Torrent stopped")
        try { storage.checkSpace(); backend.start(source, storage.directory, events) }
        catch (e: TorrentSessionException) { fail(e.failure); throw e }
        catch (_: Exception) { fail(TorrentSessionFailure.NATIVE); throw TorrentSessionException(TorrentSessionFailure.NATIVE) }
    }

    suspend fun awaitReady(): TorrentSelection = ready.await()

    override suspend fun readVerifiedPiece(readerId: Long, index: Int, destination: ByteArray?): ByteArray {
        val ticket = tickets.incrementAndGet()
        val result = CompletableDeferred<ByteArray>()
        synchronized(monitor) {
            requireActive()
            if (index !in (ranges[readerId] ?: IntRange.EMPTY)) throw CancellationException("Torrent reader stopped")
            if (waiters.values.count { !it.background } >= MAX_READERS) throw TorrentSessionException(TorrentSessionFailure.LIMIT)
            storage.checkSpaceOrFail()
            waiters[ticket] = Waiter(readerId, index, result)
            try { backend.request(ticket, index, destination) }
            catch (_: Exception) { fail(TorrentSessionFailure.NATIVE) }
            if (!paused && !terminal) mutableState.value = TorrentSessionState.Buffering
        }
        try { return result.await() }
        finally {
            synchronized(monitor) {
                waiters.remove(ticket)
                backend.cancelRequest(ticket)
            }
        }
    }

    /**
     * Reads [length] bytes at [start] of [file] (the selected video, or a subtitle file next to it) without
     * disturbing playback: pieces download at low priority with no deadline, never force a pause fence,
     * are read after playback reads, and never show as Buffering or Stalled. Each call costs whole pieces,
     * so spans are capped. Cancelling the caller releases its pieces (those already granted finish at low priority,
     * so their credit returns when they verify); cancel(), close() and failures settle it.
     */
    suspend fun readBackground(file: TorrentFile, start: Long, length: Int): ByteArray {
        val id = backgroundIds.decrementAndGet() // Negative: PieceReader ids are positive.
        val pieces: IntRange
        val layout: TorrentLayout
        synchronized(monitor) {
            requireActive()
            val chosen = selection ?: throw TorrentReadException(TorrentReadFailure.INVALID_FILE, "Torrent metadata is not ready")
            layout = chosen.layout
            if (file !in layout.files || (file != chosen.file && !isTorrentSubtitleFile(file))) {
                throw TorrentReadException(TorrentReadFailure.INVALID_FILE, "Torrent file cannot be read in the background")
            }
            if (start < 0 || length !in 1..MAX_BACKGROUND_READ_BYTES || start > file.size - length) {
                throw TorrentReadException(TorrentReadFailure.INVALID_RANGE, "Requested torrent byte range is invalid")
            }
            val first = (file.offset + start) / layout.pieceLength
            val last = (file.offset + start + length - 1) / layout.pieceLength
            if (last - first + 1 > MAX_BACKGROUND_PIECES || (last - first + 1) * layout.pieceLength > MAX_BACKGROUND_SPAN_BYTES) {
                throw TorrentReadException(TorrentReadFailure.INVALID_RANGE, "Background read spans too many pieces")
            }
            if (background.size >= MAX_BACKGROUND_READS) throw TorrentSessionException(TorrentSessionFailure.LIMIT)
            storage.checkSpaceOrFail()
            pieces = first.toInt()..last.toInt()
            background[id] = pieces
            try { backend.prioritizeBackground(backgroundPieces()) } catch (_: Exception) { fail(TorrentSessionFailure.NATIVE) }
        }
        try {
            val output = ByteArray(length)
            val wanted = file.offset + start
            for (index in pieces) {
                val ticket = tickets.incrementAndGet()
                val result = CompletableDeferred<ByteArray>()
                synchronized(monitor) {
                    requireActive()
                    waiters[ticket] = Waiter(id, index, result, background = true)
                    try { backend.requestBackground(ticket, index) } catch (_: Exception) { fail(TorrentSessionFailure.NATIVE) }
                }
                val piece = try { result.await() } finally { synchronized(monitor) { waiters.remove(ticket); backend.cancelRequest(ticket) } }
                val pieceStart = index.toLong() * layout.pieceLength
                val from = maxOf(wanted, pieceStart)
                val to = minOf(wanted + length, pieceStart + piece.size)
                if (to > from) piece.copyInto(output, (from - wanted).toInt(), (from - pieceStart).toInt(), (to - pieceStart).toInt())
            }
            return output
        } finally {
            synchronized(monitor) {
                background.remove(id)
                if (!terminal) runCatching { backend.prioritizeBackground(backgroundPieces()) }
            }
        }
    }
    private fun backgroundPieces(): Set<Int> = background.values.flatMapTo(HashSet()) { it.toList() }

    override fun prioritize(readerId: Long, firstPiece: Int, lastPiece: Int) = synchronized(monitor) {
        requireActive()
        val chosen = selection ?: throw TorrentSessionException(TorrentSessionFailure.INVALID_FILE)
        val file = chosen.file
        val pieceLength = chosen.layout.pieceLength
        val firstAllowed = file.offset / pieceLength
        val lastAllowed = if (file.size == 0L) -1 else (file.offset + file.size - 1) / pieceLength
        if (firstPiece.toLong() < firstAllowed || lastPiece.toLong() > lastAllowed || lastPiece < firstPiece) {
            throw TorrentReadException(TorrentReadFailure.INVALID_RANGE, "Invalid torrent playback window")
        }
        val updated = ranges.toMutableMap().apply { put(readerId, firstPiece..lastPiece) }
        if (updated.size > MAX_READERS || windowBytes(updated.values, 1) > MAX_DEADLINES || windowBytes(updated.values, pieceLength) > MAX_WINDOW_BYTES) {
            throw TorrentSessionException(TorrentSessionFailure.LIMIT)
        }
        val spare = storage.checkSpaceOrFail()
        ranges.clear(); ranges.putAll(updated)
        origins.getOrPut(readerId) { firstPiece }
        try { backend.prioritize(ranges.toMap()) } catch (_: Exception) { fail(TorrentSessionFailure.NATIVE) }
        spareBytes = spare
        updateReadAhead()
    }

    override fun cancelReader(readerId: Long) = synchronized(monitor) {
        ranges.remove(readerId)
        origins.remove(readerId)
        val old = waiters.filterValues { it.reader == readerId }.keys
        old.forEach { ticket ->
            waiters.remove(ticket)?.result?.cancel(CancellationException("Torrent reader stopped"))
            backend.cancelRequest(ticket)
        }
        // The range first: between two backend calls a tick could otherwise grant read-ahead for the stopped
        // reader against the windows left (none, on a seek). Stopping a reader moves no piece into a window.
        if (!terminal) { updateReadAhead(); runCatching { backend.prioritize(ranges.toMap()) } }
        Unit
    }

    /**
     * The selected file's average bytes per second, from the engine once Media3 knows the duration; 0 turns
     * read-ahead off. Lock-free for the main thread: it takes effect with the reader's next window move.
     */
    fun setPlaybackRate(bytesPerSecond: Long) { playbackRate = bytesPerSecond.coerceAtLeast(0) }

    /** From [ranges] as they now are; see TorrentBackend.readAhead for its order with the windows. */
    private fun updateReadAhead() {
        if (terminal) return
        val chosen = selection ?: return
        val file = chosen.file
        val pieceLength = chosen.layout.pieceLength
        val lastAllowed = if (file.size == 0L) -1 else ((file.offset + file.size - 1) / pieceLength).toInt()
        origins.keys.retainAll(ranges.keys)
        val plan = ReadAheadPolicy.plan(ranges, origins, lastAllowed, pieceLength, playbackRate, spareBytes)
        if (plan == aheadSent) return
        // An optimisation only: a refusal is retried with the next window move and never fails playback.
        if (runCatching { backend.readAhead(plan) }.isSuccess) aheadSent = plan
    }

    fun pause() = synchronized(monitor) {
        if (!terminal) { paused = true; backend.pause(); mutableState.value = TorrentSessionState.Paused }
    }
    fun resume() = synchronized(monitor) {
        if (!terminal) {
            storage.checkSpaceOrFail()
            paused = false; backend.resume()
            mutableState.value = if (selection == null) TorrentSessionState.FindingPeers else TorrentSessionState.Buffering
        }
    }

    /**
     * Best-effort and never terminal; forwarded while paused too. Lock-free so the main thread can call it:
     * the backend only records the request, and its own poll reopens sockets and re-announces.
     */
    fun networkChanged() { if (!terminal) try { backend.networkChanged() } catch (_: Exception) { } }

    /** Synchronous UI-safe invalidation. Native stop/join is exclusively in close(). */
    fun cancel() = synchronized(monitor) {
        terminal = true
        ranges.clear(); background.clear(); origins.clear(); aheadSent = null
        ready.cancel(CancellationException("Torrent stopped"))
        val cancelled = waiters.toMap()
        waiters.clear() // Completion may synchronously resume an Unconfined reader's finally block.
        cancelled.keys.forEach { backend.cancelRequest(it) }
        cancelled.values.forEach { it.result.cancel(CancellationException("Torrent stopped")) }
        runCatching { backend.pause() }
        mutableState.value = TorrentSessionState.Closed
    }

    /** Cancellation cannot interrupt ownership release. Failure retains storage and allows a retry. */
    suspend fun close() {
        cancel()
        withContext(NonCancellable + Dispatchers.IO) {
            closeMutex.withLock {
                if (released) return@withLock
                try { backend.stop() }
                catch (_: Throwable) { throw TorrentSessionException(TorrentSessionFailure.RELEASE) }
                storage.releaseAfterNativeStopped()
                released = true
            }
        }
    }

    private fun requireActive() {
        if (terminal) {
            val error = (mutableState.value as? TorrentSessionState.Failed)?.failure
            if (error != null) throw TorrentSessionException(error)
            throw CancellationException("Torrent stopped")
        }
    }
    private fun fail(failure: TorrentSessionFailure) {
        if (terminal) return
        terminal = true
        val error = TorrentSessionException(failure)
        ready.completeExceptionally(error)
        val failed = waiters.toMap()
        waiters.clear(); ranges.clear(); background.clear(); origins.clear(); aheadSent = null
        failed.keys.forEach { backend.cancelRequest(it) }
        failed.values.forEach { it.result.completeExceptionally(error) }
        runCatching { backend.pause() }
        mutableState.value = TorrentSessionState.Failed(failure)
    }
    private fun TorrentStorage.checkSpaceOrFail(): Long {
        try { return checkSpace() } catch (e: TorrentSessionException) { fail(e.failure); throw e }
    }
    private fun windowBytes(windows: Collection<IntRange>, pieceLength: Int): Long {
        var total = 0L
        var end = -1L
        for (range in windows.sortedBy { it.first }) {
            total += (range.last.toLong() - maxOf(end, range.first.toLong() - 1)).coerceAtLeast(0) * pieceLength
            end = maxOf(end, range.last.toLong())
        }
        return total
    }
    companion object {
        private val tickets = AtomicLong()
        private val backgroundIds = AtomicLong()
        private const val MAX_READERS = 8
        private const val MAX_BACKGROUND_READS = 2
        // A subtitle file (at most 8 MiB) in 16 KiB pieces is 513 pieces; 32 MiB is the background budget share.
        private const val MAX_BACKGROUND_PIECES = 1024L
        private const val MAX_BACKGROUND_SPAN_BYTES = 32L * 1024 * 1024
        private const val MAX_BACKGROUND_READ_BYTES = 8 * 1024 * 1024
        private const val MAX_DEADLINES = 4096L
        internal const val MAX_WINDOW_BYTES = 64L * 1024 * 1024
    }
}

/** Production has one coordinator; failed shutdown leaves current installed and blocks a new session. */
class TorrentSessionCoordinator internal constructor(
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val create: (File, TorrentSource) -> TorrentSession,
) {
    private val mutex = Mutex()
    @Volatile private var current: TorrentSession? = null

    suspend fun open(cacheRoot: File, source: TorrentSource): TorrentSession = mutex.withLock {
        current?.close() // Retained until close succeeds, including across cancellation.
        current = null
        currentCoroutineContext().ensureActive()
        var installed: TorrentSession? = null
        try {
            // Cleanup wraps the dispatcher handoff as well as startup: withContext may discard a
            // successful result when the caller is cancelled on return to its original dispatcher.
            withContext(dispatcher) {
                TorrentStorage.cleanAbandoned(cacheRoot)
                val next = create(cacheRoot, source)
                installed = next
                current = next
                next.start()
                currentCoroutineContext().ensureActive()
                next
            }
        } catch (error: Throwable) {
            installed?.let { next ->
                next.cancel()
                next.close() // NonCancellable; failed release retains current and its ownership lock.
                if (current === next) current = null
            }
            throw error
        }
    }

    /**
     * Removes torrent data left by a process that died mid-playback. Called once at startup, so the space comes
     * back even when no torrent is opened again; serialised with [open], and a no-op while a session is live.
     */
    suspend fun cleanAbandoned(cacheRoot: File) = mutex.withLock {
        if (current == null) withContext(dispatcher) { TorrentStorage.cleanAbandoned(cacheRoot) }
    }

    fun cancelCurrent() { current?.cancel() }
    suspend fun closeCurrent() = mutex.withLock { current?.close(); current = null }

    companion object {
        val shared: TorrentSessionCoordinator by lazy {
            val hints = SwarmHintCache<TorrentInfo>()
            TorrentSessionCoordinator { root, source ->
                // Outside torrent-playback, so storage cleanup and release never touch it.
                val dht = DhtStateStore(File(root, "torrent-network/dht-state"))
                TorrentSession(source, TorrentStorage(root), LibtorrentBackend(dhtState = dht, hints = hints))
            }
        }
    }
}
