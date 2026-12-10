package app.kleer.playback

import app.kleer.playback.torrent.TorrentFile
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal const val OPEN_SUBTITLES_CHUNK = 65_536

/**
 * Tag for a request Kleer makes in the background on the player's client. The player's resolved-link cache
 * (ResolvedUrlCache in SecureHttp.kt) gives it the cached link when there is one, and never clears, replaces or
 * re-resolves that link because of such a request. Declared here because the desktop build leaves SecureHttp.kt out.
 */
internal object BackgroundRead

/**
 * The OpenSubtitles hash subtitle addons match files by, with the file size. [filename] is the file's
 * own name when known. Never logged: it identifies what is playing.
 */
class VideoIdentity(val hash: String, val size: Long, val filename: String?) {
    override fun toString() = "VideoIdentity([private])"
}

/**
 * File size plus every little-endian 64-bit word of the first and last 64 KiB, modulo 2^64, as 16 lower-case
 * hex digits. Null for files under 128 KiB (the reference implementation's minimum) or wrong chunk sizes.
 */
internal fun openSubtitlesHash(size: Long, head: ByteArray, tail: ByteArray): String? {
    if (size < 2L * OPEN_SUBTITLES_CHUNK || head.size != OPEN_SUBTITLES_CHUNK || tail.size != OPEN_SUBTITLES_CHUNK) return null
    var hash = size
    for (chunk in arrayOf(head, tail)) {
        val words = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN).asLongBuffer()
        while (words.hasRemaining()) hash += words.get() // Long arithmetic wraps: modulo 2^64.
    }
    return java.lang.Long.toHexString(hash).padStart(16, '0')
}

internal data class ContentRange(val first: Long, val last: Long, val total: Long?)

/** "bytes 0-65535/1234567", or with an unknown total ("/" then an asterisk); null for anything else. */
internal fun parseContentRange(header: String?): ContentRange? {
    val match = Regex("bytes ([0-9]{1,18})-([0-9]{1,18})/([0-9]{1,18}|\\*)").matchEntire(header?.trim() ?: return null) ?: return null
    val first = match.groupValues[1].toLong()
    val last = match.groupValues[2].toLong()
    val total = match.groupValues[3].toLongOrNull()
    if (last < first || total != null && last >= total) return null
    return ContentRange(first, last, total)
}

private class RangeChunk(val bytes: ByteArray, val total: Long?, val name: String?)

/**
 * Two 64 KiB Range requests on the player's own client: its headers, redirect rules and resolved-link cache,
 * so a resolver URL goes straight to the CDN link Media3 already uses. A server that ignores Range gets its
 * response closed unread (never a full download) and no second request. Any failure is null; cancellation
 * aborts the transfer and propagates.
 */
internal suspend fun httpVideoIdentity(client: OkHttpClient, url: String, sizeHint: Long?, filename: String?,
    timeoutMs: Long = 20_000): VideoIdentity? {
    currentCoroutineContext().ensureActive()
    val bounded = client.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
    return try {
        val head = rangeChunk(bounded, url, 0) ?: return null
        // The hash must use the real size: the server's total wins over the addon's hint.
        val size = head.total ?: sizeHint ?: return null
        if (size < 2L * OPEN_SUBTITLES_CHUNK) return null
        val tail = rangeChunk(bounded, url, size - OPEN_SUBTITLES_CHUNK) ?: return null
        if (tail.total != null && tail.total != size) return null
        openSubtitlesHash(size, head.bytes, tail.bytes)?.let { VideoIdentity(it, size, filename ?: head.name) }
    } catch (_: IOException) {
        currentCoroutineContext().ensureActive()
        null
    }
}

/** Like Media3's OkHttpDataSource: an explicit Range and Accept-Encoding: identity (addons cannot set either). */
private suspend fun rangeChunk(client: OkHttpClient, url: String, start: Long): RangeChunk? {
    val request = Request.Builder().url(url).get().header("Range", "bytes=$start-${start + OPEN_SUBTITLES_CHUNK - 1}")
        .header("Accept-Encoding", "identity").tag(BackgroundRead::class.java, BackgroundRead).build()
    return client.newCall(request).readResponse { call, response ->
        val type = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        val encoding = response.header("Content-Encoding")?.trim()?.lowercase(Locale.ROOT)
        val range = parseContentRange(response.header("Content-Range"))
        // 200 means the whole file follows: cancel instead of draining it.
        if (response.code != 206 || encoding != null && encoding != "identity" || type in notMedia || range == null ||
            range.first != start || range.last < start + OPEN_SUBTITLES_CHUNK - 1) { call.cancel(); return@readResponse null }
        val body = response.body ?: return@readResponse null
        val bytes = body.source().readByteArray(OPEN_SUBTITLES_CHUNK.toLong()) // EOFException when short.
        if (body.contentLength() != OPEN_SUBTITLES_CHUNK.toLong()) call.cancel() // More than asked: do not drain it.
        RangeChunk(bytes, range.total, response.request.url.pathSegments.lastOrNull()?.takeIf(::isVideoFileName))
    }
}

private val notMedia = setOf("text/html", "application/json", "application/xhtml+xml")
private val videoNameExtensions = setOf("mkv", "mp4", "m4v", "avi", "mov", "webm", "ts", "m2ts", "wmv", "mpg", "mpeg", "flv")
private fun isVideoFileName(name: String) = name.length in 5..255 && name.none { it.isISOControl() } &&
    name.substringAfterLast('.', "").lowercase(Locale.ROOT) in videoNameExtensions

/**
 * Runs [block] on OkHttp's callback thread while the coroutine stays suspended, so cancellation cancels
 * the call during the body read too (HttpCalls' await only covers the headers).
 */
private suspend fun <T> Call.readResponse(block: (Call, Response) -> T): T = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            val result = try { response.use { block(call, it) } }
                catch (error: Throwable) { if (continuation.isActive) continuation.resumeWithException(error); return }
            if (continuation.isActive) continuation.resume(result)
        }
        override fun onFailure(call: Call, e: IOException) { if (continuation.isActive) continuation.resumeWithException(e) }
    })
}

/**
 * The torrent's head and tail 64 KiB through background reads: low priority, no deadline, no effect on
 * playback state. The head piece is usually already verified, and players often fetch the tail (MP4 moov,
 * MKV cues). Null for files under 128 KiB.
 */
internal suspend fun torrentVideoIdentity(read: suspend (TorrentFile, Long, Int) -> ByteArray, file: TorrentFile): VideoIdentity? {
    if (file.size < 2L * OPEN_SUBTITLES_CHUNK) return null
    val head = read(file, 0, OPEN_SUBTITLES_CHUNK)
    val tail = read(file, file.size - OPEN_SUBTITLES_CHUNK, OPEN_SUBTITLES_CHUNK)
    val hash = openSubtitlesHash(file.size, head, tail) ?: return null
    return VideoIdentity(hash, file.size, file.path.replace('\\', '/').substringAfterLast('/').takeIf { it.isNotEmpty() })
}
