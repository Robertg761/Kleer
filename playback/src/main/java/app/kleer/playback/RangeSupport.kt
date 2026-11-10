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
 * response headers arrive, so the warning shows while Media3 is still waiting. The callback's failure
 * never fails the media request.
 *
 * When [handover] accepts the full-file response (see [NoRangeCache]), the body is no longer the
 * caller's: the request fails with [RangeHandedOver] and [NoRangeAwareDataSource] serves the range from
 * the cache. A response [acceptsType] rejects (an HTML error page) is left to Media3's own checks.
 */
internal class RangeIgnoredDetector(
    private val handover: ((okhttp3.Request, Response) -> Boolean)? = null,
    private val acceptsType: (String?) -> Boolean = { true },
    private val onIgnored: () -> Unit,
) : Interceptor {
    private val reported = AtomicBoolean(false)

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        if (!ignoresRange(request.header("Range"), response.code, response.header("Content-Range"))) return response
        if (reported.compareAndSet(false, true)) {
            try { onIgnored() } catch (_: RuntimeException) {}
        }
        val taken = handover != null && acceptsType(response.header("Content-Type")) &&
            try { handover.invoke(request, response) } catch (_: RuntimeException) { false }
        if (taken) throw RangeHandedOver()
        return response
    }
}
