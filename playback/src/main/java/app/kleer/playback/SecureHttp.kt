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
internal fun secureClient(url: String, headers: Map<String, String>): OkHttpClient {
    val origin = url.toHttpUrl()
    return playbackBaseClient.newBuilder()
        .addInterceptor(ResolvedUrlCache(origin))
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            if (isDowngrade(origin, request.url)) throw InsecureRedirectException()
            val same = sameOrigin(origin, request.url)
            val builder = request.newBuilder()
            headers.forEach { (name, value) ->
                // Transport framing and Range are controlled by the media data source.
                if (name.lowercase(Locale.ROOT) !in setOf("host", "connection", "content-length", "range", "accept-encoding")) {
                    // Credentials stay with their origin; hotlink headers (Referer, User-Agent) follow redirects.
                    if (same || !isCredentialHeader(name)) builder.header(name, value) else builder.removeHeader(name)
                }
            }
            if (!same) { builder.removeHeader("Authorization"); builder.removeHeader("Cookie") }
            if (builder.build().header("User-Agent") == null) builder.header("User-Agent", "Kleer/0.1")
            chain.proceed(builder.build())
        }.build()
}

/** Plain http client for subtitles: same pool, the same no-downgrade redirect rule, no credentials. */
internal val subtitleHttpClient: OkHttpClient by lazy {
    playbackBaseClient.newBuilder().callTimeout(45, TimeUnit.SECONDS).addNetworkInterceptor { chain ->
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

private val credentialHints = listOf("auth", "token", "key", "secret", "session", "cookie", "password", "signature", "credential")

/** Headers that may carry a secret never leave their origin. Unknown custom headers count as secret. */
internal fun isCredentialHeader(name: String): Boolean {
    val lower = name.lowercase(Locale.ROOT)
    if (lower in setOf("user-agent", "referer", "origin", "accept", "accept-language")) return false
    return lower.startsWith("x-") || lower.startsWith("proxy-") || credentialHints.any { it in lower }
}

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
        if (cached != null) {
            val response = try {
                chain.proceed(request.newBuilder().url(cached).build())
            } catch (error: IOException) {
                if (error is InsecureRedirectException) throw error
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
