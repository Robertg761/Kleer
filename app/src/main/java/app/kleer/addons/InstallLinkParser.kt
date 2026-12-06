package app.kleer.addons

import java.net.URI
import java.security.MessageDigest

/** Transient credential-bearing input. Never put this object in saved state or diagnostics. */
class InstallRequest internal constructor(val transportUrl: String) {
    val identity: String = MessageDigest.getInstance("SHA-256").digest(transportUrl.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    override fun toString() = "InstallRequest([private])"
}

class InstallLinkParser {
    companion object {
        /** Why a paste was refused, in the viewer's words; never echoes the paste itself. */
        const val NOT_A_SETUP_LINK = "That isn't an addon setup link. Copy the link again from the addon's website."
    }
    fun parse(input: String): InstallRequest {
        val error = NOT_A_SETUP_LINK
        try {
            val trimmed = input.trim()
            val normalized = if (trimmed.startsWith("stremio://", ignoreCase = true))
                "https://" + trimmed.substring("stremio://".length) else trimmed
            val uri = URI(normalized)
            require(uri.scheme?.lowercase() in listOf("http", "https"))
            require(!uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.rawFragment == null)
            require(uri.port in -1..65535 && uri.port != 0)
            require(uri.rawPath?.endsWith("/manifest.json") == true)
            require(!normalized.any { it.isISOControl() })
            // URI.toASCIIString only encodes literal Unicode; it never decodes opaque path/config bytes.
            val ascii = uri.toASCIIString()
            return InstallRequest(uri.scheme.lowercase() + ascii.substring(uri.scheme.length))
        } catch (_: Exception) {
            throw IllegalArgumentException(error)
        }
    }
}
