package app.kleer.features

import app.kleer.browse.RankedSource
import app.kleer.browse.sourceTier
import app.kleer.browse.tooSmallFor
import app.kleer.core.StreamDescriptor
import app.kleer.playback.PlaybackSourceKind
import app.kleer.playback.classifyStream
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.Locale

/** Where one download stands, as the Library's Downloads list words it. */
internal enum class DownloadState { Queued, Downloading, Done, Failed }

/**
 * One film or episode kept on this phone. Downloads belong to the device, not to a profile. Only what the list needs
 * offline is kept: no link, no header, no token (the link is asked for again when a download is retried).
 * [systemId] is the system download's id while the transfer runs, -1 once it is finished and handed over.
 */
internal data class DownloadRecord(
    val key: String, val type: String, val metaId: String, val videoId: String,
    val title: String, val episodeLabel: String?, val poster: String?, val fileName: String,
    val systemId: Long, val state: DownloadState, val bytes: Long = 0, val totalBytes: Long = -1,
    val reason: String? = null, val attempts: Int = 0, val positionMs: Long = 0, val durationMs: Long = 0,
    val createdAt: Long = 0,
) {
    val percent: Int? get() = if (totalBytes > 0) ((bytes * 100) / totalBytes).toInt().coerceIn(0, 100) else null
    /** Ninety per cent in, or under three minutes left: the app's usual "finished". */
    val watched: Boolean get() = durationMs > 0 && (positionMs >= durationMs * 9 / 10 || durationMs - positionMs < 180_000)
    /** Where the next play starts: the place it was left, from half a minute in until it is watched; null: the start. */
    val resumeAt: Long? get() = positionMs.takeIf { it >= 30_000 && !watched }
    override fun toString() = "DownloadRecord([private])"

    companion object {
        fun keyOf(type: String, metaId: String, videoId: String) = if (type == "series") "$metaId/$videoId" else metaId
        /** A file name made of letters and digits only, so no addon text reaches the file system. */
        fun fileNameFor(key: String, extension: String?): String {
            // Distinct provider IDs can normalize to the same basename. Existing records retain their stored names.
            val safe = java.util.UUID.nameUUIDFromBytes(key.toByteArray()).toString()
            val ext = extension?.lowercase(Locale.ROOT)?.takeIf { it.matches(Regex("[a-z0-9]{2,4}")) } ?: "mkv"
            return "$safe.$ext"
        }
    }
}

/** What the system says about one transfer. [reason]: the system's code (an HTTP status, or one of its own codes). */
internal data class TransferStatus(val state: DownloadState, val bytes: Long, val totalBytes: Long, val reason: Int = 0)

/** A request to the system's download service: the link, the headers the player would send, where it goes. */
internal class TransferRequest(val url: String, val headers: Map<String, String>, val fileName: String,
    val title: String, val description: String?, val mobileData: Boolean) {
    override fun toString() = "TransferRequest([private])"
}

/** Android's DownloadManager, behind a small seam so tests run without it. */
internal interface Transfers {
    /** The system's id for the new transfer, or -1 when it was refused. */
    fun enqueue(request: TransferRequest): Long
    /** The transfers the system still knows, by id; an id it forgot is absent. */
    fun query(ids: Collection<Long>): Map<Long, TransferStatus>
    /** Stops and forgets a transfer; the system deletes the file it was writing. */
    fun remove(id: Long)
    /** Files in the downloads folder, by name. */
    fun files(): Set<String>
    fun deleteFile(name: String)
    /** Renames a finished file, so the system's clean-up never takes it (see [DownloadStore.handOver]). */
    fun renameFile(from: String, to: String): Boolean
    fun freeBytes(): Long
    /** The file on disk, for the player. */
    fun fileOf(name: String): java.io.File? = null
    /** Whether the phone has a connection now (a download or a retry needs one; watching a finished one doesn't). */
    fun online(): Boolean = true
}

/** Free space check: unknown sizes go ahead (the system stops with "not enough space" if it must). */
internal fun hasRoomFor(sizeBytes: Long?, freeBytes: Long, reserveBytes: Long = 200L * 1024 * 1024): Boolean =
    sizeBytes == null || sizeBytes <= 0 || sizeBytes + reserveBytes <= freeBytes

