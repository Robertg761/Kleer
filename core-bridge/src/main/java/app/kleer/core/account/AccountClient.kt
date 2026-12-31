package app.kleer.core.account

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.serialization.json.*

/** Where Kleer's account service lives (docs/adr/0001, 0002). The publishable key is public by design. */
data class AccountConfig(val supabaseUrl: String, val publishableKey: String, val webUrl: String) {
    val stremioApi get() = "$supabaseUrl/functions/v1/kleer/api/"
    val kleerApi get() = "$supabaseUrl/functions/v1/kleer/"
    companion object {
        val Default = AccountConfig(KleerService.SUPABASE_URL, KleerService.PUBLISHABLE_KEY, KleerService.WEB_URL)
    }
}

fun interface HttpTransport {
    /** Returns status and body. Throws IOException when the network is unreachable. */
    fun post(url: String, headers: Map<String, String>, body: String): Pair<Int, String>
}

object UrlConnectionTransport : HttpTransport {
    override fun post(url: String, headers: Map<String, String>, body: String): Pair<Int, String> {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.doOutput = true
            connection.setRequestProperty("content-type", "application/json")
            headers.forEach(connection::setRequestProperty)
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            return status to (stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: "")
        } finally {
            connection.disconnect()
        }
    }
}

/** What went wrong, in terms the Account screens can show. Never carries keys, codes or URLs. */
sealed class AccountException(message: String) : Exception(message) {
    class Offline : AccountException("Kleer can't reach the internet right now.")
    class WrongCode : AccountException("That code is invalid or expired. Enter the full code from the latest email or ask for a new one.")
    class RateLimited : AccountException("Too many attempts. Wait a while and try again.")
    class SignInIncomplete : AccountException("Your code worked, but sign-in didn't finish. Request a new code to try again.")
    class Expired : AccountException("This sign-in has expired. Start again.")
    class StremioRefused : AccountException("Stremio didn't accept that email and password.")
    class Service : AccountException("Kleer's account service didn't answer. Try again in a minute.")
    /** The service turned the request down and said why in words meant for the viewer (a duplicate profile name...). */
    class Refused(message: String) : AccountException(message)
}

/** One person on the account. The main profile ([main]) holds everything synced before profiles existed. */
data class KleerProfile(val id: String, val name: String, val color: Int, val main: Boolean)
/** The account's profiles, main first, and the one this device is using. */
data class ProfileList(val profiles: List<KleerProfile>, val current: String?) {
    val currentProfile get() = profiles.firstOrNull { it.id == current }
}

data class TvSignInStart(val code: String, val pollSecret: String, val url: String, val expiresInSeconds: Int)
data class AccountAddon(val key: String, val descriptor: JsonObject, val enabled: Boolean, val position: Double, val mtime: Long)
data class AddonChange(val key: String, val descriptor: JsonObject?, val enabled: Boolean, val removed: Boolean,
    val position: Double, val mtime: Long)
data class SignedIn(val authKey: String, val email: String)

/** Supabase email codes are configurable from 6 to 10 digits. A shorter prefix can look valid on its own. */
object SignInCode {
    val lengths = 6..10

    /** Preserve leading zeros. Ignore grouping separators, but never turn a typo into a shorter code. */
    fun normalize(input: String) = buildString {
        for (c in input) when {
            c.isWhitespace() || c == '-' -> continue
            c.isDigit() -> append(c.digitToInt())
            else -> append(c)
        }
    }

    fun isValid(code: String) = code.length in lengths && code.all { it in '0'..'9' }
}

