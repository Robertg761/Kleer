package app.kleer.playback

import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * One connection pool and dispatcher for all media and subtitle requests, so trying several
 * sources reuses TLS sessions instead of leaving a pool of idle sockets behind each attempt.
 * Debrid and proxy services can take a while to send the first byte of an uncached file.
 */
internal val playbackBaseClient: OkHttpClient by lazy {
    OkHttpClient.Builder().followRedirects(true).followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
}

/**
 * Headers belong to the resolving origin, never arbitrary redirected hosts or subtitle origins.
 * Redirects may upgrade http→https (common for resolvers) but never downgrade an https origin.
 */
internal fun secureClient(url: String, requested: Map<String, String>, bodyReadTimeoutMs: Long = BODY_READ_TIMEOUT_MS): OkHttpClient {
    val origin = url.toHttpUrl()
    val headers = validHeaders(requested)
    return playbackBaseClient.newBuilder()
        .addInterceptor(DefaultUserAgent)
        .addInterceptor(BodyReadTimeout(bodyReadTimeoutMs))
        .addInterceptor(ResolvedUrlCache(origin))
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            if (isDowngrade(origin, request.url)) throw InsecureRedirectException()
            val same = sameOrigin(origin, request.url)
            val builder = request.newBuilder()
            headers.forEach { (name, value) ->
                // Credentials stay with their origin; hotlink headers (Referer, User-Agent) follow redirects.
                if (same || !isCredentialHeader(name)) builder.header(name, value) else builder.removeHeader(name)
            }
            if (!same) { builder.removeHeader("Authorization"); builder.removeHeader("Cookie") }
            chain.proceed(builder.build())
        }.apply { if (BuildConfig.FAULT_INJECTION) addNetworkInterceptor(PlaybackFaults.interceptor) }.build()
}

/** Plain http client for subtitles: same pool, the same no-downgrade redirect rule, no credentials. */
internal val subtitleHttpClient: OkHttpClient by lazy {
    playbackBaseClient.newBuilder().callTimeout(45, TimeUnit.SECONDS).addInterceptor(DefaultUserAgent).addNetworkInterceptor { chain ->
        val request = chain.request()
        val original = chain.call().request().url
        if (isDowngrade(original, request.url)) throw InsecureRedirectException()
        chain.proceed(request)
    }.build()
}

internal fun isDowngrade(origin: HttpUrl, request: HttpUrl): Boolean = origin.isHttps && !request.isHttps

/** Same scheme/host/port, or the same host upgraded from default-port http to default-port https. */
internal fun sameOrigin(origin: HttpUrl, request: HttpUrl): Boolean {
    if (request.host != origin.host) return false
    if (request.scheme == origin.scheme) return request.port == origin.port
    return !origin.isHttps && request.isHttps && origin.port == 80 && request.port == 443
}

/** Only these well-known, non-secret headers may follow a redirect to another host; anything else may be a secret. */
private val forwardableHeaders = setOf("user-agent", "referer", "origin", "accept", "accept-language")
internal fun isCredentialHeader(name: String): Boolean = name.lowercase(Locale.ROOT) !in forwardableHeaders

/** Transport framing and Range belong to the media data source, never to an addon. */
private val reservedHeaders = setOf("host", "connection", "content-length", "range", "accept-encoding", "transfer-encoding",
    "te", "upgrade", "keep-alive", "proxy-connection", "trailer", "expect")

/**
 * Addon headers that OkHttp would reject (non-ASCII values, spaces in names) are dropped up front:
 * OkHttp throws IllegalArgumentException on its dispatcher thread, which would crash the app.
 */
internal fun validHeaders(requested: Map<String, String>): Map<String, String> = requested.filter { (name, value) ->
    name.lowercase(Locale.ROOT) !in reservedHeaders && name.length <= 128 && value.length <= 8_192 &&
        try { okhttp3.Headers.Builder().add(name, value); true } catch (_: IllegalArgumentException) { false }
}

/** Kleer's user agent unless the request (or an addon) set one; runs before OkHttp adds its own. */
private object DefaultUserAgent : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        return chain.proceed(if (request.header("User-Agent") == null) request.newBuilder().header("User-Agent", "Kleer/0.1").build() else request)
    }
}

/** How long a download that has started may send nothing before its connection is given up for a new one. */
internal const val BODY_READ_TIMEOUT_MS = 12_000L

/**
 * A shorter wait once a response is flowing. The client's thirty seconds are for the first byte, which a debrid service
 * may take a while to send. After that, silence means the connection has hung (measured on the TV after its Wi-Fi came
 * back: the download stopped and the player waited out the full thirty seconds twice before trying a new connection,
 * finishing with three seconds of buffer left). The player only reads while it wants data, so a full buffer or a pause
 * is not silence.
 */
private class BodyReadTimeout(private val timeoutMs: Long) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        if (response.isSuccessful) try {
            response.body?.source()?.timeout()?.timeout(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: RuntimeException) { }
        return response
    }
}

/**
 * Tag for a request Kleer makes in the background on the player's client. [ResolvedUrlCache] gives it the cached link when
 * there is one and never clears, replaces or re-resolves it because of that request.
 */
internal object BackgroundRead

/**
 * Resolver URLs (Torrentio, Comet, MediaFusion...) redirect each request to a CDN link. Media3 opens
 * the file many times (header, index at the end, every seek), so reuse the final https URL and only
 * go back to the resolver when that link stops working.
 */
private class ResolvedUrlCache(private val origin: HttpUrl) : Interceptor {
    @Volatile private var resolved: HttpUrl? = null

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val cached = resolved?.takeIf { request.url == origin }
        // A background read (chapters, video hash) uses the player's link as it is and never changes it: its own timeout
        // or refusal must not send the player's next open back through the resolver.
        if (request.tag(BackgroundRead::class.java) != null) {
            return chain.proceed(if (cached != null) request.newBuilder().url(cached).build() else request)
        }
        if (cached != null) {
            val response = try {
                chain.proceed(request.newBuilder().url(cached).build())
            } catch (error: IOException) {
                // A hand-over to the no-Range cache is not a failed link: the body is still open and owned by the cache.
                if (error is InsecureRedirectException || error is RangeHandedOver) throw error
                resolved = null
                return chain.proceed(request)
            }
            if (response.code in setOf(401, 403, 404, 410)) {
                response.close()
                resolved = null
                return chain.proceed(request)
            }
            return response
        }
        val response = chain.proceed(request)
        val finalUrl = response.request.url
        if (request.url == origin && response.isSuccessful && finalUrl != origin && !isDowngrade(origin, finalUrl)) resolved = finalUrl
        return response
    }
}
