package app.kleer.core

/** Diagnostics deliberately cannot accept exception, URL, request body, or arbitrary message values. */
class SafeDiagnostics(private val sink: (String) -> Unit = {}) {
    fun record(operation: CoreOperation, category: CoreErrorCategory) = sink("core.${operation.name.lowercase()}.${category.name.lowercase()}")
    companion object {
        private val urls = Regex("(?i)(?:https?|stremio)://[^\\s<>]+")
        fun displayText(value: String): String = urls.replace(value, "[private address]")
            .replace(Regex("[\\p{Cc}&&[^\\n\\t]]"), "").take(2000)
    }
}
