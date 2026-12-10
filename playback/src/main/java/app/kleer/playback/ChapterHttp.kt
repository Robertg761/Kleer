package app.kleer.playback

import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer

/**
 * Chapter marks of a progressive HTTP(S) file through small Range requests on the player's own client (same connection
 * pool, same headers): the head of the file in one request, at most a few more for a Chapters element or MP4 box
 * elsewhere. Off the main thread, bounded by [ChapterBudget] and a per-request time limit. Cancellation cancels the HTTP
 * call in flight (a thread blocked in a socket read does not wake on an interrupt). The requests are tagged
 * [BackgroundRead], so they never make the player forget or re-resolve its link.
 * A server that does not answer a range with 206 gets the response closed unread, and the read gives up.
 * Null when a request failed (timeout, connection error): that read is not final and may be tried again; an empty list
 * is a completed read without chapters.
 */
internal suspend fun httpChapters(client: OkHttpClient, url: String, durationMs: Long, languages: List<String>,
    budget: ChapterBudget = ChapterBudget(), requestTimeoutMs: Long = 4_000): List<Chapter>? {
    val bounded = client.newBuilder().callTimeout(requestTimeoutMs, TimeUnit.MILLISECONDS).build()
    val calls = ChapterCalls()
    return coroutineScope {
        // Cancels the call in flight when this read is cancelled; the read itself also stops at its next request.
        val canceller = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { calls.cancel() } }
        try {
            val found = runInterruptible(Dispatchers.IO) {
                ContainerChapters.read({ offset, length -> rangeBytes(bounded, url, offset, length, calls) }, durationMs, languages, budget)
            }
            if (calls.failed) null else found
        } finally { canceller.cancel() }
    }
}

/** The call in flight, so cancelling the read cancels it; and whether any request failed (not a final answer). */
private class ChapterCalls {
    @Volatile var failed = false
    @Volatile private var cancelled = false
    private var current: Call? = null
    @Synchronized fun start(call: Call): Boolean { if (cancelled) return false; current = call; return true }
    @Synchronized fun cancel() { cancelled = true; current?.cancel() }
}

private fun rangeBytes(client: OkHttpClient, url: String, offset: Long, length: Int, calls: ChapterCalls): ByteArray? {
    if (length <= 0) return ByteArray(0)
    val request = Request.Builder().url(url).get().header("Range", "bytes=$offset-${offset + length - 1}")
        .header("Accept-Encoding", "identity").tag(BackgroundRead::class.java, BackgroundRead).build()
    val call = client.newCall(request)
    if (!calls.start(call)) return null
    return try {
        call.execute().use { response ->
            val type = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            val range = parseContentRange(response.header("Content-Range"))
            if (response.code != 206 || range == null || range.first != offset || type in chapterNotMedia) {
                // 5xx and 429 are passing troubles: another start of the file may try again.
                if (response.code >= 500 || response.code == 429) calls.failed = true
                call.cancel(); return null
            }
            val source = response.body?.source() ?: return null
            val buffer = Buffer()
            while (buffer.size < length && source.read(buffer, length - buffer.size) != -1L) Unit
            if (buffer.size > length) return null
            if (response.body?.contentLength() != buffer.size) call.cancel() // More than asked: do not drain it.
            buffer.readByteArray()
        }
    } catch (_: java.io.IOException) { calls.failed = true; null }
}

private val chapterNotMedia = setOf("text/html", "application/json", "application/xhtml+xml")
