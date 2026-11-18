package app.kleer.browse

import app.kleer.playback.ViewerLanguages
import app.kleer.playback.samePlaybackLanguage
import java.util.Locale

/**
 * The languages a release says it carries, as ISO 639-1 codes, and whether it claims several without naming them
 * ("MULTi", "Dual Audio"). Empty for the ordinary release that says nothing: that one is taken to be the title as
 * it was made.
 */
data class ReleaseLanguages(val declared: Set<String> = emptySet(), val multi: Boolean = false)

/** Flags as Torrentio and Comet print them for a release's languages, by country code. */
private val flagLanguages = mapOf(
    "GB" to "en", "US" to "en", "AU" to "en", "JP" to "ja", "KR" to "ko", "CN" to "zh", "TW" to "zh", "HK" to "zh",
    "FR" to "fr", "DE" to "de", "IT" to "it", "ES" to "es", "MX" to "es", "AR" to "es", "PT" to "pt", "BR" to "pt",
    "RU" to "ru", "UA" to "uk", "PL" to "pl", "NL" to "nl", "SE" to "sv", "NO" to "no", "DK" to "da", "FI" to "fi",
    "TR" to "tr", "GR" to "el", "CZ" to "cs", "SK" to "sk", "HU" to "hu", "RO" to "ro", "BG" to "bg", "HR" to "hr",
    "RS" to "sr", "SI" to "sl", "LT" to "lt", "LV" to "lv", "EE" to "et", "IN" to "hi", "PK" to "ur", "BD" to "bn",
    "TH" to "th", "VN" to "vi", "ID" to "id", "MY" to "ms", "PH" to "tl", "SA" to "ar", "AE" to "ar", "EG" to "ar",
    "IL" to "he", "IR" to "fa")

/** Words release names use for a language. Three-letter codes are kept to the ones that are rarely anything else. */
private val wordLanguages: Map<String, String> = buildMap {
    fun add(language: String, vararg words: String) = words.forEach { put(it, language) }
    add("en", "english", "eng")
    add("ja", "japanese", "jpn", "jap")
    add("ko", "korean", "kor", "korsub")
    add("zh", "chinese", "mandarin", "cantonese", "chs", "cht")
    add("fr", "french", "truefrench", "vostfr", "subfrench", "vff", "vfq", "vfi", "vf2")
    add("de", "german", "deutsch", "ger")
    add("it", "italian", "italiano", "ita")
    add("es", "spanish", "castellano", "espanol", "español", "latino", "esp", "subtitulado")
    add("pt", "portuguese", "dublado", "legendado")
    add("ru", "russian", "rus")
    add("uk", "ukrainian")
    add("pl", "polish", "lektor", "pldub")
    add("nl", "dutch", "flemish")
    add("sv", "swedish"); add("no", "norwegian"); add("da", "danish"); add("fi", "finnish")
    add("tr", "turkish"); add("el", "greek"); add("cs", "czech"); add("hu", "hungarian"); add("ro", "romanian")
    add("hi", "hindi", "hin"); add("ta", "tamil"); add("te", "telugu"); add("ml", "malayalam"); add("kn", "kannada")
    add("bn", "bengali"); add("pa", "punjabi"); add("mr", "marathi"); add("ur", "urdu")
    add("ar", "arabic"); add("he", "hebrew"); add("fa", "persian", "farsi")
    add("th", "thai"); add("vi", "vietnamese"); add("id", "indonesian")
}

private val flagPattern = Regex("""[\x{1F1E6}-\x{1F1FF}]{2}""")
private val wordPattern = Regex("""(?<![\p{L}\p{N}])(?:""" + wordLanguages.keys.sortedByDescending { it.length }.joinToString("|") +
    """)(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
private val multiPattern = Regex("""(?<![\p{L}\p{N}])(?:multi|dual|dubbed|dub)(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
/**
 * Where a release name stops being the title: the year, the season or episode, or the resolution. A language word
 * counts only behind it, so "The French Dispatch" and "The Italian Job" are not read as dubs of themselves.
 */
private val namePattern = Regex("""(?<![\p{L}\p{N}])(?:(?:19|20)\d{2}|S\d{1,2}(?:E\d{1,3})?|\d{1,2}x\d{2,3}|""" +
    """(?:season|saison|staffel|stagione|temporada|temp|sezon|seizoen|series)[\s._-]*\d{1,2}|\d{3,4}p|4k|uhd)(?![\p{L}\p{N}])""",
    RegexOption.IGNORE_CASE)
/** A line an addon writes about the languages itself: flags, "🌐 English, Japanese", "Audio: Japanese". */
private val languageLinePattern = Regex("""[\x{1F1E6}-\x{1F1FF}\x{1F310}\x{1F30D}\x{1F30E}\x{1F30F}\x{1F5E3}]|\b(?:languages?|audio|lang)\s*:""",
    RegexOption.IGNORE_CASE)

/** The language a script belongs to, for release names written in it: a title in kana is a Japanese release. */
private fun scriptLanguage(text: String): String? {
    var han = false
    for (char in text) when (Character.UnicodeScript.of(char.code)) {
        Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> return "ja"
        Character.UnicodeScript.HANGUL -> return "ko"
        Character.UnicodeScript.CYRILLIC -> return "ru"
        Character.UnicodeScript.THAI -> return "th"
        Character.UnicodeScript.ARABIC -> return "ar"
        Character.UnicodeScript.HEBREW -> return "he"
        Character.UnicodeScript.DEVANAGARI -> return "hi"
        Character.UnicodeScript.GREEK -> return "el"
        Character.UnicodeScript.HAN -> han = true
        else -> Unit
    }
    return if (han) "zh" else null
}

/**
 * Reads the languages out of a stream's name, description and file name. Flags count wherever they stand. Language
 * words count behind the title part of a release name, or anywhere on a line the addon writes about languages; the
 * script a release name is written in counts too.
 */
internal fun parseReleaseLanguages(text: String): ReleaseLanguages {
    if (text.isBlank()) return ReleaseLanguages()
    val declared = LinkedHashSet<String>()
    var multi = false
    flagPattern.findAll(text).forEach { flag ->
        val country = String(charArrayOf('A' + (flag.value.codePointAt(0) - 0x1F1E6), 'A' + (flag.value.codePointAt(2) - 0x1F1E6)))
        flagLanguages[country]?.let(declared::add)
    }
    for (raw in text.lines()) {
        val line = raw.replace('_', ' ')
        val name = namePattern.find(line)
        val aboutLanguages = languageLinePattern.containsMatchIn(line)
        if (name == null && !aboutLanguages) continue
        if (name != null) scriptLanguage(line)?.let(declared::add)
        val scanned = if (aboutLanguages) line else line.substring(name!!.range.first)
        wordPattern.findAll(scanned).forEach { word -> wordLanguages[word.value.lowercase(Locale.ROOT)]?.let(declared::add) }
        // "MULTi" and "Dual Audio" are not words of titles to speak of, so the whole line counts.
        if (multiPattern.containsMatchIn(line)) multi = true
    }
    return ReleaseLanguages(declared, multi)
}

/** The languages a title was made in, from the production countries its catalog lists ("United States, Japan"). */
private val countryLanguages: List<Pair<String, List<String>>> = listOf(
    "united states" to listOf("en"), "usa" to listOf("en"), "united kingdom" to listOf("en"), "australia" to listOf("en"),
    "ireland" to listOf("en"), "new zealand" to listOf("en"), "canada" to listOf("en", "fr"),
    "japan" to listOf("ja"), "korea" to listOf("ko"), "china" to listOf("zh"), "hong kong" to listOf("zh"), "taiwan" to listOf("zh"),
    "france" to listOf("fr"), "belgium" to listOf("fr", "nl"), "germany" to listOf("de"), "austria" to listOf("de"),
    "switzerland" to listOf("de", "fr", "it"), "italy" to listOf("it"), "spain" to listOf("es"), "mexico" to listOf("es"),
    "argentina" to listOf("es"), "colombia" to listOf("es"), "chile" to listOf("es"), "brazil" to listOf("pt"),
    "portugal" to listOf("pt"), "russia" to listOf("ru"), "soviet" to listOf("ru"), "ukraine" to listOf("uk", "ru"),
    "poland" to listOf("pl"), "netherlands" to listOf("nl"), "sweden" to listOf("sv"), "norway" to listOf("no"),
    "denmark" to listOf("da"), "finland" to listOf("fi"), "turkey" to listOf("tr"), "türkiye" to listOf("tr"),
    "greece" to listOf("el"), "czech" to listOf("cs"), "hungary" to listOf("hu"), "romania" to listOf("ro"),
    "india" to listOf("hi", "ta", "te", "ml", "kn", "bn", "pa", "mr"), "pakistan" to listOf("ur"), "thailand" to listOf("th"),
    "vietnam" to listOf("vi"), "indonesia" to listOf("id"), "israel" to listOf("he"), "iran" to listOf("fa"),
    "egypt" to listOf("ar"), "saudi" to listOf("ar"), "lebanon" to listOf("ar"), "morocco" to listOf("ar"))

internal fun titleLanguages(country: String?): Set<String> {
    val text = country?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return emptySet()
    return countryLanguages.filter { it.first in text }.flatMapTo(LinkedHashSet()) { it.second }
}

/**
 * The languages a release may be in without being held against it: the viewer's own ([ViewerLanguages]) and the ones
 * the title was made in ([country], as its catalog names it). Empty when the viewer's language is not known; then no
 * release is judged by its language at all.
 */
internal fun wantedLanguages(country: String? = null, viewer: List<String> = ViewerLanguages.current()): Set<String> {
    val own = viewer.mapNotNullTo(LinkedHashSet()) { tag -> knownLanguages.firstOrNull { samePlaybackLanguage(it, tag) } }
    return if (own.isEmpty()) emptySet() else own + titleLanguages(country)
}
private val knownLanguages: Set<String> by lazy { (wordLanguages.values + flagLanguages.values).toSet() }

/**
 * Languages most of the sources on offer declare. A film made in Korean is "KOREAN" on nearly every release, and that
 * is the title itself, not a version made for another market; so is a word of the title that happens to be a language.
 */
internal fun commonLanguages(sources: List<StreamQuality>): Set<String> {
    if (sources.isEmpty()) return emptySet()
    val counts = HashMap<String, Int>()
    sources.forEach { quality -> quality.languages.forEach { counts.merge(it, 1, Int::plus) } }
    return counts.filterValues { it * 2 > sources.size }.keys
}

/**
 * True for a release made for another market: it names its languages, none of them is [accepted], and it does not
 * claim to carry several. Such a release may be a dub, or the original sound under subtitles nobody asked for, some
 * of them part of the picture.
 */
internal fun foreignRelease(quality: StreamQuality, accepted: Set<String>): Boolean =
    accepted.isNotEmpty() && quality.languages.isNotEmpty() && !quality.multiLanguage && quality.languages.none { it in accepted }

/** "Japanese", "Japanese, Korean": what a foreign release says it is, for its badge. */
internal fun languageLabel(languages: Set<String>, locale: Locale = Locale.getDefault()): String? {
    val names = languages.take(2).map { code -> Locale.forLanguageTag(code).getDisplayLanguage(locale).takeIf { it.isNotBlank() && it != code } ?: code.uppercase(Locale.ROOT) }
    return names.joinToString(", ").ifEmpty { null }
}
