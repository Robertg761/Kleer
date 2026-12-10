package app.kleer.features

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** What Real-Debrid answered, as the section shows it. */
internal sealed interface RealDebridProblem {
    /** HTTP 401 / error_code 8 (bad or expired token), or 403 (account locked, permission denied). */
    data object BadKey : RealDebridProblem
    /** HTTP 403 that is not about the key: an account that is not premium, a blocked address, a locked account. */
    data object Refused : RealDebridProblem
    /** HTTP 429 / error_code 5 or 34. */
    data object RateLimited : RealDebridProblem
    /** No connection, or a timeout. */
    data object Offline : RealDebridProblem
    /** Anything else (a 5xx, a file Real-Debrid no longer holds, an answer that cannot be read). */
    data object Failed : RealDebridProblem
}

internal class RealDebridException(val problem: RealDebridProblem) : Exception(problem.toString())

/** One torrent from `GET /torrents`. */
internal class RdTorrent(val id: String, val filename: String, val bytes: Long, val status: String, val added: String) {
    val ready: Boolean get() = status == "downloaded"
    override fun toString() = "RdTorrent([private])"
}
/** One file of `GET /torrents/info/{id}`, with its hoster link when it was selected. */
internal class RdFile(val id: Int, val path: String, val bytes: Long, val selected: Boolean, val link: String?) {
    val name: String get() = path.substringAfterLast('/')
    override fun toString() = "RdFile([private])"
}
/** A direct link from `unrestrict/link` and the file name it is for. */
internal class RdUnrestricted(val download: String, val filename: String?) {
    override fun toString() = "RdUnrestricted([private])"
}
internal class RdTorrentInfo(val id: String, val filename: String, val files: List<RdFile>) {
    override fun toString() = "RdTorrentInfo([private])"
}

/** The HTTP transport (replaced in tests by a stand-in server). Returns the status and the body. */
internal fun interface RealDebridTransport {
    @Throws(IOException::class)
    fun call(method: String, url: String, token: String, form: Map<String, String>): Pair<Int, String>

    companion object {
        /** HTTPS only, to api.real-debrid.com only (checked by [RealDebridApi]); a generic client name. */
        val Network = RealDebridTransport { method, url, token, form ->
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 15_000; connection.readTimeout = 20_000
                connection.requestMethod = method
                connection.setRequestProperty("Authorization", "Bearer $token")
                connection.setRequestProperty("User-Agent", "Kleer")
                if (method == "POST") {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                    val body = form.entries.joinToString("&") { (k, v) -> k + "=" + URLEncoder.encode(v, "UTF-8") }
                    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val code = connection.responseCode
                val stream = if (code >= 400) connection.errorStream else connection.inputStream
                code to (stream?.bufferedReader()?.use { it.readText() } ?: "")
            } finally { connection.disconnect() }
        }
    }
}

/**
 * Real-Debrid's REST API (https://api.real-debrid.com/, base `/rest/1.0/`, `Authorization: Bearer`, 250 requests a
 * minute). Blocking: call off the main thread. Only the token is sent; nothing is logged.
 */
