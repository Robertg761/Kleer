package app.kleer.playback

import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Headers belong to the resolving origin, never arbitrary redirected hosts or subtitle origins. */
internal fun secureClient(url: String, headers: Map<String, String>): OkHttpClient {
    val origin = url.toHttpUrl()
    return OkHttpClient.Builder().followRedirects(true).followSslRedirects(false)
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val same = request.url.scheme == origin.scheme && request.url.host == origin.host && request.url.port == origin.port
            val builder = request.newBuilder()
            headers.forEach { (name, value) ->
                // Transport framing and Range are controlled by the media data source.
                if (name.lowercase() !in setOf("host", "connection", "content-length", "range", "accept-encoding")) {
                    if (same) builder.header(name, value) else builder.removeHeader(name)
                }
            }
            if (!same) { builder.removeHeader("Authorization"); builder.removeHeader("Cookie") }
            if (request.header("User-Agent") == null || !same) builder.header("User-Agent", "Kleer/0.1")
            chain.proceed(builder.build())
        }.build()
}
