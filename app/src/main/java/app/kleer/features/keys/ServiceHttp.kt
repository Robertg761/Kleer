package app.kleer.features.keys

import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One answer from an outside service: [status] 0 when there was none (offline, timed out). */
internal class ServiceAnswer(val status: Int, val body: String?, val retryAfterSeconds: Long? = null) {
    val unreachable: Boolean get() = status == 0
    override fun toString() = "ServiceAnswer($status)"
}

/**
 * GETs for features that call outside services with the viewer's key. Replaceable in tests. The real one sends a
 * generic client name and nothing about the viewer, profile or device; the URL (which carries the key) is never logged.
 */
internal fun interface ServiceHttp {
    suspend fun get(url: String, headers: Map<String, String>): ServiceAnswer

    companion object {
        private const val MAX_BODY = 256 * 1024

        val Real = ServiceHttp { url, headers ->
            withContext(Dispatchers.IO) {
                withTimeoutOrNull(6_000) {
                    runCatching {
                        val connection = URL(url).openConnection() as HttpURLConnection
                        try {
                            connection.connectTimeout = 3_000
                            connection.readTimeout = 3_000
                            connection.instanceFollowRedirects = false
                            connection.setRequestProperty("Accept", "application/json")
                            connection.setRequestProperty("User-Agent", "Kleer")
                            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
                            val status = connection.responseCode
                            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                            val body = stream?.bufferedReader()?.use { reader ->
                                val text = StringBuilder(); val buffer = CharArray(8 * 1024)
                                while (true) {
                                    val read = reader.read(buffer); if (read < 0) break
                                    text.append(buffer, 0, read)
                                    if (text.length > MAX_BODY) return@use null
                                }
                                text.toString()
                            }
                            ServiceAnswer(status, body, connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull())
                        } finally { connection.disconnect() }
                    }.getOrNull()
                } ?: ServiceAnswer(0, null)
            }
        }

        /** The one in use: [Real], or a test's stand-in. */
        @Volatile var current: ServiceHttp = Real
    }
}

/** Asks each service once whether a freshly saved key works, with its cheapest call. */
internal object KeyChecker {
    /**
     * [KeyCheck.Accepted] or [KeyCheck.NotAccepted] when the service answered clearly, [KeyCheck.Unchecked] when it could
     * not be asked (offline) or answered something else: the key is then tried on first use.
     */
    suspend fun check(service: Service, key: String, http: ServiceHttp = ServiceHttp.current): KeyCheck {
        val encoded = java.net.URLEncoder.encode(key.trim(), "UTF-8")
        val answer = when (service) {
            // The account's own page: costs one request of the day's allowance (docs: GET /user?apikey=).
            Service.MdbList -> http.get("https://api.mdblist.com/user?apikey=$encoded", emptyMap())
            // TMDB's configuration: a v3 API key in the query, or a v4 read access token as a bearer token.
            Service.Tmdb -> if (looksLikeBearer(key)) http.get("https://api.themoviedb.org/3/configuration",
                    mapOf("Authorization" to "Bearer ${key.trim()}"))
                else http.get("https://api.themoviedb.org/3/configuration?api_key=$encoded", emptyMap())
        }
        return when (answer.status) {
            in 200..299 -> KeyCheck.Accepted
            401, 403 -> KeyCheck.NotAccepted
            else -> KeyCheck.Unchecked
        }
    }

    /** A TMDB v4 read access token is a long JWT; a v3 key is 32 hex characters. */
    fun looksLikeBearer(key: String) = key.trim().let { it.length > 60 && it.startsWith("eyJ") }
}