/**
 * Debrid links expire. A transfer that failed with an answer that means "this link is no longer good" is started once
 * more with a link asked for again; after that it stays failed and the viewer chooses Retry.
 */
internal fun shouldResolveAgain(reason: Int, attempts: Int): Boolean =
    attempts < 1 && reason in setOf(401, 403, 404, 410, 1002 /* unhandled HTTP code */, 1008 /* cannot resume */)

/** The words for a failed transfer. */
internal fun failureWords(reason: Int): String = when (reason) {
    1006 -> "Not enough space on the phone"
    1007 -> "Storage isn't available"
    1001, 1009 -> "The file could not be saved"
    1004, 1008 -> "The connection broke off"
    1005 -> "The source sent Kleer round in circles"
    401, 403, 404, 410 -> "The source's link expired"
    in 500..599 -> "The source's server had a problem"
    else -> "The download stopped"
}

/** Only these headers go to the system's download service: it follows redirects with every header it was given. */
private val forwardable = setOf("user-agent", "referer", "origin", "accept", "accept-language")

/**
 * The headers the player would send for [stream], or null when it needs one that might be a secret (the system's
 * service would carry it to whichever host a redirect names: the player keeps those with their origin; see SecureHttp).
 */
internal fun downloadHeaders(stream: StreamDescriptor): Map<String, String>? {
    val hints = stream.payload["behaviorHints"] as? JsonObject
    val request = ((hints?.get("proxyHeaders") as? JsonObject)?.get("request") as? JsonObject) ?: return emptyMap()
    val headers = request.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }.toMap()
    return if (headers.keys.all { it.lowercase(Locale.ROOT) in forwardable }) headers else null
}

/** The link a source downloads from: a plain HTTP(S) link, never a torrent. */
internal fun downloadUrl(stream: StreamDescriptor): String? {
    if (classifyStream(stream) != PlaybackSourceKind.DIRECT) return null
    val url = (stream.payload["url"] as? JsonPrimitive)?.contentOrNull ?: return null
    return url.takeIf { it.startsWith("https://", true) || it.startsWith("http://", true) }
}

/**
 * The source a download takes: the one Play would start ([app.kleer.browse.bestSource], same ranking) when it is a
 * direct link; otherwise the best direct link in the same order. Torrents, sources still to be downloaded by the debrid
 * service, and links that need a secret header are passed over. Null: "This source can't be downloaded".
 */
internal fun downloadableSource(ranked: List<RankedSource>, runtimeMs: Long?, compatible: (StreamDescriptor) -> Boolean): RankedSource? {
    val direct = ranked.filter { sourceTier(it.display) > 0 && downloadUrl(it.stream) != null && downloadHeaders(it.stream) != null }
    if (direct.isEmpty()) return null
    return app.kleer.browse.bestSource(direct, null, runtimeMs, compatible)
        ?.takeIf { !tooSmallFor(it.display.quality.sizeBytes, runtimeMs) || direct.size == 1 } ?: direct.first()
}

/**
 * The downloads kept on this device, newest first, saved as one JSON string through [read]/[write]
 * (an [app.kleer.settings.AppSettings] string). Memory only on the main thread; [reconcile] and [refresh] take what the
 * system reports, so they can be called from any thread with their answers in hand.
 */
internal class DownloadStore(private val read: () -> String?, private val write: (String?) -> Unit) {
    private val lock = Any()
    /** One [refresh] or [reconcile] at a time (app start and the Downloads page may ask together), apart from [lock] so reads never wait for the system. */
    private val refreshing = Any()
    private var cache: List<DownloadRecord>? = null

    fun all(): List<DownloadRecord> = synchronized(lock) { cache ?: decode(read()).also { cache = it } }
    fun get(key: String) = all().firstOrNull { it.key == key }
    fun usedBytes(): Long = all().sumOf { if (it.state == DownloadState.Done) it.totalBytes.coerceAtLeast(it.bytes) else it.bytes }

