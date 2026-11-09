package app.kleer.playback.torrent

import java.io.File
import java.net.URLEncoder
import kotlinx.coroutines.*
import org.libtorrent4j.*
import org.libtorrent4j.alerts.*
import org.libtorrent4j.swig.bdecode_node
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.peer_info
import org.libtorrent4j.swig.session_params
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.torrent_info
import org.libtorrent4j.swig.alert as SwigAlert

/** Pinned 2.1.0-39 adapter. No alert or borrowed SWIG member crosses an alert callback. */
internal class LibtorrentBackend(
    private val settings: () -> SettingsPack = ::productionSettings,
    private val configure: (AddTorrentParams) -> Unit = {},
    private val stalledAfterMs: Long = 15_000,
    private val manager: SessionManager = SessionManager(),
    // Production wiring (TorrentSessionCoordinator.shared): a warm DHT, and metadata/peers of recent torrents.
    private val dhtState: DhtStateStore? = null,
    private val hints: SwarmHintCache<TorrentInfo>? = null,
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
    private var priorities = emptySet<Int>() // Granted TOP_PRIORITY with a deadline.
    private var lowPriorities = emptySet<Int>() // Granted Priority.LOW for background reads.
    // Granted Priority.LOW as read-ahead and not yet verified; disjoint from the two sets above.
    private var aheadPriorities = emptySet<Int>()
    private var ranges = emptyMap<Long, IntRange>()
    private var backgroundWanted = emptySet<Int>()
    private var readAhead: IntRange? = null
    private val reads = ReadDispatcher(::monotonicMs)
    // Requests, verified pieces and finished reads wake the poll; the 250 ms tick remains the fallback.
    private val poller = WakeablePoller(250, ::monotonicMs)
    private var storageOk = false // Poll coroutine only: result of the last periodic storage check.
    private var lastProgress = System.nanoTime()
    private var lastProgressReport = 0L
    private var lastDownloaded = 0L
    private lateinit var directory: File
    private val reopen = ReopenThrottle(::monotonicMs)
    private var hintKey: String? = null // InfoHash/Magnet sources with [hints]: the info-hash hints are kept under.
    private var metadataFromHints = false
    private var plainParams: AddTorrentParams? = null // The source without hints, for retryWithoutHints.
    private var lastPeerHint = System.nanoTime()

    override fun start(source: TorrentSource, directory: File, events: TorrentBackend.Events) {
        this.events = events
        this.directory = directory
        try {
            val params = sourceParams(source, directory)
            if (source !is TorrentSource.LocalTorrent && hints != null && applyHints(hints, params, directory)) {
                plainParams = sourceParams(source, directory).also(::finishParams)
            }
            hash = params.torrentInfo?.infoHash() ?: params.infoHashes.best
            finishParams(params)
            manager.addListener(object : AlertListener {
                override fun types(): IntArray? = null
                override fun alert(alert: Alert<*>) {
                    // Only primitive flags, ticket ids and synchronously copied byte arrays escape here.
                    try {
                        when (alert) {
                            is AddTorrentAlert -> {
                                if (!alert.error().isError) { synchronized(monitor) { if (!stopped) added = true }; poller.wake() }
                                else if (!retryWithoutHints()) events.failure(TorrentSessionFailure.INVALID_SOURCE)
                            }
                            is ReadPieceAlert -> readAlert(alert)
                            // A verified piece a reader waits for is read now, not at the next tick.
                            is PieceFinishedAlert -> {
                                val index = alert.pieceIndex()
                                synchronized(monitor) { if (!stopped && reads.isQueued(index)) poller.wake() }
                            }
                            is MetadataReceivedAlert -> poller.wake()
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
            manager.start(sessionParams())
            quietAlerts()
            manager.swig().async_add_torrent(params.swig())
            scope.launch {
                poller.run { periodic ->
                    try { poll(periodic) } catch (_: Exception) { events.failure(TorrentSessionFailure.NATIVE) }
                }
            }
        } catch (e: TorrentSessionException) { throw e }
        catch (_: Exception) { invalidSource() }
    }

    private fun sourceParams(source: TorrentSource, directory: File): AddTorrentParams = when (source) {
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

    private fun finishParams(params: AddTorrentParams) {
        params.setSavePath(directory.absolutePath)
        params.setStorageMode(StorageMode.STORAGE_MODE_SPARSE)
        params.setFlags(params.flags.and_(TorrentFlags.PAUSED.or_(TorrentFlags.AUTO_MANAGED).inv())
            .or_(TorrentFlags.DEFAULT_DONT_DOWNLOAD))
        configure(params)
    }

    /** Settings always come from [settings]; a saved file contributes the DHT node id and nodes only. */
    private fun sessionParams(): SessionParams {
        val params = SessionParams(boundedSettings(settings()))
        dhtState?.load()?.let { saved -> try { restoreDht(params, saved) } catch (_: Exception) { } }
        return params
    }

    // Explicit deletes keep each owner reachable while a pointer borrowed from it is in use.
    private fun restoreDht(params: SessionParams, saved: ByteArray) {
        val buffer = Vectors.bytes2byte_vector(saved)
        val node = bdecode_node()
        val error = error_code()
        try {
            // A torn or corrupt file fails here, and the DHT bootstraps from its router nodes as before.
            if (bdecode_node.bdecode(buffer, node, error) != 0) return
            val loaded = session_params.read_session_params(node, SessionHandle.SAVE_DHT_STATE)
            try { params.swig().setDht_state(loaded.getDht_state()) } finally { loaded.delete() }
        } finally { node.delete(); buffer.delete(); error.delete() }
    }

    /**
     * Reopening a recent torrent: its verified metadata (no metadata round with peers) and the peers that
     * served it. Keyed by this source's info-hash; any miss or bad entry means the usual discovery.
     * Returns whether cached metadata went into [params].
     */
    private fun applyHints(cache: SwarmHintCache<TorrentInfo>, params: AddTorrentParams, directory: File): Boolean {
        val key = params.infoHashes.best.toHex()
        hintKey = key
        cache.metadata(key)?.let { info ->
            try {
                // Only an exact info-hash match: libtorrent would refuse a mismatch, and another torrent's
                // metadata must never be used. (A hybrid v1/v2 opened by its v1 hash is never cached at all.)
                if (info.infoHash().toHex() != key) invalidSource()
                validatePaths(info, directory)
                val ignored = Array(info.numFiles()) { Priority.IGNORE }
                params.setTorrentInfo(info) // Copied natively: the cached object stays independent.
                metadataFromHints = true
                params.filePriorities(ignored) // default_dont_download also covers a failure here.
            } catch (_: Exception) { if (!metadataFromHints) cache.remove(key) }
        }
        try {
            val known = cache.peers(key).mapNotNull { runCatching { TcpEndpoint(it.host, it.port) }.getOrNull() }
            if (known.isNotEmpty()) params.peers(params.peers() + known)
        } catch (_: Exception) { }
        return metadataFromHints
    }

    /**
     * libtorrent refused the add with cached metadata (not expected: the info-hash was checked). Forget this
     * torrent's hints and add the plain source once, so neither this open nor a retry fails because of them.
     */
    private fun retryWithoutHints(): Boolean {
        val plain = synchronized(monitor) {
            if (stopped) return false
            plainParams.also { plainParams = null; metadataFromHints = false }
        } ?: return false
        hintKey?.let { hints?.remove(it) }
        manager.swig()?.async_add_torrent(plain.swig()) ?: return false
        return true
    }

    /** SessionManager.start forces alert_mask to every non-log category; applySettings afterwards does not. */
    private fun quietAlerts() {
        val key = settings_pack.int_types.alert_mask.swigValue()
        // Two alerts per 16 KiB block (plus upload/request traffic) that nothing consumes, each cast and
        // dispatched on the alert thread, and each a chance to overflow the queue and drop a ReadPieceAlert.
        // Every category we consume (status, storage, error, piece progress) stays, as do peer/connect.
        val quiet = SwigAlert.block_progress_notification.or_(SwigAlert.upload_notification)
            .or_(SwigAlert.incoming_request_notification).to_int()
        // An optimisation only: failing to apply it must not fail the source.
        try { manager.settings()?.let { manager.applySettings(SettingsPack().setInteger(key, it.getInteger(key) and quiet.inv())) } }
        catch (_: Exception) { }
    }

    private fun poll(periodic: Boolean) {
        // Only on the tick: reading verified pieces writes nothing, and metadata selection checks space itself.
        if (periodic) storageOk = events.checkStorage()
        if (!storageOk) return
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
            if (reopen.due()) reconnect(current)
            // status() is a synchronous native round trip: once per tick, and on wakes until metadata.
            val status = if (periodic || !metadataSent) current.status() else null
            if (status != null) {
                if (status.errorCode().isError) nativeError = true
                if (!metadataSent && status.hasMetadata()) {
                    val info = current.torrentFile() ?: return
                    validatePaths(info, directory)
                    val files = info.files()
                    metadata = TorrentLayout(info.pieceLength(), info.totalSize(), (0 until files.numFiles()).map {
                        TorrentFile(it, files.filePath(it), files.fileOffset(it), files.fileSize(it))
                    }).also { it.validate() }
                    // Native default_dont_download remains set; do not grant a single piece until select+prioritize.
                    val canonical = info.infoHash().toHex()
                    canonicalInfoHash = canonical
                    metadataSent = true
                    rememberMetadata(info, canonical)
                    capturePeers(current) // The peers that just served metadata.
                }
            }
            if (!paused && !drainPending && !nativePaused && selection != null) {
                // One native read buffer, including cancelled-flight tombstones. havePiece guards every
                // issue: read_piece on a missing piece fails the torrent.
                reads.overdue(current::havePiece)?.let(current::readPiece)
                reads.next(current::havePiece)?.let(current::readPiece)
            }
            if (!periodic || status == null) return@synchronized
            // Refund verified pieces right after this poll's successful storage check (see TorrentWriteBudget).
            val budget = writeBudget
            if (budget != null && selection != null && !drainPending && !nativePaused) {
                val have = current.status(TorrentHandle.QUERY_PIECES).pieces()
                val count = have.size()
                val verified = { piece: Int -> piece in 0 until count && have.getBit(piece) }
                budget.releaseVerified(verified)
                // Refunded credit may now cover background pieces that were deferred.
                if (!paused && (backgroundWanted - priorities - lowPriorities).isNotEmpty()) applyPriorities(refreshUrgent = false)
                if (!paused) pollReadAhead(current, budget, verified)
            }
            val now = System.nanoTime()
            if (now - lastPeerHint >= PEER_HINT_INTERVAL_NS) { lastPeerHint = now; capturePeers(current) }
            if (now - lastProgressReport >= 1_000_000_000L) {
                lastProgressReport = now
                progress = Triple(status.numPeers(), status.numSeeds(), status.downloadPayloadRate().toLong().coerceAtLeast(0))
            }
            val downloaded = status.totalPayloadDownload()
            if (downloaded != lastDownloaded) { lastProgress = System.nanoTime(); lastDownloaded = downloaded }
            val waiting = !metadataSent || reads.waiting
            stalled = waiting && (System.nanoTime() - lastProgress) / 1_000_000 >= stalledAfterMs
        }
        if (nativeError) events.failure(TorrentSessionFailure.NATIVE)
        progress?.let { (peers, seeds, rate) -> events.progress(peers, seeds, rate) }
        metadata?.let { events.metadata(it, checkNotNull(canonicalInfoHash)) }
        stalled?.let(events::stalled)
    }

    /**
     * After a default-network or address change: listen, DHT and uTP sockets bound to the old address are
     * reopened (libtorrent's netlink notifier is unavailable to apps on Android 11+), and peers lost while
     * offline are looked for now, not at the next tracker (often 30 min) or DHT (15 min) interval. Every
     * call here is an asynchronous post. Best-effort, and lastProgress stays untouched: the stall label
     * stays honest.
     */
    private fun reconnect(current: TorrentHandle) {
        try {
            manager.reopenNetworkSockets()
            // A paused or fenced torrent announces natively when it resumes.
            if (!paused && !drainPending && !nativePaused) {
                current.forceReannounce(0, -1, TorrentHandle.IGNORE_MIN_INTERVAL)
                current.forceDHTAnnounce()
            }
        } catch (_: Exception) { }
    }

    /** Under monitor, before the session can stop: [info] is borrowed, so the cache gets an owned deep copy. */
    private fun rememberMetadata(info: TorrentInfo, canonical: String) {
        val cache = hints ?: return
        // Only metadata a reopen of this same source can use; one from the cache is already there.
        if (canonical != hintKey || metadataFromHints) return
        // Piece hashes and file entries dominate a torrent_info's native memory.
        if (info.numPieces() > MAX_HINT_PIECES || info.numFiles() > MAX_HINT_FILES) return
        try { cache.putMetadata(canonical, TorrentInfo(torrent_info(info.swig()))) } catch (_: Exception) { }
    }

    /** Established peers, those sending payload first. Empty while paused or offline: earlier ones are kept. */
    private fun capturePeers(current: TorrentHandle) {
        val key = hintKey ?: return
        val cache = hints ?: return
        if (paused || drainPending || nativePaused) return
        try {
            val halfOpen = peer_info.connecting.or_(peer_info.handshake).to_int()
            val peers = current.peerInfo().filter { (it.flags() and halfOpen) == 0 }
                .sortedByDescending { if (it.downSpeed() > 0) 2 else if (it.totalDownload() > 0) 1 else 0 }
                .mapNotNull { parseEndpoint(it.ip()) }
            cache.putPeers(key, peers)
        } catch (_: Exception) { }
    }

    private fun readAlert(alert: ReadPieceAlert) {
        var delivery: Triple<Long, Int, ByteArray>? = null
        var failure = false
        synchronized(monitor) {
            if (stopped) return
            val index = alert.piece()
            // Null for a stray duplicate or a tombstone: either way nothing is delivered.
            val ticket = reads.complete(index)
            val layout = selection?.layout
            if (ticket != null && layout != null) {
                val expected = minOf(layout.pieceLength.toLong(), layout.totalSize - index.toLong() * layout.pieceLength)
                if (alert.error().isError || expected <= 0 || expected > MAX_PIECE_BYTES || alert.size().toLong() != expected || alert.bufferPtr() == 0L) {
                    failure = true
                } else {
                    // Never dispatch an alert, buffer pointer or borrowed handle to a coroutine/executor.
                    delivery = Triple(ticket, index, NativePieceCopy.copy(alert.bufferPtr(), alert.size()))
                }
            }
        }
        poller.wake() // The read slot may be free: issue the next queued read now.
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
    override fun prioritizeBackground(pieces: Set<Int>) = synchronized(monitor) {
        if (stopped) return@synchronized
        backgroundWanted = pieces.toSet()
        applyPriorities(refreshUrgent = false)
    }
    /** Records the range and drops grants outside it at once (a seek); growth is the poll's, from spare capacity. */
    override fun readAhead(range: IntRange?) = synchronized(monitor) {
        if (stopped) return@synchronized
        readAhead = range
        val current = handle ?: return@synchronized
        val dropped = aheadPriorities.filterTo(HashSet()) { range == null || it !in range }
        // Removal never refunds credit: requests already sent may still be written (see TorrentWriteBudget).
        // Untracked only once ignored: a refused call is repeated by the session's next window move.
        for (piece in dropped) { current.resetPieceDeadline(piece); current.piecePriority(piece, Priority.IGNORE) }
        aheadPriorities = aheadPriorities - dropped
    }
    /**
     * [refreshUrgent] false (background changes) re-sends nothing for granted window pieces, never resumes
     * a native pause and never starts a fence: background reads must not disturb playback.
     */
    private fun applyPriorities(refreshUrgent: Boolean = true) {
        val current = handle ?: return
        if (selection == null) return
        val wanted = ranges.values.flatMap { it.toList() }.toSet()
        val keptAhead = readAhead?.let { ahead -> aheadPriorities.filterTo(HashSet()) { it in ahead } } ?: emptySet()
        for (piece in priorities + lowPriorities + aheadPriorities - wanted - backgroundWanted - keptAhead) {
            current.resetPieceDeadline(piece); current.piecePriority(piece, Priority.IGNORE)
        }
        priorities = priorities intersect wanted
        lowPriorities = lowPriorities intersect backgroundWanted
        aheadPriorities = keptAhead
        if (paused || drainPending || (!refreshUrgent && nativePaused)) return
        val plan = planPriorities(ranges.values, backgroundWanted, writeBudget)
        if (plan.drain) { if (refreshUrgent) beginDrain(); return }
        for ((piece, deadline) in plan.urgent) {
            if (!refreshUrgent && piece in priorities) continue
            current.piecePriority(piece, Priority.TOP_PRIORITY)
            current.setPieceDeadline(piece, deadline)
        }
        for (piece in lowPriorities - plan.low - plan.urgent.keys) { current.resetPieceDeadline(piece); current.piecePriority(piece, Priority.IGNORE) }
        // A former window piece loses its deadline; libtorrent still downloads it, after window pieces.
        // A read-ahead piece a background read now wants is already LOW without a deadline.
        for (piece in plan.low - lowPriorities - aheadPriorities) { current.resetPieceDeadline(piece); current.piecePriority(piece, Priority.LOW) }
        priorities = plan.urgent.keys.toSet()
        lowPriorities = plan.low
        // A read-ahead piece entering a window is urgent now (it was reserved when granted).
        aheadPriorities = aheadPriorities - priorities - lowPriorities
        if (nativePaused) { current.resume(); nativePaused = false }
    }

    /**
     * On the tick, after the refund. While a playback read waits for a missing piece the swarm is behind the
     * reader: unverified read-ahead loses its grant (keeping its credit and downloaded blocks), so every peer
     * and the downlink serve the windows; it is granted again once they are verified. Otherwise read-ahead grows
     * from spare capacity only (planReadAhead).
     */
    private fun pollReadAhead(current: TorrentHandle, budget: TorrentWriteBudget, verified: (Int) -> Boolean) {
        // A verified piece downloads nothing more; it needs no bookkeeping or revocation.
        aheadPriorities = aheadPriorities.filterNotTo(HashSet(), verified)
        if (reads.starved(verified)) {
            for (piece in aheadPriorities) { current.resetPieceDeadline(piece); current.piecePriority(piece, Priority.IGNORE) }
            aheadPriorities = emptySet()
            return
        }
        val deferred = (backgroundWanted - priorities - lowPriorities).isNotEmpty()
        val granted = planReadAhead(readAhead, ranges.values, priorities + lowPriorities + aheadPriorities, deferred, budget, verified)
        // Reserved by planReadAhead before any priority is raised, and tracked first so a throw cannot orphan one.
        aheadPriorities = aheadPriorities + granted
        for (piece in granted) { current.resetPieceDeadline(piece); current.piecePriority(piece, Priority.LOW) }
    }

    private fun beginDrain() {
        val current = handle ?: return
        if (drainPending || nativePaused) return
        drainPending = true
        writeBudget?.beginDrain()
        for (piece in priorities + lowPriorities + aheadPriorities) { current.resetPieceDeadline(piece); current.piecePriority(piece, Priority.IGNORE) }
        priorities = emptySet()
        lowPriorities = emptySet()
        aheadPriorities = emptySet()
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
        poller.wake() // Reads held behind the fence can be issued now.
    }

    override fun request(ticket: Long, index: Int) = synchronized(monitor) {
        if (stopped) return@synchronized
        reads.enqueue(ticket, index)
        lastProgress = System.nanoTime()
        poller.wake() // A piece already on disk is read now, not at the next tick.
    }
    // No lastProgress reset: a background request must not hide a playback stall.
    override fun requestBackground(ticket: Long, index: Int) = synchronized(monitor) {
        if (stopped) return@synchronized
        reads.enqueue(ticket, index, background = true)
        poller.wake()
    }
    // A cancelled flight stays a tombstone until its callback arrives, so an old alert cannot fill a new read.
    override fun cancelRequest(ticket: Long) = synchronized(monitor) { reads.cancel(ticket) }
    // No monitor and no native call on the caller's (main) thread: the poll reopens, throttled.
    override fun networkChanged() { reopen.request(); poller.wake() }
    override fun pause() = synchronized(monitor) { paused = true; if (!stopped) beginDrain(); Unit }
    override fun resume() = synchronized(monitor) {
        if (!stopped) {
            paused = false
            if (!drainPending) {
                if (selection == null) { handle?.resume(); nativePaused = false }
                else applyPriorities()
            }
            lastProgress = System.nanoTime()
            poller.wake()
        }
        Unit
    }
    override fun stop() {
        synchronized(monitor) { stopped = true; paused = true; handle?.pause(); reads.clear() }
        scope.cancel()
        // Do NOT hold monitor: stop joins the listener thread. Successful return is storage release.
        val retry = synchronized(monitor) {
            if (releaseConfirmed) return
            // stop() clears its Java session field before invoking the native destructor. A prior
            // throw after that point must not turn a retry's no-op return into a false release ack.
            if (releaseUncertain && !manager.isRunning) throw TorrentSessionException(TorrentSessionFailure.RELEASE)
            releaseUncertain
        }
        if (!retry) saveDhtState()
        try { manager.stop() }
        catch (error: Throwable) { synchronized(monitor) { releaseUncertain = true }; throw error }
        synchronized(monitor) { releaseConfirmed = true; handle = null; hash = null }
    }

    /**
     * Off the monitor and before the destructor, on the closing IO thread. Only a table with real nodes
     * is kept, so an offline or very short session never replaces a good one.
     */
    private fun saveDhtState() {
        val store = dhtState ?: return
        try {
            val session = manager.swig() ?: return
            if (!session.is_dht_running()) return
            val state = session.session_state(SessionHandle.SAVE_DHT_STATE)
            try {
                val dht = state.getDht_state()
                if (dht.getNodes().size + dht.getNodes6().size < MIN_SAVED_DHT_NODES) return
                val buffer = session_params.write_session_params_buf(state, SessionHandle.SAVE_DHT_STATE)
                try { if (buffer.size in 1..store.maxBytes) store.save(Vectors.byte_vector2bytes(buffer)) }
                finally { buffer.delete() }
            } finally { state.delete() }
        } catch (_: Throwable) { } // Optional: nothing here may turn into a failed release.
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
    private fun monotonicMs() = System.nanoTime() / 1_000_000

    companion object {
        private const val ENOSPC = 28
        private const val MIN_SAVED_DHT_NODES = 8
        private const val PEER_HINT_INTERVAL_NS = 10_000_000_000L
        // About 2.5 MiB of v1 piece hashes; a 200 GB season pack in 4 MiB pieces has 51,200.
        private const val MAX_HINT_PIECES = 131_072
        private const val MAX_HINT_FILES = 10_000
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
            // Magnets put every tr= in its own tier, and by default only the first working tier is
            // announced: one dead tracker first in an addon's list serialises peer discovery behind its
            // timeout. Announce to every tracker in every tier at once.
            setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true)
            setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true)
            // Zero suppresses 'stopped' announces. Kleer never seeds, and the session destructor would
            // otherwise wait on dead trackers before the next episode, retry or source switch can start.
            setInteger(settings_pack.int_types.stop_tracker_timeout.swigValue(), 0)
            // Headroom against dropped alerts; a dropped ReadPieceAlert waits for ReadDispatcher's reissue.
            setInteger(settings_pack.int_types.alert_queue_size.swigValue(), 10_000)
        }
        private fun productionSettings() = SettingsPack().apply {
            // App playback never needs NAT configuration changes or local service announcements.
            setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false)
            setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false)
            setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), false)
        }
    }
}
