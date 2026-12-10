package app.kleer.ui

/**
 * Where Back from a feature page (`feature:<id>`) goes: the pane it was opened from. A title page also keeps which
 * title it showed, its TV visit (so its saved focus and scroll come back) and the titles behind it, because the page
 * may have opened other titles in between. From the root it keeps the section, which a cast search from a title the
 * page opened changes to Search. Saved as text in the shell's saved state.
 */
internal class FeatureReturn(val pane: String, val type: String? = null, val id: String? = null, val visit: Int? = null,
    val titleOrigin: String? = null, val titleTrail: List<String> = emptyList(), val section: String? = null) {
    fun encode(): String = listOf(pane, type.orEmpty(), id.orEmpty(), visit?.toString().orEmpty(), titleOrigin.orEmpty(),
        titleTrail.joinToString(TRAIL), section.orEmpty()).joinToString(FIELD)

    companion object {
        private const val FIELD = "\u001f"
        private const val TRAIL = "\u001e"
        fun decode(text: String): FeatureReturn {
            val parts = text.split(FIELD)
            return FeatureReturn(parts[0], parts.getOrNull(1)?.ifEmpty { null }, parts.getOrNull(2)?.ifEmpty { null },
                parts.getOrNull(3)?.toIntOrNull(), parts.getOrNull(4)?.ifEmpty { null },
                parts.getOrNull(5)?.takeIf { it.isNotEmpty() }?.split(TRAIL).orEmpty(), parts.getOrNull(6)?.ifEmpty { null })
        }
    }
}
