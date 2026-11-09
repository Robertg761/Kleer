package app.kleer.playback.torrent
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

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
 fun request(ticket: Long,index: Int)
 fun cancelRequest(ticket: Long)
 fun pause()
 fun resume()
 fun stop()
}
/** Each read has a ticket in addition to its reader generation; native alerts never identify readers. */
class TorrentSession internal constructor(
    private val source: TorrentSource,
    private val storage: TorrentStorage,
    private val backend: TorrentBackend,
) : VerifiedPieceSource {
    private val monitor = Any()
    private val closeMutex = Mutex()
    private val mutableState = MutableStateFlow<TorrentSessionState>(TorrentSessionState.FindingPeers)
    val state: StateFlow<TorrentSessionState> = mutableState.asStateFlow()
    private val mutableProgress = MutableStateFlow<TorrentProgress?>(null)
    /** Connected peers and download speed, for "is anyone sharing this?" feedback while loading. */
    val progress: StateFlow<TorrentProgress?> = mutableProgress.asStateFlow()
    private val ready = CompletableDeferred<TorrentSelection>()
    private var selection: TorrentSelection? = null
    private var terminal = false
    private var paused = false
    private var released = false
    private val ranges = mutableMapOf<Long, IntRange>()
    private data class Waiter(val reader: Long, val index: Int, val result: CompletableDeferred<ByteArray>)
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
                if (!paused) mutableState.value = TorrentSessionState.Ready
            }
            Unit
        }
        override fun stalled(stalled: Boolean) = synchronized(monitor) {
            if (!terminal && !paused) {
                mutableState.value = when {
                    stalled -> TorrentSessionState.Stalled
                    mutableState.value == TorrentSessionState.Ready && waiters.isEmpty() -> TorrentSessionState.Ready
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

    override suspend fun readVerifiedPiece(readerId: Long, index: Int): ByteArray {
        val ticket = tickets.incrementAndGet()
        val result = CompletableDeferred<ByteArray>()
        synchronized(monitor) {
            requireActive()
            if (index !in (ranges[readerId] ?: IntRange.EMPTY)) throw CancellationException("Torrent reader stopped")
            if (waiters.size >= MAX_READERS) throw TorrentSessionException(TorrentSessionFailure.LIMIT)
            storage.checkSpaceOrFail()
            waiters[ticket] = Waiter(readerId, index, result)
            try { backend.request(ticket, index) }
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
        storage.checkSpaceOrFail()
        ranges.clear(); ranges.putAll(updated)
        try { backend.prioritize(ranges.toMap()) } catch (_: Exception) { fail(TorrentSessionFailure.NATIVE) }
    }

    override fun cancelReader(readerId: Long) = synchronized(monitor) {
        ranges.remove(readerId)
        val old = waiters.filterValues { it.reader == readerId }.keys
        old.forEach { ticket ->
            waiters.remove(ticket)?.result?.cancel(CancellationException("Torrent reader stopped"))
            backend.cancelRequest(ticket)
        }
        if (!terminal) runCatching { backend.prioritize(ranges.toMap()) }
        Unit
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

    /** Synchronous UI-safe invalidation. Native stop/join is exclusively in close(). */
    fun cancel() = synchronized(monitor) {
        terminal = true
        ranges.clear()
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
        waiters.clear(); ranges.clear()
        failed.keys.forEach { backend.cancelRequest(it) }
        failed.values.forEach { it.result.completeExceptionally(error) }
        runCatching { backend.pause() }
        mutableState.value = TorrentSessionState.Failed(failure)
    }
    private fun TorrentStorage.checkSpaceOrFail() {
        try { checkSpace() } catch (e: TorrentSessionException) { fail(e.failure); throw e }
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
        private const val MAX_READERS = 8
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

    fun cancelCurrent() { current?.cancel() }
    suspend fun closeCurrent() = mutex.withLock { current?.close(); current = null }

    companion object {
        val shared: TorrentSessionCoordinator by lazy {
            TorrentSessionCoordinator { root, source -> TorrentSession(source, TorrentStorage(root), LibtorrentBackend()) }
        }
    }
}
