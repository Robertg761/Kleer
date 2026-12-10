package app.kleer.features

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Simkl's HTTP API (api.simkl.org documents it): AUTH V2 device sign-in, the viewer's name, history writes, the
 * watchlist and the cheap "what changed" call. Requests and answers only; no state. Every call carries the
 * `client_id`, `app-name` and `app-version` URL parameters and a `User-Agent`, as Simkl asks of every client.
 */
internal class SimklApi(private val clientId: String, private val transport: SimklTransport = SimklTransport.Default,
    private val appVersion: String = SimklBuildValues.appVersion) {

    private fun url(path: String, query: String = "") =
        "$BASE$path?client_id=${enc(clientId)}&app-name=$APP_NAME&app-version=${enc(appVersion)}$query"

    private fun headers(token: String?) = buildMap {
        put("User-Agent", "$APP_NAME/$appVersion")
        put("simkl-api-key", clientId)
        put("Accept", "application/json")
        if (token != null) put("Authorization", "Bearer $token")
    }

    private suspend fun form(path: String, fields: List<Pair<String, String>>): SimklResponse =
        transport.send("POST", url(path), headers(null), fields.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" },
            "application/x-www-form-urlencoded")

    /** Step 1 of the device sign-in: a code to show and an address to open. */
    suspend fun deviceCode(): DeviceCodeAnswer {
        val response = form("/oauth2/device", listOf("client_id" to clientId, "scope" to SCOPE))
        if (response.code == 401 || response.code == 412) return DeviceCodeAnswer.BadClient
        if (response.code == 429) return DeviceCodeAnswer.Failed(response.retryAfterSeconds)
        val json = parse(response.body) ?: return DeviceCodeAnswer.Failed(null)
        val device = json.str("device_code"); val user = json.str("user_code")
        val uri = json.str("verification_uri") ?: json.str("verification_url") ?: "https://simkl.com/pin"
        if (response.code !in 200..299 || device == null || user == null) return DeviceCodeAnswer.Failed(null)
        return DeviceCodeAnswer.Code(device, user, uri, json.str("verification_uri_complete") ?: "$uri?user_code=${enc(user)}",
            (json.num("expires_in") ?: 900).coerceIn(60, 3600), (json.num("interval") ?: 5).coerceIn(1, 60))
    }

    /** Step 2: one poll with the device code. */
    suspend fun pollToken(deviceCode: String): TokenAnswer = tokenAnswer(form("/oauth2/token", listOf(
        "grant_type" to "urn:ietf:params:oauth:grant-type:device_code", "client_id" to clientId, "device_code" to deviceCode)))

    /** A new access token from the refresh token (non-rotating: the same refresh token comes back). */
    suspend fun refresh(refreshToken: String): TokenAnswer = tokenAnswer(form("/oauth2/token", listOf(
        "grant_type" to "refresh_token", "client_id" to clientId, "refresh_token" to refreshToken)))

    /** Ends the grant (revoking either token revokes both). Simkl always answers 200. */
    suspend fun revoke(token: String) { runCatching { form("/oauth2/revoke", listOf("client_id" to clientId, "token" to token)) } }

    /** The Simkl user name, for "Connected as". */
    suspend fun userName(token: String): Answer<String?> {
        val response = transport.send("GET", url("/users/settings"), headers(token), null, null)
        return answer(response) { json -> ((json["user"] as? JsonObject)?.str("name")) }
    }

    /** Adds (watched) or removes (unwatched) history. [body] from [historyBody]. */
    suspend fun history(token: String, add: Boolean, body: String): Answer<Unit> {
        val response = transport.send("POST", url(if (add) "/sync/history" else "/sync/history/remove"), headers(token), body, "application/json")
        return answer(response) { }
    }

    /** `GET /sync/activities`: the newest change time of the watchlist ("plantowatch") across types, or null. */
    suspend fun activities(token: String): Answer<String?> {
        val response = transport.send("GET", url("/sync/activities"), headers(token), null, null)
        return answer(response) { json -> planToWatchStamp(json) }
    }

    /** The "plan to watch" movies and shows, with IMDb ids. */
    suspend fun planToWatch(token: String): Answer<List<SimklTitle>> {
        val out = ArrayList<SimklTitle>()
        for (type in listOf("movies", "shows")) {
            val response = transport.send("GET", url("/sync/all-items/$type/plantowatch"), headers(token), null, null)
            when (val a = answer(response) { json -> watchlistTitles(json) }) {
                is Answer.Ok -> out += a.value
                else -> @Suppress("UNCHECKED_CAST") return a as Answer<List<SimklTitle>>
            }
        }
        return Answer.Ok(out)
    }

    private fun tokenAnswer(response: SimklResponse): TokenAnswer {
        val json = parse(response.body)
        if (response.code in 200..299) {
            val access = json?.str("access_token") ?: return TokenAnswer.Failed
            return TokenAnswer.Tokens(access, json.str("refresh_token"), json.num("expires_in") ?: 604_800, json.str("scope").orEmpty())
        }
        if (response.code == 401) return TokenAnswer.BadClient
        if (response.code == 429) return TokenAnswer.SlowDown
        return when (json?.str("error")) {
            "authorization_pending" -> TokenAnswer.Pending
            "slow_down" -> TokenAnswer.SlowDown
            "expired_token" -> TokenAnswer.Expired
            "invalid_grant" -> TokenAnswer.Rejected
            "invalid_client", "unauthorized_client" -> TokenAnswer.BadClient
            else -> TokenAnswer.Failed
        }
    }

    private fun <T> answer(response: SimklResponse, read: (JsonObject) -> T): Answer<T> = when {
        response.code == 401 -> Answer.SignedOut
        response.code == 429 -> Answer.Later(response.retryAfterSeconds?.takeIf { parse(response.body)?.str("error") != "rate_limit" } ?: 2)
        // A write for this user is still running (Simkl's 20-second lock): retry shortly.
        response.code == 400 && parse(response.body)?.str("error") == "RATE_LIMIT" -> Answer.Later(5)
        response.code == 412 -> Answer.Later(600)
        response.code >= 500 -> Answer.Later(60)
        response.code !in 200..299 -> Answer.Refused(response.code)
        else -> Answer.Ok(read(parse(response.body) ?: JsonObject(emptyMap())))
    }

    companion object {
        const val BASE = "https://api.simkl.com"
        /** A generic client name: says which app calls, nothing about the viewer. */
        const val APP_NAME = "kleer"
        const val SCOPE = "media:read media:write"

        private fun enc(value: String) = URLEncoder.encode(value, "UTF-8")
        internal fun parse(body: String): JsonObject? = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
        private fun JsonObject.str(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        private fun JsonObject.num(name: String): Long? = (this[name] as? JsonPrimitive)?.longOrNull

        /** The history body for one batch: films by IMDb id, episodes grouped by show and season. */
        fun historyBody(marks: List<SimklMark>, withTimes: Boolean): String = buildJsonObject {
            val films = marks.filter { it.season == null }
            val episodes = marks.filter { it.season != null }.groupBy { it.imdb }
            if (films.isNotEmpty()) put("movies", buildJsonArray {
                films.forEach { m -> add(buildJsonObject {
                    put("ids", buildJsonObject { put("imdb", m.imdb) })
                    if (withTimes) put("watched_at", m.watchedAtIso())
                }) }
            })
            if (episodes.isNotEmpty()) put("shows", buildJsonArray {
                episodes.forEach { (imdb, list) -> add(buildJsonObject {
                    put("ids", buildJsonObject { put("imdb", imdb) })
                    put("seasons", buildJsonArray {
                        list.groupBy { it.season!! }.toSortedMap().forEach { (season, eps) -> add(buildJsonObject {
                            put("number", season)
                            put("episodes", buildJsonArray {
                                eps.sortedBy { it.episode }.forEach { e -> add(buildJsonObject {
                                    put("number", e.episode ?: 0)
                                    if (withTimes) put("watched_at", e.watchedAtIso())
                                }) }
                            })
                        }) }
                    })
                }) }
            })
        }.toString()

        internal fun planToWatchStamp(json: JsonObject): String? = listOf("movies", "tv_shows", "anime").mapNotNull { type ->
            ((json[type] as? JsonObject)?.get("plantowatch") as? JsonPrimitive)?.contentOrNull
        }.maxOrNull() ?: (json["all"] as? JsonPrimitive)?.contentOrNull

        /** Reads `/sync/all-items/{type}/plantowatch`: skips anything without an IMDb id. */
        internal fun watchlistTitles(json: JsonObject): List<SimklTitle> {
            fun list(key: String, type: String): List<SimklTitle> = (json[key] as? JsonArray).orEmpty().mapNotNull { row ->
                val item = (row as? JsonObject)?.let { (it["movie"] ?: it["show"]) as? JsonObject } ?: return@mapNotNull null
                val imdb = (item["ids"] as? JsonObject)?.str("imdb")?.takeIf { IMDB.matches(it) } ?: return@mapNotNull null
                SimklTitle(imdb, type, item.str("title") ?: return@mapNotNull null, item.str("poster")?.let(::posterUrl),
                    (item["year"] as? JsonPrimitive)?.contentOrNull)
            }
            return (list("movies", "movie") + list("shows", "series") + list("anime", "series")).distinctBy { it.imdb }
        }

        /** Simkl gives a poster path; its documented image proxy serves it (api.simkl.org/conventions/images). */
        private fun posterUrl(path: String) = if (path.startsWith("http")) path else "https://wsrv.nl/?url=https://simkl.in/posters/${path}_w.webp&q=90"

        val IMDB = Regex("tt\\d{5,10}")
    }
}

internal data class SimklTitle(val imdb: String, val type: String, val name: String, val poster: String?, val year: String?)

/** One Watched mark for Simkl: a film ([season] null) or an episode of the show [imdb]. */
internal data class SimklMark(val imdb: String, val season: Int?, val episode: Int?, val watchedAt: Long) {
    val key: String get() = if (season == null) imdb else "$imdb:$season:$episode"
    fun watchedAtIso(): String = java.time.Instant.ofEpochMilli(watchedAt).toString()
}

internal sealed class DeviceCodeAnswer {
    data class Code(val deviceCode: String, val userCode: String, val verificationUri: String, val completeUri: String,
        val expiresInSeconds: Long, val intervalSeconds: Long) : DeviceCodeAnswer() {
        override fun toString() = "Code([private])"
    }
    data object BadClient : DeviceCodeAnswer()
    data class Failed(val retryAfterSeconds: Long?) : DeviceCodeAnswer()
}

internal sealed class TokenAnswer {
    data class Tokens(val access: String, val refresh: String?, val expiresInSeconds: Long, val scope: String) : TokenAnswer() {
        override fun toString() = "Tokens([private])"
    }
    data object Pending : TokenAnswer()
    data object SlowDown : TokenAnswer()
    data object Expired : TokenAnswer()
    data object Rejected : TokenAnswer()
    data object BadClient : TokenAnswer()
    data object Failed : TokenAnswer()
}

internal sealed class Answer<out T> {
    data class Ok<T>(val value: T) : Answer<T>()
    /** 401: the token is no longer good. */
    data object SignedOut : Answer<Nothing>()
    /** Rate limit, Simkl's write lock or a server fault: try again after [seconds]. */
    data class Later(val seconds: Long) : Answer<Nothing>()
    /** Any other refusal: retrying the same request will not help. */
    data class Refused(val code: Int) : Answer<Nothing>()
}

internal class SimklResponse(val code: Int, val body: String, val retryAfterSeconds: Long? = null) {
    override fun toString() = "SimklResponse($code)"
}

/** How requests reach Simkl. Tests use a stand-in server. Throws IOException when offline. */
internal fun interface SimklTransport {
    suspend fun send(method: String, url: String, headers: Map<String, String>, body: String?, contentType: String?): SimklResponse

    companion object {
        val Default = SimklTransport { method, url, headers, body, contentType ->
            withContext(Dispatchers.IO) {
                val connection = URL(url).openConnection() as HttpURLConnection
                try {
                    connection.requestMethod = method
                    connection.connectTimeout = 15_000; connection.readTimeout = 20_000
                    connection.instanceFollowRedirects = false
                    headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
                    if (body != null) {
                        connection.doOutput = true
                        connection.setRequestProperty("Content-Type", contentType ?: "application/json")
                        connection.outputStream.use { it.write(body.toByteArray()) }
                    }
                    val code = connection.responseCode
                    val stream = if (code >= 400) connection.errorStream else connection.inputStream
                    // Answers are small; cap what is read so a broken server cannot fill memory.
                    val text = stream?.use { s -> s.readNBytes(4 * 1024 * 1024).decodeToString() }.orEmpty()
                    SimklResponse(code, text, connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull())
                } catch (e: IOException) { throw e } finally { connection.disconnect() }
            }
        }
    }
}