internal class RealDebridApi(private val token: String, private val transport: RealDebridTransport = RealDebridTransport.Network,
    private val base: String = BASE) {
    init { require(base == BASE || !base.startsWith("https://api.real-debrid.com")) }

    /** Ready torrents (status "downloaded"), newest first: pages of [limit], at most [MAX_PAGES] of them. */
    fun readyTorrents(limit: Int = 500): List<RdTorrent> {
        val all = ArrayList<RdTorrent>()
        for (page in 1..MAX_PAGES) {
            val got = parseTorrents(get(if (page == 1) "torrents?limit=$limit" else "torrents?limit=$limit&page=$page"))
            all += got
            if (got.size < limit) break
        }
        return all.distinctBy { it.id }.filter { it.ready }.sortedByDescending { it.added }
    }

    fun torrentInfo(id: String): RdTorrentInfo = parseInfo(get("torrents/info/" + URLEncoder.encode(id, "UTF-8")))

    /** A playable direct link for a hoster [link]: asked only at the moment of playing, since links expire. */
    fun unrestrict(link: String): String = unrestrictFile(link).download

    /** As [unrestrict], with the name of the file Real-Debrid gives (checked against the chosen one before playing). */
    fun unrestrictFile(link: String): RdUnrestricted = parseUnrestricted(request("POST", "unrestrict/link", mapOf("link" to link)))

    private fun get(path: String) = request("GET", path, emptyMap())

    private fun request(method: String, path: String, form: Map<String, String>): String {
        val (code, body) = try { transport.call(method, base + path, token, form) }
            catch (_: IOException) { throw RealDebridException(RealDebridProblem.Offline) }
        if (code == 204) return "[]"
        if (code in 200..299) return body
        throw RealDebridException(problemOf(code, body))
    }

    companion object {
        const val BASE = "https://api.real-debrid.com/rest/1.0/"
        const val MAX_PAGES = 10
        private val json = Json { ignoreUnknownKeys = true }

        fun problemOf(code: Int, body: String): RealDebridProblem {
            val errorCode = runCatching { ((json.parseToJsonElement(body) as JsonObject)["error_code"] as JsonPrimitive).longOrNull }.getOrNull()
            return when {
                code == 401 || errorCode == 8L || errorCode in 12L..15L -> RealDebridProblem.BadKey
                code == 403 -> RealDebridProblem.Refused
                code == 429 || errorCode == 5L || errorCode == 34L -> RealDebridProblem.RateLimited
                else -> RealDebridProblem.Failed
            }
        }

        private fun parse(body: String): JsonElement = try { json.parseToJsonElement(body) }
            catch (_: Exception) { throw RealDebridException(RealDebridProblem.Failed) }
        private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.takeIf { it.isString || it.content != "null" }?.content
        private fun JsonObject.number(name: String) = (this[name] as? JsonPrimitive)?.longOrNull

        fun parseTorrents(body: String): List<RdTorrent> = ((parse(body) as? JsonArray) ?: throw RealDebridException(RealDebridProblem.Failed))
            .mapNotNull { it as? JsonObject }.mapNotNull { t ->
                RdTorrent(t.text("id") ?: return@mapNotNull null, t.text("filename").orEmpty(), t.number("bytes") ?: 0,
                    t.text("status").orEmpty(), t.text("added").orEmpty())
            }

        /**
         * `links` hold one hoster link per selected file, in the files' order. That holds only when there are as many
         * links as selected files (an archive set gives one link for several): otherwise no file gets a link.
         */
        fun parseInfo(body: String): RdTorrentInfo {
            val o = parse(body) as? JsonObject ?: throw RealDebridException(RealDebridProblem.Failed)
            val selectedCount = (o["files"] as? JsonArray).orEmpty().count { ((it as? JsonObject)?.get("selected") as? JsonPrimitive)?.longOrNull == 1L }
            val links = (o["links"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
                .takeIf { it.size == selectedCount }.orEmpty()
            var next = 0
            val files = (o["files"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { f ->
                val selected = f.number("selected") == 1L
                RdFile((f.number("id") ?: return@mapNotNull null).toInt(), f.text("path").orEmpty(), f.number("bytes") ?: 0,
                    selected, if (selected) links.getOrNull(next++) else null)
            }
            return RdTorrentInfo(o.text("id").orEmpty(), o.text("filename").orEmpty(), files)
        }

        fun parseUnrestrict(body: String): String = parseUnrestricted(body).download

        fun parseUnrestricted(body: String): RdUnrestricted {
            val o = parse(body) as? JsonObject ?: throw RealDebridException(RealDebridProblem.Failed)
            val download = o.text("download")?.takeIf { it.startsWith("https://") } ?: throw RealDebridException(RealDebridProblem.Failed)
            return RdUnrestricted(download, o.text("filename"))
        }
    }
}
