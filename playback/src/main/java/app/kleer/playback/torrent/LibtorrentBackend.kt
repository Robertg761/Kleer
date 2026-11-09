package app.kleer.playback.torrent

import java.io.File
import java.net.URLEncoder
import java.util.ArrayDeque
import kotlinx.coroutines.*
import org.libtorrent4j.*
import org.libtorrent4j.alerts.*
import org.libtorrent4j.swig.settings_pack

/** Pinned 2.1.0-39 adapter. No alert or borrowed SWIG member crosses an alert callback. */
internal class LibtorrentBackend(
    private val settings: () -> SettingsPack = ::productionSettings,
    private val configure: (AddTorrentParams) -> Unit = {},
    private val stalledAfterMs: Long = 15_000,
    private val manager: SessionManager = SessionManager(),
) : TorrentBackend {
    private val monitor = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var events: TorrentBackend.Events
    private var handle: TorrentHandle? = null
    private var hash: Sha1Hash? = null
    private var added = false
    private var stopped = false
    private var releaseUncertain = false
    private var releaseConfirmed = false
    private var paused = false
    private var drainPending = false
    private var nativePaused = false
    private var writeBudget: TorrentWriteBudget? = null
    private var metadataSent = false
    private var selection: TorrentSelection? = null
    private var priorities = emptySet<Int>()
    private var ranges = emptyMap<Long, IntRange>()
    private val queued = mutableMapOf<Int, ArrayDeque<Long>>()
    private data class Flight(val ticket: Long, var cancelled: Boolean = false)
    private val flights = mutableMapOf<Int, Flight>()
    private var lastProgress = System.nanoTime()
    private var lastProgressReport = 0L
    private var lastDownloaded = 0L
    private lateinit var directory: File

    override fun start(source: TorrentSource, directory: File, events: TorrentBackend.Events) {
        this.events = events
        this.directory = directory
        try {
            val params = when (source) {
                is TorrentSource.InfoHash -> {
                    // Keep descriptor values opaque in core; validate only at the transport boundary.
                    if (!source.infoHash.matches(Regex("[a-fA-F0-9]{40}|[a-zA-Z2-7]{32}"))) invalidSource()
                    val trackers = source.sources.map { it.removePrefix("tracker:") }.filter { it.startsWith("http://") || it.startsWith("https://") || it.startsWith("udp://") || it.startsWith("wss://") || it.startsWith("ws://") }
                    AddTorrentParams.parseMagnetUri("magnet:?xt=urn:btih:" + source.infoHash + trackers.joinToString("") { "&tr=" + URLEncoder.encode(it, "UTF-8") })
                }
                is TorrentSource.Magnet -> AddTorrentParams.parseMagnetUri(source.uri)
                is TorrentSource.LocalTorrent -> AddTorrentParams().apply {
                    val info = TorrentInfo(source.bytes())
                    validatePaths(info, directory)
                    setTorrentInfo(info)
                    filePriorities(Array(info.numFiles()) { Priority.IGNORE })
                }
            }
            hash = params.torrentInfo?.infoHash() ?: params.infoHashes.best
            params.setSavePath(directory.absolutePath)
            params.setStorageMode(StorageMode.STORAGE_MODE_SPARSE)
            params.setFlags(params.flags.and_(TorrentFlags.PAUSED.or_(TorrentFlags.AUTO_MANAGED).inv())
                .or_(TorrentFlags.DEFAULT_DONT_DOWNLOAD))
            configure(params)
            manager.addListener(object : AlertListener {
                override fun types(): IntArray? = null
                override fun alert(alert: Alert<*>) {
                    // Only primitive flags, ticket ids and synchronously copied byte arrays escape here.
                    try {
                        when (alert) {
                            is AddTorrentAlert -> {
                                if (alert.error().isError) events.failure(TorrentSessionFailure.INVALID_SOURCE)
                                else synchronized(monitor) { if (!stopped) added = true }
                            }
                            is ReadPieceAlert -> readAlert(alert)
                            is TorrentPausedAlert -> acknowledgeDrain()
                            // A full disk is a storage problem the user can fix, not an unreadable torrent.
                            is FileErrorAlert -> events.failure(if (alert.error().value == ENOSPC) TorrentSessionFailure.STORAGE
                                else TorrentSessionFailure.NATIVE)
                            is TorrentErrorAlert -> events.failure(TorrentSessionFailure.NATIVE)
                            // One peer's bad metadata is retried with other peers by libtorrent; not fatal.
                            is MetadataFailedAlert -> Unit
                        }
                    } catch (_: Throwable) { events.failure(TorrentSessionFailure.NATIVE) }
                }
            })
            manager.start(SessionParams(boundedSettings(settings())))
            manager.swig().async_add_torrent(params.swig())
            scope.launch {
                while (isActive) {
                    try { poll() } catch (_: Exception) { events.failure(TorrentSessionFailure.NATIVE) }
                    delay(250)
                }
            }
        } catch (e: TorrentSessionException) { throw e }
        catch (_: Exception) { invalidSource() }
    }

    private fun poll() {
        if (!events.checkStorage()) return
        var metadata: TorrentLayout? = null
        var canonicalInfoHash: String? = null
        var stalled: Boolean? = null
        var nativeError = false
        var progress: Triple<Int, Int, Long>? = null
        synchronized(monitor) {
            if (stopped || !added) return
            if (handle == null) {
                // AddTorrentAlert.handle() is borrowed and dies with the alert; find() owns this value.
                handle = manager.find(hash ?: return) ?: return
                if (paused) beginDrain()
            }
            val current = handle ?: return
            val status = current.status()
            if (status.errorCode().isError) nativeError = true
            if (!metadataSent && status.hasMetadata()) {
                val info = current.torrentFile() ?: return
                validatePaths(info, directory)
                val files = info.files()
                metadata = TorrentLayout(info.pieceLength(), info.totalSize(), (0 until files.numFiles()).map {
                    TorrentFile(it, files.filePath(it), files.fileOffset(it), files.fileSize(it))
                }).also { it.validate() }
                // Native default_dont_download remains set; do not grant a single piece until select+prioritize.
                canonicalInfoHash = info.infoHash().toHex()
                metadataSent = true
            }
            if (!paused && !drainPending && !nativePaused && selection != null && flights.isEmpty()) {
                for ((index, tickets) in queued) {
                    if (tickets.isNotEmpty() && index !in flights && current.havePiece(index)) {
                        flights[index] = Flight(tickets.removeFirst())
                        current.readPiece(index)
                        break // One native read buffer, including cancelled-flight tombstones.
                    }
                }
            }
            // Refund verified pieces right after this poll's successful storage check (see TorrentWriteBudget).
            val budget = writeBudget
            if (budget != null && selection != null && !drainPending && !nativePaused) {
                val have = current.status(TorrentHandle.QUERY_PIECES).pieces()
                budget.releaseVerified { it < have.size() && have.getBit(it) }
            }
            val now = System.nanoTime()
            if (now - lastProgressReport >= 1_000_000_000L) {
                lastProgressReport = now
                progress = Triple(status.numPeers(), status.numSeeds(), status.downloadPayloadRate().toLong().coerceAtLeast(0))
            }
            val downloaded = status.totalPayloadDownload()
            if (downloaded != lastDownloaded) { lastProgress = System.nanoTime(); lastDownloaded = downloaded }
            val waiting = !metadataSent || queued.values.any { it.isNotEmpty() } || flights.isNotEmpty()
            stalled = waiting && (System.nanoTime() - lastProgress) / 1_000_000 >= stalledAfterMs
        }
        if (nativeError) events.failure(TorrentSessionFailure.NATIVE)
        progress?.let { (peers, seeds, rate) -> events.progress(peers, seeds, rate) }
        metadata?.let { events.metadata(it, checkNotNull(canonicalInfoHash)) }
        stalled?.let(events::stalled)
    }

    private fun readAlert(alert: ReadPieceAlert) {
        var delivery: Triple<Long, Int, ByteArray>? = null
        var failure = false
        synchronized(monitor) {
            if (stopped) return
            val index = alert.piece()
            val flight = flights.remove(index) ?: return
            if (flight.cancelled) return
            val layout = selection?.layout ?: return
            val expected = minOf(layout.pieceLength.toLong(), layout.totalSize - index.toLong() * layout.pieceLength)
            if (alert.error().isError || expected <= 0 || expected > MAX_PIECE_BYTES || alert.size().toLong() != expected || alert.bufferPtr() == 0L) {
                failure = true
            } else {
                // Never dispatch an alert, buffer pointer or borrowed handle to a coroutine/executor.
                delivery = Triple(flight.ticket, index, NativePieceCopy.copy(alert.bufferPtr(), alert.size()))
            }
        }
        if (failure) events.failure(TorrentSessionFailure.NATIVE)
        delivery?.let { events.piece(it.first, it.second, it.third) }
    }

    override fun select(selection: TorrentSelection) = synchronized(monitor) {
        if (stopped) return@synchronized
        this.selection = selection
        writeBudget = TorrentWriteBudget(selection.layout).also { if (drainPending) it.beginDrain() }
        // All file priorities remain zero. Piece windows opt in, including shared boundary pieces;
        // libtorrent's partfile holds bytes belonging to unselected files.
        applyPriorities()
    }
    override fun prioritize(ranges: Map<Long, IntRange>) = synchronized(monitor) {
        if (stopped) return@synchronized
        this.ranges = ranges.toMap()
        applyPriorities()
    }
    private fun applyPriorities() {
        val current = handle ?: return
        if (selection == null) return
        val wanted = ranges.values.flatMap { it.toList() }.toSet()
        for (piece in priorities - wanted) { current.resetPieceDeadline(piece); current.piecePriority(piece, Priority.IGNORE) }
        priorities = priorities intersect wanted
        if (paused || drainPending) return
        // Reserve before sending any grant. Reservations survive arbitrary seek/deadline churn.
        if (writeBudget?.reserve(wanted) != true) { beginDrain(); return }
        for (piece in wanted) {
            current.piecePriority(piece, Priority.TOP_PRIORITY)
            val distance = ranges.values.filter { piece in it }.minOf { piece - it.first }
            current.setPieceDeadline(piece, minOf(distance.toLong() * 250, Int.MAX_VALUE.toLong()).toInt())
        }
        priorities = wanted
        if (nativePaused) { current.resume(); nativePaused = false }
    }

    private fun beginDrain() {
        val current = handle ?: return
        if (drainPending || nativePaused) return
        drainPending = true
        writeBudget?.beginDrain()
        for (piece in priorities) { current.resetPieceDeadline(piece); current.piecePriority(piece, Priority.IGNORE) }
        priorities = emptySet()
        // Default pause is non-graceful: disconnect peers and fence pending storage operations.
        current.pause()
    }

    private fun acknowledgeDrain() {
        synchronized(monitor) {
            if (stopped || !drainPending) return
            nativePaused = true
        }
        // Keep the fence pending while checking space: racing seeks can update ranges but grant no work.
        if (!events.checkStorage()) return // Failed/cancelled fences retain all reservations.
        synchronized(monitor) {
            if (stopped || !drainPending) return
            writeBudget?.acknowledgeDrain()
            drainPending = false
            if (!paused) {
                if (selection == null) { handle?.resume(); nativePaused = false }
                else applyPriorities() // Newest ranges win after the acknowledged fence, never stale ranges.
            }
        }
    }

    override fun request(ticket: Long, index: Int) = synchronized(monitor) {
        if (stopped) return@synchronized
        queued.getOrPut(index) { ArrayDeque() }.addLast(ticket)
        lastProgress = System.nanoTime()
    }
    override fun cancelRequest(ticket: Long) = synchronized(monitor) {
        queued.values.forEach { it.remove(ticket) }
        queued.entries.removeAll { it.value.isEmpty() }
        // Preserve the flight tombstone until its callback arrives, so an old alert cannot fill a new read.
        flights.values.firstOrNull { it.ticket == ticket }?.cancelled = true
    }
    override fun pause() = synchronized(monitor) { paused = true; if (!stopped) beginDrain(); Unit }
    override fun resume() = synchronized(monitor) {
        if (!stopped) {
            paused = false
            if (!drainPending) {
                if (selection == null) { handle?.resume(); nativePaused = false }
                else applyPriorities()
            }
            lastProgress = System.nanoTime()
        }
        Unit
    }
    override fun stop() {
        synchronized(monitor) { stopped = true; paused = true; handle?.pause(); queued.clear(); flights.clear() }
        scope.cancel()
        // Do NOT hold monitor: stop joins the listener thread. Successful return is storage release.
        synchronized(monitor) {
            if (releaseConfirmed) return
            // stop() clears its Java session field before invoking the native destructor. A prior
            // throw after that point must not turn a retry's no-op return into a false release ack.
            if (releaseUncertain && !manager.isRunning) throw TorrentSessionException(TorrentSessionFailure.RELEASE)
        }
        try { manager.stop() }
        catch (error: Throwable) { synchronized(monitor) { releaseUncertain = true }; throw error }
        synchronized(monitor) { releaseConfirmed = true; handle = null; hash = null }
    }

    private fun validatePaths(info: TorrentInfo, root: File) {
        val files = info.files()
        val canonicalRoot = root.canonicalFile.toPath()
        for (index in 0 until files.numFiles()) {
            val path = files.filePath(index)
            if (path.isBlank() || File(path).isAbsolute || path.split('/', '\\').any { it == ".." } ||
                files.fileFlags(index).and_(FileStorage.FLAG_SYMLINK).non_zero() ||
                !File(root, path).canonicalFile.toPath().startsWith(canonicalRoot)) invalidSource()
        }
    }
    private fun invalidSource(): Nothing = throw TorrentSessionException(TorrentSessionFailure.INVALID_SOURCE)

    companion object {
        private const val ENOSPC = 28
        private fun boundedSettings(pack: SettingsPack) = pack.apply {
            // A zero-demand playback torrent is FINISHED, not a seed we want to announce to peers.
            // Avoid dialing a seed only to discard it as upload-to-upload before the first window;
            // downloading and metadata discovery retain their normal outgoing connections.
            setBoolean(settings_pack.bool_types.seeding_outgoing_connections.swigValue(), false)
            // Completing a bounded window must not discard seeds needed by the next window.
            // This also suppresses upload-only updates that would make the remote seed disconnect.
            // Piece priorities, not peer retention, continue to control every payload grant.
            setBoolean(settings_pack.bool_types.close_redundant_connections.swigValue(), false)
            // Native pause fences disconnect peers. The default 60-second reconnect floor would
            // stall playback after a drain; keep native failcount backoff with a five-second floor.
            setInteger(settings_pack.int_types.min_reconnect_time.swigValue(), 5)
            setInteger(settings_pack.int_types.max_queued_disk_bytes.swigValue(), 4 * 1024 * 1024)
            setInteger(settings_pack.int_types.max_metadata_size.swigValue(), TorrentSource.MAX_METADATA_BYTES)
            // Partfile's four-byte-per-piece header stays below 4 MiB plus its fixed header.
            setInteger(settings_pack.int_types.max_piece_count.swigValue(), 1_048_576)
            // Queue/connection settings below are performance hints, NOT storage correctness bounds.
            setInteger(settings_pack.int_types.connections_limit.swigValue(), 32)
            setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), 64)
            setInteger(settings_pack.int_types.connections_slack.swigValue(), 0)
            setInteger(settings_pack.int_types.max_web_seed_connections.swigValue(), 4)
            setInteger(settings_pack.int_types.urlseed_pipeline_size.swigValue(), 1)
            setInteger(settings_pack.int_types.urlseed_max_request_bytes.swigValue(), 256 * 1024)
        }
        private fun productionSettings() = SettingsPack().apply {
            // App playback never needs NAT configuration changes or local service announcements.
            setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false)
            setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false)
            setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), false)
        }
    }
}
