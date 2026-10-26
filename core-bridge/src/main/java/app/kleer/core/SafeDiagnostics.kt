package app.kleer.core

/** Diagnostics deliberately cannot accept exception, URL, request body, or arbitrary message values. */
class SafeDiagnostics(private val sink: (String) -> Unit = {}) {
    fun record(operation: CoreOperation, category: CoreErrorCategory) = sink("core.${operation.name.lowercase()}.${category.name.lowercase()}")
    companion object {
        private val urls = Regex("(?i)(?:https?|stremio)://[^\\s<>]+")
        private val entities = Regex("&(#x[0-9a-fA-F]{1,6}|#[0-9]{1,7}|amp|apos|quot|lt|gt|nbsp);")
        fun displayText(value: String): String = decodeEntities(urls.replace(value, "[private address]"))
            .replace(Regex("[\\p{Cc}&&[^\\n\\t]]"), "").take(2000)
        /** Addon metadata sometimes carries HTML entities ("O&apos;Bannon"); show the characters they stand for. */
        private fun decodeEntities(value: String): String = if ('&' !in value) value else entities.replace(value) { match ->
            when (val name = match.groupValues[1]) {
                "amp" -> "&"; "apos" -> "'"; "quot" -> "\""; "lt" -> "<"; "gt" -> ">"; "nbsp" -> "\u00A0"
                else -> {
                    val code = if (name.startsWith("#x")) name.drop(2).toIntOrNull(16) else name.drop(1).toIntOrNull()
                    code?.takeIf { it in 0x20..0x10FFFF && it !in 0xD800..0xDFFF }?.let { String(Character.toChars(it)) } ?: match.value
                }
            }
        }
    }
}
