package app.kleer.features

import java.net.URLDecoder
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Where "Your Real-Debrid files" finds the viewer's Real-Debrid API token. Only shapes that can be read with
 * certainty are accepted: the Comet configuration Kleer builds itself (`/{base64 JSON}/…` with a `debridServices`
 * entry whose `service` is `realdebrid`, or Comet's older `debridService`/`debridApiKey` pair) and Torrentio-style
 * option paths (`/…|realdebrid=<key>|…/`). Anything else is ignored. The token is never logged.
 */
internal object RealDebridKey {
    /** The name the pasted token is kept under in [SecretStore]. */
    const val SECRET = "real-debrid-token"
    private val tokenShape = Regex("[A-Za-z0-9]{20,100}")

    fun normalize(input: String?): String? = input?.trim()?.takeIf { tokenShape.matches(it) }

    /** The token carried by one addon's configuration link (a manifest or configure URL), or null. */
    fun fromAddonUrl(url: String): String? {
        val path = url.substringAfter("://", "").substringAfter('/', "").substringBefore('?').substringBefore('#')
        for (segment in path.split('/')) {
            if (segment.isEmpty()) continue
            fromTorrentioOptions(segment)?.let { return it }
            fromCometConfig(segment)?.let { return it }
        }
        return null
    }

    /** The first token found among installed addons' configuration links, in the order given. */
    fun discover(addonUrls: List<String>): String? = addonUrls.firstNotNullOfOrNull { fromAddonUrl(it) }

    private fun fromTorrentioOptions(segment: String): String? {
        val decoded = runCatching { URLDecoder.decode(segment, "UTF-8") }.getOrNull() ?: return null
        if ('=' !in decoded) return null
        return decoded.split('|').firstNotNullOfOrNull { option ->
            val name = option.substringBefore('=', "")
            if (name.equals("realdebrid", ignoreCase = true)) normalize(option.substringAfter('=')) else null
        }
    }

    private fun fromCometConfig(segment: String): String? {
        if (segment.length < 16) return null
        val bytes = runCatching { Base64.getDecoder().decode(segment) }.recoverCatching { Base64.getUrlDecoder().decode(segment) }
            .getOrNull() ?: return null
        val config = runCatching { Json.parseToJsonElement(String(bytes, Charsets.UTF_8)) as? JsonObject }.getOrNull() ?: return null
        (config["debridServices"] as? JsonArray)?.forEach { entry ->
            val service = entry as? JsonObject ?: return@forEach
            if ((service["service"] as? JsonPrimitive)?.content.equals("realdebrid", ignoreCase = true))
                normalize((service["apiKey"] as? JsonPrimitive)?.content)?.let { return it }
        }
        if ((config["debridService"] as? JsonPrimitive)?.content.equals("realdebrid", ignoreCase = true))
            return normalize((config["debridApiKey"] as? JsonPrimitive)?.content)
        return null
    }

    /** The token as the screen may show it: its last 4 characters. */
    fun masked(token: String): String = "•••• " + token.takeLast(4)
}
