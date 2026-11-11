package app.kleer.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer

/**
 * Failures made on purpose, for checking on a real device that playback recovers from them. Only in builds made with
 * `-Pkleer.faults=true` ([BuildConfig.FAULT_INJECTION]); an ordinary build contains none of this.
 *
 * Driven from a computer:
 * `adb shell am broadcast -a app.kleer.FAULT -p app.kleer --es kind <kind> [--ei code N] [--ei count N] [--el after BYTES] [--es match TEXT]`
 *
 * Kinds, each applied to media requests whose address contains `match` (all of them when left out):
 * - `status`: answer with HTTP `code` (a dead or expired link). Downloads already running are cut off.
 * - `html`: answer 200 with a web page (a link that now leads to a sign-in or error page).
 * - `refuse`: connections fail at once (the server or the route to it is gone).
 * - `dns`: the server's name does not resolve.
 * - `stall`: connections are accepted and then nothing arrives.
 * - `drop`: the running download is cut `after` more bytes; new requests are let through.
 * - `corrupt`: `after` more bytes, every running download carries on with the wrong bytes.
 * - `slow`: downloads are held to `code` kilobytes a second.
 * - `off`: back to normal.
 * `count` limits how many requests (or, for drop, cuts) are affected; without it the fault stays until `off`.
 */
internal object PlaybackFaults {
    private const val TAG = "KleerFault"
    private class Fault(val kind: String, val code: Int, val after: Long, val match: String?, var remaining: Int) {
        val id = System.nanoTime()
    }
    @Volatile private var fault: Fault? = null

