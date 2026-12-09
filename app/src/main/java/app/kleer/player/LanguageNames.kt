package app.kleer.player

import app.kleer.playback.PlaybackTrack
import java.util.Locale

/** One row in the audio or subtitle list: a human name, plus the track it selects. */
internal data class TrackRow(val track: PlaybackTrack, val title: String)

/**
 * Turns the raw tags that containers carry ("ger", "pob", "pt-BR", "eng") into names a viewer reads
 * ("German", "Portuguese (Brazil)", "English"). Everything is pure Java so it is unit-testable off device.
 */
internal object LanguageNames {
    /** ISO 639-2/B codes that differ from the /T codes java.util.Locale reports. */
    private val bibliographic = mapOf(
        "alb" to "sq", "arm" to "hy", "baq" to "eu", "bur" to "my", "chi" to "zh", "cze" to "cs", "dut" to "nl",
        "fre" to "fr", "geo" to "ka", "ger" to "de", "gre" to "el", "ice" to "is", "mac" to "mk", "mao" to "mi",
        "may" to "ms", "per" to "fa", "rum" to "ro", "slo" to "sk", "tib" to "bo", "wel" to "cy",
    )

    /** Non-standard but ubiquitous tags from subtitle providers. */
    private val aliases = mapOf("pob" to "pt-BR", "pb" to "pt-BR", "zht" to "zh-Hant", "zhs" to "zh-Hans", "esl" to "es-419")

    private val genericTrack = Regex("(?i)track\\s*\\d+")

    private val tagShape = Regex("[a-z]{2,3}(-[a-z0-9]{2,8})*")

    private val twoLetter: Set<String> by lazy { Locale.getISOLanguages().toSet() }

    private val threeToTwo: Map<String, String> by lazy {
        buildMap {
            for (code in Locale.getISOLanguages()) {
                runCatching { Locale.forLanguageTag(code).isO3Language }.getOrNull()?.takeIf { it.isNotEmpty() }
                    ?.let { put(it, code) }
            }
            putAll(bibliographic)
        }
    }

    /** The localized language name for a tag or code, or null when [code] is not a language. */
    fun languageName(code: String?, display: Locale = Locale.getDefault()): String? {
        if (code == null || code.length > 35) return null
        val normalized = code.trim().replace('_', '-').lowercase(Locale.ROOT)
        if (!tagShape.matches(normalized)) return null
        val tag = aliases[normalized] ?: run {
            val parts = normalized.split('-')
            val language = when (parts[0].length) {
                2 -> parts[0].takeIf { it in twoLetter }
                3 -> threeToTwo[parts[0]]
                else -> null
            } ?: return null
            (listOf(language) + parts.drop(1)).joinToString("-")
        }
        val locale = Locale.forLanguageTag(tag)
        val text = if (locale.country.isEmpty() && locale.script.isEmpty() && locale.variant.isEmpty())
            locale.getDisplayLanguage(display) else locale.getDisplayName(display)
        if (text.isBlank() || text.equals(tag, ignoreCase = true)) return null
        return text.replaceFirstChar { it.titlecase(display) }
    }

    /** ISO 639 codes that mean "no usable language": undetermined, unknown, multiple, uncoded, no linguistic content. */
    private val unknownCodes = setOf("und", "unk", "unknown", "mul", "mis", "zxx", "qaa")

    private fun isUnknown(code: String?): Boolean = code != null && code.trim().lowercase(Locale.ROOT) in unknownCodes

    private fun unknownName(index: Int) = "Unknown language · Track ${index + 1}"

    /** Title for one track before duplicate handling. */
    private fun baseName(track: PlaybackTrack, index: Int, display: Locale): String {
        languageName(track.language, display)?.let { return it }
        val label = track.label.trim()
        if (isUnknown(label) || (label.isEmpty() && isUnknown(track.language))) return unknownName(index)
        if (label.isEmpty()) return "Track ${index + 1}"
        // A bare code such as "ger" is a tag, a word such as "English" is already a name.
        return languageName(label, display)?.takeIf { label.length <= 3 || label.contains('-') || label.contains('_') } ?: label
    }

    /** Whatever the container label says beyond the language itself ("5.1", "Commentary", "AC3 5.1"). */
    private fun extra(track: PlaybackTrack, name: String): String? {
        val label = track.label.trim()
        if (label.isEmpty() || label.equals(name, ignoreCase = true) || label.equals(track.language?.trim(), ignoreCase = true)) return null
        if (languageName(label) != null && label.length <= 3) return null
        if (isUnknown(label) || genericTrack.matches(label)) return null
        val trimmed = label.replace(name, "", ignoreCase = true).trim(' ', '-', '·', '(', ')', ':', ',', '_')
        // Trimming the brackets a name sat in must not take half of a pair that belongs to the rest: "Addon (2)".
        val withoutName = when {
            trimmed.count { it == '(' } > trimmed.count { it == ')' } -> "$trimmed)"
            trimmed.count { it == ')' } > trimmed.count { it == '(' } -> "($trimmed"
            else -> trimmed
        }
        return withoutName.takeIf { it.isNotEmpty() && !it.equals(track.language, ignoreCase = true) && languageName(it) == null }
    }

    /**
     * Rows for a track list. Tracks that resolve to the same name are told apart by channel/codec/role text from
     * their label when that text differs (one of them may have none), and otherwise numbered ("German", "German 2").
     */
    fun rows(tracks: List<PlaybackTrack>, display: Locale = Locale.getDefault()): List<TrackRow> {
        val names = tracks.mapIndexed { index, track -> baseName(track, index, display) }
        val seen = HashMap<String, Int>()
        return tracks.mapIndexed { index, track ->
            val name = names[index]
            val group = names.indices.filter { names[it] == name }
            val title = if (group.size < 2) extra(track, name)?.let { "$name · $it" } ?: name else {
                val extras = group.map { extra(tracks[it], name) }
                // One plain track beside one marked "SDH" (or "Forced") is told apart by that mark alone: "English" and
                // "English · SDH", not "English" and "English 2" (issue #52).
                if (extras.toSet().size == extras.size) extras[group.indexOf(index)]?.let { "$name · $it" } ?: name
                else {
                    val ordinal = (seen[name] ?: 0) + 1
                    seen[name] = ordinal
                    if (ordinal == 1) name else "$name $ordinal"
                }
            }
            TrackRow(track, title)
        }
    }
}
