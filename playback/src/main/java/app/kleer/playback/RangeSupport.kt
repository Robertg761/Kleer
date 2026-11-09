package app.kleer.playback

import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Interceptor
import okhttp3.Response

private val singleRange = Regex("""^\s*bytes\s*=\s*(\d{1,18})\s*-\s*(\d{1,18})?\s*$""", RegexOption.IGNORE_CASE)

/** Start of a single `bytes=N-` or `bytes=N-M` range (what Media3 sends); null for anything else. */
internal fun requestedRangeStart(header: String?): Long? = header?.let { singleRange.matchEntire(it) }?.groupValues?.get(1)?.toLongOrNull()

/**
 * The server answered a request for bytes from N > 0 with the whole file. Media3 then downloads and
 * discards the first N bytes inside open(), so every jump into the file (MKV cues, TS duration, AVI
 * index, seeks) costs a full download up to that point.
 */
internal fun ignoresRange(requestRange: String?, code: Int, contentRange: String?): Boolean {
    val start = requestedRangeStart(requestRange) ?: return false
    return start > 0 && code == 200 && contentRange == null
}

/**
 * Reports, once, that a progressive source ignores Range. Runs on OkHttp's dispatcher as soon as the
 * response headers arrive, so the warning shows while Media3 is still skipping. Never alters the
 * request or the response, and never lets the callback's failure fail the media request.
 */
internal class RangeIgnoredDetector(private val onIgnored: () -> Unit) : Interceptor {
    private val reported = AtomicBoolean(false)

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        if (!reported.get() && ignoresRange(request.header("Range"), response.code, response.header("Content-Range")) &&
            reported.compareAndSet(false, true)) {
            try { onIgnored() } catch (_: RuntimeException) {}
        }
        return response
    }
}