    fun register(context: Context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val kind = intent.getStringExtra("kind") ?: "off"
                fault = if (kind == "off") null else Fault(kind, intent.getIntExtra("code", 404), intent.getLongExtra("after", 0),
                    intent.getStringExtra("match"), intent.getIntExtra("count", Int.MAX_VALUE))
                Log.i(TAG, "set kind=$kind code=${intent.getIntExtra("code", 404)} count=${intent.getIntExtra("count", -1)} " +
                    "after=${intent.getLongExtra("after", 0)} match=${intent.getStringExtra("match")}")
            }
        }
        val filter = IntentFilter("app.kleer.FAULT")
        if (android.os.Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") context.registerReceiver(receiver, filter)
    }
    fun log(message: String) { Log.i(TAG, message) }

    private fun applies(current: Fault, url: String) = current.match == null || url.contains(current.match, ignoreCase = true)
    /** Takes one use of the fault; false when its count is spent. */
    @Synchronized private fun take(current: Fault): Boolean {
        if (fault !== current) return false
        if (current.remaining <= 0) { fault = null; return false }
        if (current.remaining != Int.MAX_VALUE && --current.remaining == 0) fault = null
        return true
    }

    /** True when a fault stops connections to [url] being made at all (so a reachability check must fail too). */
    fun blocksConnections(url: String): Boolean {
        val current = fault ?: return false
        return current.kind in setOf("refuse", "dns") && applies(current, url)
    }

    /** Network interceptor: every hop of every media request, after redirects are resolved. */
    val interceptor = Interceptor { chain ->
        val request = chain.request()
        val url = request.url.toString()
        val host = request.url.host
        val current = fault?.takeIf { applies(it, url) }
        if (current != null) when (current.kind) {
            "refuse" -> if (take(current)) { Log.i(TAG, "refuse $host"); throw ConnectException("fault: connection refused") }
            "dns" -> if (take(current)) { Log.i(TAG, "dns $host"); throw UnknownHostException("fault: $host") }
            "stall" -> if (take(current)) {
                Log.i(TAG, "stall $host")
                val until = System.nanoTime() + chain.readTimeoutMillis() * 1_000_000L
                while (System.nanoTime() < until && !chain.call().isCanceled() && fault === current) Thread.sleep(200)
                if (fault === current || chain.call().isCanceled()) throw SocketTimeoutException("fault: stalled")
            }
        }
        val response = chain.proceed(request)
        val body = response.body ?: return@Interceptor response
        val now = fault?.takeIf { applies(it, url) }
        if (now != null && response.code in 200..299) when (now.kind) {
            "status" -> if (take(now)) {
                Log.i(TAG, "status ${now.code} $host")
                response.close()
                return@Interceptor response.newBuilder().code(now.code).message("fault")
                    .removeHeader("Content-Range").removeHeader("Content-Length").body("".toResponseBody(null)).build()
            }
            "html" -> if (take(now)) {
                Log.i(TAG, "html $host")
                response.close()
                return@Interceptor response.newBuilder().code(200).message("OK").removeHeader("Content-Range")
                    .header("Content-Type", "text/html; charset=utf-8")
                    .body("<html><body>fault: sign in</body></html>".toResponseBody("text/html; charset=utf-8".toMediaType())).build()
            }
        }
        // Every media body is watched, so a fault set while it is being downloaded reaches it.
        response.newBuilder().body(FaultyBody(body, url, host, chain.readTimeoutMillis().toLong()) { chain.call().isCanceled() }).build()
    }

    private class FaultyBody(private val body: ResponseBody, private val url: String, private val host: String,
        private val readTimeoutMs: Long, private val cancelled: () -> Boolean) : ResponseBody() {
        override fun contentType() = body.contentType()
        override fun contentLength() = body.contentLength()
        private val source = object : ForwardingSource(body.source()) {
            private var seen: Long = 0L        // id of the fault this body last reacted to
            private var countdown = -1L        // bytes left before a drop/corrupt takes effect
            private var corrupting = false
            private var windowStart = System.nanoTime()
            private var windowBytes = 0L
            override fun read(sink: Buffer, byteCount: Long): Long {
                val current = fault?.takeIf { applies(it, url) }
                if (current == null) { corrupting = false; countdown = -1 }
                else {
                    if (seen != current.id) { seen = current.id; countdown = current.after; corrupting = false }
                    when (current.kind) {
                        "status", "html", "refuse", "dns" -> { Log.i(TAG, "cut ($host) for ${current.kind}"); throw IOException("fault: connection reset") }
                        "stall" -> {
                            Log.i(TAG, "stall body $host")
                            val until = System.nanoTime() + readTimeoutMs * 1_000_000L
                            while (System.nanoTime() < until && !cancelled() && fault === current) Thread.sleep(200)
                            if (fault === current || cancelled()) throw SocketTimeoutException("fault: stalled")
                        }
                        "slow" -> {
                            val limit = current.code.coerceAtLeast(1) * 1_000L
                            val elapsed = (System.nanoTime() - windowStart) / 1_000_000
                            if (elapsed >= 1_000) { windowStart = System.nanoTime(); windowBytes = 0 }
                            else if (windowBytes >= limit) { Thread.sleep((1_000 - elapsed).coerceAtLeast(1)); windowStart = System.nanoTime(); windowBytes = 0 }
                        }
                    }
                }
                val want = if (current?.kind == "slow") minOf(byteCount, 16_384L) else byteCount
                val read = super.read(sink, want)
                if (read <= 0 || current == null) return read
                windowBytes += read
                if (current.kind == "drop" || current.kind == "corrupt") {
                    if (corrupting) { scramble(sink, read); return read }
                    if (countdown >= 0) {
                        countdown -= read
                        if (countdown <= 0) {
                            countdown = -1
                            if (take(current)) {
                                if (current.kind == "drop") { Log.i(TAG, "drop $host"); throw IOException("fault: connection reset") }
                                Log.i(TAG, "corrupt $host"); corrupting = true; scramble(sink, read)
                            }
                        }
                    }
                }
                return read
            }
            /** Replaces the last [count] bytes written to [sink] with bytes that are not the file's. */
            private fun scramble(sink: Buffer, count: Long) {
                val keep = Buffer()
                val head = sink.size - count
                if (head > 0) keep.write(sink, head)
                val bytes = sink.readByteArray()
                for (i in bytes.indices) bytes[i] = (bytes[i].toInt() xor 0x5A xor (i * 31)).toByte()
                sink.write(keep, keep.size)
                sink.write(bytes)
            }
        }.buffer()
        override fun source() = source
        override fun close() = body.close()
    }
}
