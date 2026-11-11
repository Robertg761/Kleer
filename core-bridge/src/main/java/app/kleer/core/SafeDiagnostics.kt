package app.kleer.core

/** Diagnostics deliberately cannot accept exception, URL, request body, or arbitrary message values. */
class SafeDiagnostics(private val sink: (String) -> Unit = {}) {
    fun record(operation: CoreOperation, category: CoreErrorCategory) = sink("core.${operation.name.lowercase()}.${category.name.lowercase()}")
    companion object {
        private val urls = Regex("(?i)(?:https?|stremio)://[^\\s<>]+")
        private val entities = Regex("&(#x[0-9a-fA-F]{1,6}|#[0-9]{1,7}|amp|apos|quot|lt|gt|nbsp);")
        private val controls = Regex("[\\p{Cc}&&[^\\n\\t]]")
        /**
         * Text safe to show: addresses hidden, HTML entities decoded, control characters dropped, 2000 characters at
         * most. Nearly every title and synopsis has none of those, and this runs for each of the thousands of them
         * in a snapshot, so plain text is passed through without touching a regular expression.
         */
        fun displayText(value: String): String = if (isPlain(value)) value.take(2000)
            else decodeEntities(urls.replace(value, "[private address]")).replace(controls, "").take(2000)
        /** Nothing [displayText] would change: no address, no entity, no control character other than a line break or tab. */
        private fun isPlain(value: String): Boolean {
            for (index in value.indices) {
                val c = value[index]
                if (c == '&' || (c < ' ' && c != '\n' && c != '\t') || c in '\u007f'..'\u009f') return false
                if (c == ':' && value.startsWith("://", index)) return false
            }
            return true
        }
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