class AccountClient(private val config: AccountConfig = AccountConfig.Default,
    private val http: HttpTransport = UrlConnectionTransport) {

    private fun call(url: String, body: JsonObject, headers: Map<String, String> = emptyMap()): Pair<Int, JsonElement?> {
        val (status, text) = try { http.post(url, headers, body.toString()) } catch (_: IOException) { throw AccountException.Offline() }
        return status to runCatching { Json.parseToJsonElement(text) }.getOrNull()
    }

    /** Kleer/Stremio envelope: {result} or {error: {code}}. */
    private fun envelope(url: String, body: JsonObject): JsonElement {
        val (_, json) = call(url, body)
        val obj = json as? JsonObject ?: throw AccountException.Service()
        obj["result"]?.let { return it }
        val error = obj["error"] as? JsonObject
        val code = error?.get("code")?.jsonPrimitive?.intOrNull
        throw when (code) {
            1, 3 -> AccountException.Expired()
            4 -> AccountException.StremioRefused()
            2 -> error.str("message")?.takeIf { it.isNotBlank() && it.length <= 120 }?.let { AccountException.Refused(it) }
                ?: AccountException.Service()
            else -> AccountException.Service()
        }
    }

    private val authHeaders get() = mapOf("apikey" to config.publishableKey)

    // ---- email code (Supabase Auth) ----

    fun requestCode(email: String) {
        val (status, json) = call("${config.supabaseUrl}/auth/v1/otp", buildJsonObject {
            put("email", email.trim()); put("create_user", true)
        }, authHeaders)
        if (status in 200..299) return
        val error = (json as? JsonObject)?.str("error_code")
        throw when {
            status == 429 -> AccountException.RateLimited()
            status !in 400..499 -> AccountException.Service()
            error == "email_address_not_authorized" -> AccountException.Refused("Kleer can't send sign-in emails to this address yet.")
            error == "email_address_invalid" || (error == null && (status == 400 || status == 422)) ->
                AccountException.Refused("Kleer couldn't send a code to that address. Check the email and try again.")
            else -> AccountException.Service()
        }
    }

    /** Returns a short-lived Supabase access token, used once to open a Kleer session. */
    fun verifyCode(email: String, code: String): String {
        val digits = SignInCode.normalize(code)
        if (!SignInCode.isValid(digits)) throw AccountException.WrongCode()
        val (status, json) = call("${config.supabaseUrl}/auth/v1/verify", buildJsonObject {
            put("type", "email"); put("email", email.trim()); put("token", digits)
        }, authHeaders)
        val response = json as? JsonObject
        if (status == 429) throw AccountException.RateLimited()
        if (status !in 200..299) {
            val error = response?.str("error_code")
            if (status in 400..499 && (error == "otp_expired" || (status == 403 && error == null)))
                throw AccountException.WrongCode()
            throw AccountException.Service()
        }
        return (response?.get("access_token") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.isNotBlank() } ?: throw AccountException.Service()
    }

    // ---- Stremio-protocol calls the app makes itself ----

    fun loginWithToken(token: String, device: String): SignedIn {
        val result = envelope(config.stremioApi + "loginWithToken", buildJsonObject {
            put("type", "Auth"); put("token", token); put("device", device)
        }).jsonObject
        return SignedIn(result.str("authKey") ?: throw AccountException.Service(),
            result["user"]?.jsonObject?.str("email").orEmpty())
    }

    fun datastorePut(authKey: String, items: List<JsonObject>) {
        items.chunked(200).forEach { chunk ->
            envelope(config.stremioApi + "datastorePut", buildJsonObject {
                put("authKey", authKey); put("collection", "libraryItem"); put("changes", JsonArray(chunk))
            })
        }
    }

    /** Ends a session on the service (the core's own Logout does this too, but not when it switches profiles). */
    fun logout(authKey: String) {
        envelope(config.stremioApi + "logout", buildJsonObject { put("authKey", authKey) })
    }

    // ---- Kleer endpoints ----

    private fun profileList(result: JsonObject): ProfileList = ProfileList(
        result["profiles"]?.jsonArray.orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { p ->
            KleerProfile(p.str("id") ?: return@mapNotNull null, p.str("name") ?: return@mapNotNull null,
                p["color"]?.jsonPrimitive?.intOrNull ?: 0, p["main"]?.jsonPrimitive?.booleanOrNull ?: false)
        }, result.str("current"))

    fun profiles(authKey: String): ProfileList =
        profileList(envelope(config.kleerApi + "profiles/list", buildJsonObject { put("authKey", authKey) }).jsonObject)

    /** Creates a profile ([id] null) or renames and recolours one. */
    fun saveProfile(authKey: String, id: String?, name: String, color: Int): ProfileList =
        profileList(envelope(config.kleerApi + "profiles/save", buildJsonObject {
            put("authKey", authKey); id?.let { put("id", it) }; put("name", name); put("color", color)
        }).jsonObject)

    fun removeProfile(authKey: String, id: String): ProfileList =
        profileList(envelope(config.kleerApi + "profiles/remove", buildJsonObject { put("authKey", authKey); put("id", id) }).jsonObject)

    /** A new session key for another profile of the same account. */
    fun switchProfile(authKey: String, id: String, device: String): String =
        envelope(config.kleerApi + "profiles/switch", buildJsonObject {
            put("authKey", authKey); put("id", id); put("device", device)
        }).jsonObject.str("authKey") ?: throw AccountException.Service()

    fun syncAddons(authKey: String, changes: List<AddonChange>): List<AccountAddon> {
        val result = envelope(config.kleerApi + "addons/sync", buildJsonObject {
            put("authKey", authKey)
            put("changes", JsonArray(changes.map { c -> buildJsonObject {
                put("key", c.key); c.descriptor?.let { put("descriptor", it) }
                put("enabled", c.enabled); put("removed", c.removed); put("position", c.position); put("mtime", c.mtime)
            } }))
        }).jsonObject
        return result["addons"]?.jsonArray.orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { a ->
            AccountAddon(a.str("key") ?: return@mapNotNull null, a["descriptor"] as? JsonObject ?: return@mapNotNull null,
                a["enabled"]?.jsonPrimitive?.booleanOrNull ?: true, a["position"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                a["mtime"]?.jsonPrimitive?.longOrNull ?: 0L)
        }
    }

    fun unsentLibraryIds(authKey: String, mtimes: Map<String, Long>): List<String> =
        envelope(config.kleerApi + "library/unsent", buildJsonObject {
            put("authKey", authKey); put("mtimes", JsonObject(mtimes.mapValues { JsonPrimitive(it.value) }))
        }).jsonObject["unsent"]?.jsonArray.orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }

    fun startTvSignIn(): TvSignInStart {
        val r = envelope(config.kleerApi + "tv/start", JsonObject(emptyMap())).jsonObject
        return TvSignInStart(r.str("code") ?: throw AccountException.Service(), r.str("pollSecret") ?: throw AccountException.Service(),
            r.str("url") ?: throw AccountException.Service(), r["expiresInSeconds"]?.jsonPrimitive?.intOrNull ?: 600)
    }

    /** The one-time sign-in token once a phone approved, or null while still waiting. */
    fun pollTvSignIn(start: TvSignInStart): String? {
        val r = envelope(config.kleerApi + "tv/poll", buildJsonObject {
            put("code", start.code); put("pollSecret", start.pollSecret)
        }).jsonObject
        return if (r["approved"]?.jsonPrimitive?.booleanOrNull == true) r.str("token") else null
    }

    fun approveTvSignIn(authKey: String, code: String) {
        envelope(config.kleerApi + "tv/approve", buildJsonObject { put("authKey", authKey); put("code", code) })
    }

    /** Signs in to Stremio once to read the library; only the resulting key is passed on, never stored. */
    fun stremioKey(email: String, password: String): String {
        val (_, json) = call(STREMIO_LOGIN, buildJsonObject {
            put("type", "Auth"); put("email", email.trim()); put("password", password); put("facebook", false)
        })
        return ((json as? JsonObject)?.get("result") as? JsonObject)?.str("authKey") ?: throw AccountException.StremioRefused()
    }

    fun importFromStremio(authKey: String, stremioKey: String): Pair<Int, Int> {
        val r = envelope(config.kleerApi + "stremio/import", buildJsonObject {
            put("authKey", authKey); put("stremioAuthKey", stremioKey)
        }).jsonObject
        return (r["libraryItems"]?.jsonPrimitive?.intOrNull ?: 0) to (r["addons"]?.jsonPrimitive?.intOrNull ?: 0)
    }

    companion object {
        const val STREMIO_LOGIN = "https://api.strem.io/api/login"
    }
}

private fun JsonObject.str(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull
