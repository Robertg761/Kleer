package app.kleer.playback

import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer

/**
 * Chapter marks of a progressive HTTP(S) file through small Range requests on the player's own client (same connection
 * pool, same headers): the head of the file in one request, at most a few more for a Chapters element or MP4 box
 * elsewhere. Off the main thread, bounded by [ChapterBudget] and a per-request time limit; cancellation interrupts it.
 * A server that does not answer a range with 206 gets the response closed unread, and the read gives up.
 */
internal suspend fun httpChapters(client: OkHttpClient, url: String, durationMs: Long, languages: List<String>,
    budget: ChapterBudget = ChapterBudget(), requestTimeoutMs: Long = 4_000): List<Chapter> {
    val bounded = client.newBuilder().callTimeout(requestTimeoutMs, TimeUnit.MILLISECONDS).build()
    return runInterruptible(Dispatchers.IO) {
        ContainerChapters.read({ offset, length -> rangeBytes(bounded, url, offset, length) }, durationMs, languages, budget)
    }
}

private fun rangeBytes(client: OkHttpClient, url: String, offset: Long, length: Int): ByteArray? {
    if (length <= 0) return ByteArray(0)
    val request = Request.Builder().url(url).get().header("Range", "bytes=$offset-${offset + length - 1}")
        .header("Accept-Encoding", "identity").build()
    val call = client.newCall(request)
    return try {
        call.execute().use { response ->
            val type = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            val range = parseContentRange(response.header("Content-Range"))
            if (response.code != 206 || range == null || range.first != offset || type in chapterNotMedia) {
                call.cancel(); return null
            }
            val source = response.body?.source() ?: return null
            val buffer = Buffer()
            while (buffer.size < length && source.read(buffer, length - buffer.size) != -1L) Unit
            if (buffer.size > length) return null
            if (response.body?.contentLength() != buffer.size) call.cancel() // More than asked: do not drain it.
            buffer.readByteArray()
        }
    } catch (_: java.io.IOException) { null }
}

private val chapterNotMedia = setOf("text/html", "application/json", "application/xhtml+xml")
