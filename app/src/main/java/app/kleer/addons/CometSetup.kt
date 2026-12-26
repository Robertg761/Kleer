package app.kleer.addons

import app.kleer.core.AddonInfo
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

/**
 * Builds a Comet manifest link that uses Real-Debrid. The link carries the Real-Debrid API token, so it
 * is handled like any other configured manifest link: never logged, persisted outside the core, or shown.
 */
object CometSetup {
    /** The public Comet instance; Comet's own configure page (Configure in browser) can point elsewhere. */
    const val DEFAULT_INSTANCE = "https://comet.elfhosted.com"
    /** Where a signed-in Real-Debrid user finds their private API token. */
    const val TOKEN_PAGE = "https://real-debrid.com/apitoken"

    private val tokenShape = Regex("[A-Za-z0-9]{20,100}")

    /** Real-Debrid API tokens are plain alphanumeric strings. Returns null for anything else. */
    fun normalizeToken(input: String): String? = input.trim().takeIf { tokenShape.matches(it) }

    /**
     * Comet reads `/{base64(JSON)}/manifest.json` with standard Base64. A '/' in the encoded text would
     * split the path, so whitespace (ignored by JSON) shifts the encoding until none remains.
     */
    fun manifestUrl(token: String, instance: String = DEFAULT_INSTANCE): String {
        val key = requireNotNull(normalizeToken(token)) { "Not a Real-Debrid API token." }
        val encoder = Base64.getEncoder()
        for (padding in 0..8) {
            val json = "{" + " ".repeat(padding) +
                "\"debridServices\":[{\"service\":\"realdebrid\",\"apiKey\":\"$key\"}],\"enableTorrent\":false," +
                "\"cachedOnly\":false,\"removeTrash\":true}"
            val encoded = encoder.encodeToString(json.toByteArray(Charsets.UTF_8))
            if ('/' !in encoded) return instance.trimEnd('/') + "/" + encoded + "/manifest.json"
        }
        error("Could not encode the Comet configuration.")
    }

    fun isComet(addon: AddonInfo): Boolean =
        addon.manifestId.contains("comet", ignoreCase = true) || addon.name.startsWith("Comet", ignoreCase = true)
}

sealed interface RealDebridAccount {
    data class Valid(val username: String) : RealDebridAccount { override fun toString() = "Valid([private])" }
    data object Rejected : RealDebridAccount
    data object Unreachable : RealDebridAccount
}

/** Confirms a token with Real-Debrid before Kleer builds a Comet link from it. Blocking; call off the main thread. */
fun interface RealDebridVerifier {
    fun verify(token: String): RealDebridAccount

    companion object {
        val Network = RealDebridVerifier { token ->
            try {
                val connection = URL("https://api.real-debrid.com/rest/1.0/user").openConnection() as HttpURLConnection
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 15_000; connection.readTimeout = 15_000
                connection.setRequestProperty("Authorization", "Bearer $token")
                try {
                    when (connection.responseCode) {
                        200 -> {
                            val body = connection.inputStream.bufferedReader().use { it.readText() }
                            val name = Regex("\"username\"\\s*:\\s*\"([^\"]{1,80})\"").find(body)?.groupValues?.get(1)
                            RealDebridAccount.Valid(name ?: "your account")
                        }
                        401, 403 -> RealDebridAccount.Rejected
                        else -> RealDebridAccount.Unreachable
                    }
                } finally { connection.disconnect() }
            } catch (_: Exception) { RealDebridAccount.Unreachable }
        }
    }
}

/** The steps behind "Connect Real-Debrid": check the token, install Comet, retire older Comet links. */
class CometSetupFlow(
    private val verifier: RealDebridVerifier,
    private val installed: () -> List<AddonInfo>,
    /** Previews and installs a manifest link through the core. True when the core accepted it. */
    private val install: suspend (String) -> Boolean,
    private val remove: suspend (String) -> Unit,
    private val enable: suspend (String) -> Boolean,
    private val instance: String = CometSetup.DEFAULT_INSTANCE,
) {
    /** A phone can supply a link, but only the viewer in Kleer can accept its preview. */
    suspend fun submit(submission: PhoneSubmission, review: (String) -> Unit): HandoffReply {
        if (submission.token.isNotBlank()) {
            if (submission.link.isNotBlank()) return HandoffReply(false, "Choose either Real-Debrid or a setup link.")
            return connectToken(submission.token)
        }
        val request = try { InstallLinkParser().parse(submission.link) } catch (_: IllegalArgumentException) {
            return HandoffReply(false, InstallLinkParser.NOT_A_SETUP_LINK)
        }
        review(request.transportUrl)
        return HandoffReply(true, "Link sent. Review the addon in Kleer and choose Install.")
    }

    suspend fun connectToken(input: String): HandoffReply {
        val token = CometSetup.normalizeToken(input)
            ?: return HandoffReply(false, "That doesn't look like a Real-Debrid API token. Copy it again from real-debrid.com/apitoken.")
        val account = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { verifier.verify(token) }
        val username = when (account) {
            is RealDebridAccount.Valid -> account.username
            RealDebridAccount.Rejected -> return HandoffReply(false, "Real-Debrid didn't accept that token. Copy it again from real-debrid.com/apitoken.")
            RealDebridAccount.Unreachable -> return HandoffReply(false, "Kleer couldn’t reach Real-Debrid. Check your connection and try again.")
        }
        val url = CometSetup.manifestUrl(token, instance)
        val identity = InstallLinkParser().parse(url).identity
        val existing = installed().firstOrNull { it.key == identity }
        if (existing != null) {
            if (!existing.enabled && !enable(existing.key)) return HandoffReply(false, "Comet is turned off. Enable it in Manage addons and try again.")
        } else if (!install(url)) return HandoffReply(false, "Real-Debrid is fine, but Comet couldn't be added right now. Try again in a minute.")
        installed().filter { CometSetup.isComet(it) && it.key != identity }.forEach { remove(it.key) }
        return HandoffReply(true, "Comet is ready in Kleer with Real-Debrid ($username).")
    }
}