    private val pending = mutableMapOf<String, Any>()
    fun reserve(key: String, retry: Boolean, expired: Boolean): Any? = synchronized(lock) {
        val existing = get(key)
        if (key in pending || when {
            expired -> existing?.state != DownloadState.Queued || existing.systemId >= 0
            retry -> existing?.state != DownloadState.Failed
            else -> existing != null
        }) null else Any().also { pending[key] = it }
    }
    fun owns(key: String, token: Any) = synchronized(lock) { pending[key] === token }
    fun release(key: String, token: Any) = synchronized(lock) { pending.remove(key, token) }
    fun publish(record: DownloadRecord, token: Any): Boolean = synchronized(lock) {
        if (!pending.remove(record.key, token)) return false
        put(record)
        true
    }

    fun put(record: DownloadRecord) = edit { list -> listOf(record) + list.filterNot { it.key == record.key } }
    fun update(key: String, change: (DownloadRecord) -> DownloadRecord) = edit { list -> list.map { if (it.key == key) change(it) else it } }
    fun remove(key: String) = synchronized(lock) {
        pending.remove(key)
        edit { list -> list.filterNot { it.key == key } }
    }
    fun clear() = synchronized(lock) { pending.clear(); edit { emptyList() } }
    fun position(key: String, positionMs: Long, durationMs: Long) = update(key) { it.copy(positionMs = positionMs.coerceAtLeast(0), durationMs = durationMs.coerceAtLeast(0)) }

    /** Takes the system's answers for the transfers still running. A finished one is renamed and handed over. */
    fun refresh(transfers: Transfers, onExpired: (DownloadRecord) -> Unit = {}) = synchronized(refreshing) {
        val running = all().filter { it.systemId >= 0 && it.state != DownloadState.Done }
        if (running.isEmpty()) return@synchronized
        val answers = transfers.query(running.map { it.systemId })
        running.forEach { record ->
            val status = answers[record.systemId]
            when {
                status == null -> update(record.key) { it.copy(state = DownloadState.Failed, systemId = -1, reason = "The download was cancelled") }
                status.state == DownloadState.Done -> handOver(record, status, transfers)
                status.state == DownloadState.Failed && shouldResolveAgain(status.reason, record.attempts) -> {
                    transfers.remove(record.systemId)
                    update(record.key) { it.copy(state = DownloadState.Queued, systemId = -1, attempts = it.attempts + 1, bytes = 0) }
                    onExpired(get(record.key) ?: record)
                }
                status.state == DownloadState.Failed -> {
                    transfers.remove(record.systemId)
                    update(record.key) { it.copy(state = DownloadState.Failed, systemId = -1, reason = failureWords(status.reason), bytes = 0) }
                }
                else -> update(record.key) { it.copy(state = status.state, bytes = status.bytes, totalBytes = status.totalBytes) }
            }
        }
    }

    /**
     * The system's download service deletes files of downloads it no longer shows after about a week unused
     * (DownloadManager.Request docs). A finished file is renamed first, then the system's record is dropped, so the
     * file is Kleer's alone.
     */
    private fun handOver(record: DownloadRecord, status: TransferStatus, transfers: Transfers) {
        val final = "kept-" + record.fileName
        val moved = transfers.renameFile(record.fileName, final)
        transfers.remove(record.systemId)
        update(record.key) { it.copy(state = if (moved) DownloadState.Done else DownloadState.Failed,
            reason = if (moved) null else "The file could not be saved", fileName = if (moved) final else it.fileName,
            systemId = -1, bytes = status.totalBytes.coerceAtLeast(status.bytes), totalBytes = status.totalBytes.coerceAtLeast(status.bytes)) }
    }

    /**
     * At start: a finished download whose file is gone is dropped; a file no download owns is deleted; a transfer the
     * system forgot is marked failed (Retry starts it again).
     */
    fun reconcile(transfers: Transfers) = synchronized(refreshing) {
        val files = transfers.files()
        all().filter { it.state == DownloadState.Done && it.fileName !in files }.forEach { remove(it.key) }
        refresh(transfers)
        // Its link expired and the app closed before a fresh one reached the system: tap to try again.
        all().filter { it.state == DownloadState.Queued && it.systemId < 0 }.forEach { settleRestart(it.key, failureWords(0)) }
        val owned = all().mapTo(HashSet()) { it.fileName }
        val ownedRunning = all().filter { it.systemId >= 0 }.mapTo(HashSet()) { it.fileName }
        files.filter { it !in owned && it !in ownedRunning }.forEach(transfers::deleteFile)
    }

    /**
     * After an expired link was asked for again ([refresh]'s `onExpired`): when the fresh one never reached the system
     * (no connection, no room, no source), the download fails with [words] rather than waiting forever.
     */
    fun settleRestart(key: String, words: String) =
        update(key) { if (it.state == DownloadState.Queued && it.systemId < 0) it.copy(state = DownloadState.Failed, reason = words, bytes = 0) else it }

    private fun edit(change: (List<DownloadRecord>) -> List<DownloadRecord>) = synchronized(lock) {
        val next = change(all())
        cache = next
        write(if (next.isEmpty()) null else encode(next))
    }

    companion object {
        fun encode(list: List<DownloadRecord>): String = buildJsonArray {
            list.forEach { r -> add(buildJsonObject {
                put("key", r.key); put("type", r.type); put("meta", r.metaId); put("video", r.videoId)
                put("title", r.title); r.episodeLabel?.let { put("episode", it) }; r.poster?.let { put("poster", it) }
                put("file", r.fileName); put("sys", r.systemId); put("state", r.state.name); put("bytes", r.bytes)
                put("total", r.totalBytes); r.reason?.let { put("reason", it) }; put("attempts", r.attempts)
                put("pos", r.positionMs); put("dur", r.durationMs); put("at", r.createdAt)
            }) }
        }.toString()

        fun decode(text: String?): List<DownloadRecord> {
            text ?: return emptyList()
            val array = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(text) as? JsonArray }.getOrNull() ?: return emptyList()
            return array.mapNotNull { element ->
                val o = element as? JsonObject ?: return@mapNotNull null
                fun s(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull
                fun l(k: String) = (o[k] as? JsonPrimitive)?.longOrNull
                runCatching {
                    DownloadRecord(s("key")!!, s("type")!!, s("meta")!!, s("video")!!, s("title")!!, s("episode"), s("poster"),
                        s("file")!!, l("sys") ?: -1, DownloadState.valueOf(s("state")!!), l("bytes") ?: 0, l("total") ?: -1,
                        s("reason"), (l("attempts") ?: 0).toInt(), l("pos") ?: 0, l("dur") ?: 0, l("at") ?: 0)
                }.getOrNull()
            }
        }
    }
}

/** "1.4 GB", "820 MB". */
internal fun sizeWords(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> String.format(Locale.US, "%.1f GB", bytes / 1e9)
    bytes >= 1_000_000 -> "${bytes / 1_000_000} MB"
    bytes > 0 -> "${(bytes / 1000).coerceAtLeast(1)} KB"
    else -> "0 MB"
}

/** "12:34", "1:02:03". */
internal fun clockWords(ms: Long): String { val s = ms / 1000
    return if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) else String.format(Locale.US, "%d:%02d", s / 60, s % 60) }

/** The line under a download's name. */
internal fun downloadStatusWords(record: DownloadRecord): String = when (record.state) {
    DownloadState.Queued -> "Waiting to download"
    DownloadState.Downloading -> listOfNotNull("Downloading", record.percent?.let { "$it%" },
        record.totalBytes.takeIf { it > 0 }?.let(::sizeWords)).joinToString(" · ")
    DownloadState.Done -> listOfNotNull("Ready offline", record.totalBytes.takeIf { it > 0 }?.let(::sizeWords),
        "Watched".takeIf { record.watched }, record.resumeAt?.let { "Resumes at " + clockWords(it) }).joinToString(" · ")
    DownloadState.Failed -> "Failed · " + (record.reason ?: "The download stopped") + " · Tap to try again"
}
