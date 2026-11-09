package app.kleer.playback

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.text.Normalizer
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

/** Text subtitle formats that Media3's default parsers handle without a container. */
internal enum class SubtitleFormat(val mimeType: String) {
    SUBRIP("application/x-subrip"),
    WEBVTT("text/vtt"),
    SSA("text/x-ssa"),
    TTML("application/ttml+xml"),
}

/** Decoded, parser-ready subtitle bytes. Text formats are always re-encoded as UTF-8. */
internal class DecodedSubtitle(val bytes: ByteArray, val format: SubtitleFormat) {
    override fun toString() = "DecodedSubtitle(${format.name}, ${bytes.size} bytes)"
}

internal class SubtitlePayloadException(message: String) : IOException(message)

/** Downloaded bytes (possibly gzip/zip) are bounded before and after decompression. */
internal const val MAX_SUBTITLE_DOWNLOAD_BYTES = 8 * 1024 * 1024
internal const val MAX_SUBTITLE_TEXT_BYTES = 16 * 1024 * 1024

/**
 * Turns an addon subtitle payload into bytes a Media3 subtitle parser accepts. Addon URLs often have
 * no extension, payloads may be gzip/zip compressed, and older SRT files are rarely UTF-8, so the
 * format and charset are decided from the content first and from transport hints only as a fallback.
 */
internal fun decodeSubtitlePayload(raw: ByteArray, urlPath: String? = null, contentType: String? = null,
    language: String? = null): DecodedSubtitle {
    val unwrapped = unwrapSubtitleArchive(raw)
    // TTML declares its own encoding in the XML prolog; leave its bytes untouched.
    if (looksLikeXml(unwrapped)) {
        if (isTtml(unwrapped)) return DecodedSubtitle(unwrapped, SubtitleFormat.TTML)
        throw SubtitlePayloadException("Unsupported XML subtitle")
    }
    val text = decodeSubtitleText(unwrapped, contentType, language).removePrefix("\uFEFF")
    val format = sniffSubtitleFormat(text) ?: formatFromHints(urlPath, contentType)
        ?: throw SubtitlePayloadException("Unrecognized subtitle format")
    val normalized = when (format) {
        SubtitleFormat.SUBRIP -> microDvdToSubRip(text) ?: normalizeSubRip(text)
        else -> text
    }
    return DecodedSubtitle(normalized.toByteArray(Charsets.UTF_8), format)
}

internal fun unwrapSubtitleArchive(raw: ByteArray): ByteArray = when {
    raw.size >= 2 && raw[0] == 0x1f.toByte() && raw[1] == 0x8b.toByte() ->
        GZIPInputStream(ByteArrayInputStream(raw)).use { readBounded(it, MAX_SUBTITLE_TEXT_BYTES) }
    raw.size >= 4 && raw[0] == 'P'.code.toByte() && raw[1] == 'K'.code.toByte() && raw[2] == 3.toByte() && raw[3] == 4.toByte() ->
        unzipFirstSubtitle(raw)
    else -> raw
}

private val subtitleEntryPreference = listOf("srt", "vtt", "ass", "ssa", "ttml", "dfxp", "xml", "sub", "txt")

private fun unzipFirstSubtitle(raw: ByteArray): ByteArray {
    var best: Pair<Int, ByteArray>? = null
    // Entry names are often in an OEM code page without the UTF-8 flag; ISO-8859-1 decodes any byte.
    ZipInputStream(ByteArrayInputStream(raw), Charsets.ISO_8859_1).use { zip ->
        var entries = 0
        while (true) {
            val entry = try { zip.nextEntry } catch (_: IllegalArgumentException) { throw SubtitlePayloadException("Unreadable archive") }
                ?: break
            if (++entries > 64) break
            if (entry.isDirectory) continue
            val name = entry.name.substringAfterLast('/')
            if (name.startsWith(".") || entry.name.contains("__MACOSX")) continue
            val rank = subtitleEntryPreference.indexOf(name.substringAfterLast('.', "").lowercase(Locale.ROOT))
            if (rank < 0) continue
            if (best == null || rank < best!!.first) best = rank to readBounded(zip, MAX_SUBTITLE_TEXT_BYTES)
        }
    }
    return best?.second ?: throw SubtitlePayloadException("Archive contains no subtitle")
}

private fun readBounded(input: InputStream, limit: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        if (output.size() + read > limit) throw SubtitlePayloadException("Subtitle is too large")
        output.write(buffer, 0, read)
    }
    return output.toByteArray()
}

private fun looksLikeXml(bytes: ByteArray): Boolean {
    val head = asciiHead(bytes)
    return head.startsWith("<?xml") || head.startsWith("<tt") || head.startsWith("<!--")
}

private fun isTtml(bytes: ByteArray): Boolean {
    val head = asciiHead(bytes, 4096)
    return Regex("<(?:[A-Za-z0-9_-]+:)?tt[\\s>]").containsMatchIn(head)
}

/** ASCII view of the start of [bytes], ignoring BOMs and UTF-16 zero bytes, for sniffing only. */
private fun asciiHead(bytes: ByteArray, size: Int = 512): String {
    val builder = StringBuilder()
    for (index in 0 until minOf(bytes.size, size * 2)) {
        val value = bytes[index].toInt() and 0xff
        if (value in 0x20..0x7e || value == '\n'.code || value == '\r'.code || value == '\t'.code) builder.append(value.toChar())
        if (builder.length >= size) break
    }
    return builder.toString().trimStart()
}

/** BOM, then strict UTF-8, then a declared charset, then the legacy code page usual for [language]. */
internal fun decodeSubtitleText(bytes: ByteArray, contentType: String? = null, language: String? = null): String {
    bomCharset(bytes)?.let { (charset, length) -> return String(bytes, length, bytes.size - length, charset) }
    utf16WithoutBom(bytes)?.let { return String(bytes, it) }
    strictDecode(bytes, Charsets.UTF_8)?.let { return it }
    declaredCharset(contentType)?.takeUnless { it == Charsets.UTF_8 }?.let { charset ->
        strictDecode(bytes, charset)?.let { return it }
    }
    val legacy = legacyCharsetFor(language)
    return strictDecode(bytes, legacy) ?: String(bytes, Charset.forName("windows-1252"))
}

private fun bomCharset(bytes: ByteArray): Pair<Charset, Int>? = when {
    bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() -> Charsets.UTF_8 to 3
    bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> Charsets.UTF_16LE to 2
    bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> Charsets.UTF_16BE to 2
    else -> null
}

/** BOM-less UTF-16 text has a zero byte in nearly every other position. */
private fun utf16WithoutBom(bytes: ByteArray): Charset? {
    val sample = minOf(bytes.size, 2048) and 1.inv()
    if (sample < 8) return null
    var evenZeros = 0
    var oddZeros = 0
    for (index in 0 until sample) if (bytes[index] == 0.toByte()) { if (index % 2 == 0) evenZeros++ else oddZeros++ }
    val half = sample / 2
    return when {
        oddZeros > half * 0.6 && evenZeros < half * 0.1 -> Charsets.UTF_16LE
        evenZeros > half * 0.6 && oddZeros < half * 0.1 -> Charsets.UTF_16BE
        else -> null
    }
}

private fun strictDecode(bytes: ByteArray, charset: Charset): String? = try {
    charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString()
} catch (_: CharacterCodingException) { null }

private fun declaredCharset(contentType: String?): Charset? {
    val name = contentType?.split(';')?.map { it.trim() }?.firstOrNull { it.startsWith("charset=", true) }
        ?.substringAfter('=')?.trim('"', ' ') ?: return null
    return try { Charset.forName(name) } catch (_: Exception) { null }
}

/** The code page most subtitle authors used for each language before UTF-8 was common. */
internal fun legacyCharsetFor(language: String?): Charset {
    val base = language?.lowercase(Locale.ROOT)?.replace('_', '-')?.substringBefore('-')
    val name = when (base?.let(::canonicalLanguage)) {
        "rus", "ukr", "bel", "bul", "srp", "mkd", "kaz", "kir", "tgk", "mon" -> "windows-1251"
        "pol", "ces", "slk", "hun", "ron", "hrv", "slv", "bos", "sqi" -> "windows-1250"
        "ell" -> "windows-1253"
        "tur", "aze" -> "windows-1254"
        "heb", "yid" -> "windows-1255"
        "ara", "fas", "urd" -> "windows-1256"
        "est", "lav", "lit" -> "windows-1257"
        "vie" -> "windows-1258"
        "tha" -> "windows-874"
        "zho" -> if (language.contains("tw", true) || language.contains("hk", true) || language.contains("hant", true)) "Big5" else "GB18030"
        "jpn" -> "Shift_JIS"
        "kor" -> "EUC-KR"
        else -> "windows-1252"
    }
    return try { Charset.forName(name) } catch (_: Exception) { Charset.forName("windows-1252") }
}

/** ISO 639-2 terminology code for comparisons and labels, accepting 639-1 and 639-2/B input. */
internal fun canonicalLanguage(tag: String?): String? {
    val base = tag?.trim()?.lowercase(Locale.ROOT)?.replace('_', '-')?.substringBefore('-')?.takeIf { it.isNotEmpty() } ?: return null
    if (base in setOf("und", "zxx", "mul", "mis")) return null
    bibliographicToTerminology[base]?.let { return it }
    openSubtitlesCodes[base]?.let { return it }
    return try { Locale(base).isO3Language.takeIf { it.isNotEmpty() } ?: base } catch (_: Exception) { base }
}

private val bibliographicToTerminology = mapOf(
    "alb" to "sqi", "arm" to "hye", "baq" to "eus", "bur" to "mya", "chi" to "zho", "cze" to "ces",
    "dut" to "nld", "fre" to "fra", "geo" to "kat", "ger" to "deu", "gre" to "ell", "ice" to "isl",
    "mac" to "mkd", "mao" to "mri", "may" to "msa", "per" to "fas", "rum" to "ron", "slo" to "slk",
    "tib" to "bod", "wel" to "cym", "scc" to "srp", "scr" to "hrv",
)
private val twoLetterLanguages: Map<String, String> by lazy {
    Locale.getISOLanguages().mapNotNull { code ->
        try { Locale(code).isO3Language.takeIf { it.isNotEmpty() }?.let { it to code } } catch (_: Exception) { null }
    }.toMap()
}
/** Non-standard codes used by popular subtitle addons. */
private val openSubtitlesCodes = mapOf("pob" to "por", "pb" to "por", "ze" to "zho", "zt" to "zho", "zh-tw" to "zho")

/** Words in subtitle file names that name a regional variant (or a language) and no ISO code says so. */
private val languageAliases = mapOf(
    "pob" to "pt-br", "pb" to "pt-br", "ptbr" to "pt-br", "brazilian" to "pt-br", "brazil" to "pt-br", "brasil" to "pt-br",
    "brasileiro" to "pt-br", "latino" to "es-419", "lat" to "es-419", "latam" to "es-419", "latin" to "es-419",
    "chs" to "zh-hans", "sc" to "zh-hans", "hans" to "zh-hans", "simplified" to "zh-hans",
    "cht" to "zh-hant", "tc" to "zh-hant", "hant" to "zh-hant", "traditional" to "zh-hant",
    "farsi" to "fa", "flemish" to "nl", "bokmal" to "no", "norwegian" to "no", "castellano" to "es",
    "jp" to "ja", "cz" to "cs", "gr" to "el",
)

/** Lower case without accents, so "Español" and "espanol" are the same word. */
internal fun foldWord(word: String): String =
    Normalizer.normalize(word.lowercase(Locale.ROOT), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

private val languageWords: Map<String, String> by lazy {
    val words = HashMap<String, String>()
    for (code in Locale.getISOLanguages()) {
        val locale = Locale(code)
        words.putIfAbsent(code, code)
        try { locale.isO3Language.takeIf { it.length == 3 }?.let { words.putIfAbsent(it, code) } } catch (_: Exception) { }
        // English and native names; short Latin-script names ("Ido", "Ewe") are too likely to be other words.
        for (name in listOf(locale.getDisplayLanguage(Locale.ENGLISH), locale.getDisplayLanguage(locale)).map(::foldWord)) {
            if (name.all(Char::isLetter) && (name.length >= 4 || name.length >= 2 && name.any { it.code > 0x24F })) words.putIfAbsent(name, code)
        }
    }
    bibliographicToTerminology.forEach { (bibliographic, terminology) -> twoLetterLanguages[terminology]?.let { words.putIfAbsent(bibliographic, it) } }
    words.putAll(languageAliases)
    words
}

/**
 * The language a single file-name word names, as a tag [normalizePlaybackLanguage] accepts: ISO 639-1 and
 * 639-2 (T or B) codes, English and native language names, and common release aliases ("pob", "latino",
 * "chs"). Null for anything else.
 */
internal fun languageTagForWord(word: String): String? = languageWords[foldWord(word)]

/** Human-readable language name, e.g. "eng" → "English"; null when the tag is unknown. */
internal fun languageDisplayName(tag: String?, locale: Locale = Locale.getDefault()): String? {
    val code = canonicalLanguage(tag) ?: return null
    // Display names are most reliable for two-letter codes; map ISO 639-2 back where one exists.
    val displayCode = twoLetterLanguages[code] ?: code
    val name = try { Locale(displayCode).getDisplayLanguage(locale) } catch (_: Exception) { "" }
    val usable = name.takeIf { it.isNotBlank() && !it.equals(code, ignoreCase = true) }
        ?: return tag?.trim()?.takeIf { it.length in 2..3 && it.all(Char::isLetter) }?.uppercase(Locale.ROOT)
    val region = languageVariant(tag)
    val capitalized = usable.replaceFirstChar { if (it.isLowerCase()) it.titlecase(locale) else it.toString() }
    return if (region != null) "$capitalized ($region)" else capitalized
}

/** The regional variant a tag names among those subtitles are labelled by, or null for the base language. */
internal fun languageVariant(tag: String?): String? = tag?.trim()?.lowercase(Locale.ROOT)?.replace('_', '-')?.let {
    when {
        it == "pob" || it == "pb" || it.endsWith("-br") -> "Brazil"
        it == "zt" || it.endsWith("-tw") || it.endsWith("-hant") -> "Traditional"
        it.endsWith("-hans") -> "Simplified"
        it.endsWith("-419") -> "Latin America"
        else -> null
    }
}

/** Same base language and the same regional variant: pt-BR/pob, zh-Hant/zh-TW, en/eng; not pt/pt-BR. */
internal fun sameVariant(left: String?, right: String?): Boolean = sameLanguage(left, right) && languageVariant(left) == languageVariant(right)

/** True when two language tags name the same base language (en/eng, ger/deu, pt-BR/pob ...). */
internal fun sameLanguage(left: String?, right: String?): Boolean {
    val a = canonicalLanguage(left) ?: return false
    return a == canonicalLanguage(right)
}

private val srtTiming = Regex("\\d{1,2}:\\d{2}:\\d{2}[,.]\\d{1,3}\\s*-->\\s*\\d{1,2}:\\d{2}:\\d{2}")
private val microDvdLine = Regex("^\\{(\\d+)\\}\\{(\\d*)\\}(.*)$")

internal fun sniffSubtitleFormat(text: String): SubtitleFormat? {
    val head = text.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
    return when {
        head.startsWith("WEBVTT") -> SubtitleFormat.WEBVTT
        head.startsWith("[Script Info]", true) || head.contains("\n[Events]", true) && head.contains("Dialogue:", true) -> SubtitleFormat.SSA
        head.startsWith("<?xml") || head.startsWith("<tt") -> SubtitleFormat.TTML
        srtTiming.containsMatchIn(head.take(16 * 1024)) -> SubtitleFormat.SUBRIP
        head.lineSequence().take(5).any { microDvdLine.matches(it.trim()) } -> SubtitleFormat.SUBRIP
        else -> null
    }
}

private fun formatFromHints(urlPath: String?, contentType: String?): SubtitleFormat? {
    val mime = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
    when (mime) {
        "text/vtt" -> return SubtitleFormat.WEBVTT
        "application/x-subrip", "text/srt", "application/srt" -> return SubtitleFormat.SUBRIP
        "text/x-ssa", "text/x-ass" -> return SubtitleFormat.SSA
        "application/ttml+xml" -> return SubtitleFormat.TTML
    }
    return when (urlPath?.substringAfterLast('/')?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)) {
        "srt" -> SubtitleFormat.SUBRIP
        "vtt", "webvtt" -> SubtitleFormat.WEBVTT
        "ass", "ssa" -> SubtitleFormat.SSA
        "ttml", "dfxp" -> SubtitleFormat.TTML
        else -> null
    }
}

private val srtTimingLine = Regex("^(\\s*)(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})(\\s*-->\\s*)(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})(.*)$")

/**
 * Media3's SubRip parser accepts only `HH:MM:SS,mmm`. Many files use a dot or short fractions, and
 * some omit cue numbers; normalize timing lines without touching cue text.
 */
internal fun normalizeSubRip(text: String): String {
    val output = StringBuilder(text.length + 64)
    var cueNumber = 0
    var previousBlank = true
    var previousWasNumber = false
    for (line in text.lineSequence()) {
        val match = srtTimingLine.matchEntire(line)
        if (match != null) {
            val g = match.groupValues
            cueNumber++
            // A timing line must follow a numeric identifier; synthesize one when it is missing.
            if (!previousWasNumber) {
                if (!previousBlank) output.append('\n')
                output.append(cueNumber).append('\n')
            }
            output.append(g[2].padStart(2, '0')).append(':').append(g[3]).append(':').append(g[4]).append(',')
                .append(g[5].padEnd(3, '0')).append(" --> ")
                .append(g[7].padStart(2, '0')).append(':').append(g[8]).append(':').append(g[9]).append(',')
                .append(g[10].padEnd(3, '0')).append('\n')
            previousBlank = false
            previousWasNumber = false
            continue
        }
        output.append(line).append('\n')
        previousWasNumber = line.trim().let { it.isNotEmpty() && it.all(Char::isDigit) }
        previousBlank = line.isBlank()
    }
    return output.toString()
}

/** MicroDVD `{start}{end}text` frames become SubRip; an initial `{1}{1}23.976` line declares the rate. */
internal fun microDvdToSubRip(text: String): String? {
    val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    if (lines.isEmpty() || lines.take(5).none { microDvdLine.matches(it) }) return null
    var fps = 23.976
    val output = StringBuilder()
    var index = 0
    for ((position, line) in lines.withIndex()) {
        val match = microDvdLine.matchEntire(line) ?: continue
        val start = match.groupValues[1].toLongOrNull() ?: continue
        val end = match.groupValues[2].toLongOrNull()
        val body = match.groupValues[3]
        if (position == 0 && start <= 1 && (end ?: 0) <= 1) {
            val declared = body.replace(',', '.').toDoubleOrNull()?.takeIf { it in 1.0..240.0 }
            if (declared != null) { fps = declared; continue }
        }
        val startMs = (start * 1000 / fps).toLong()
        val endMs = end?.let { (it * 1000 / fps).toLong() }?.takeIf { it > startMs } ?: (startMs + 3_000)
        // MicroDVD uses '|' for line breaks and {y:i}-style control codes.
        val cueText = body.replace(Regex("\\{[^}]*\\}"), "").split('|').joinToString("\n") { it.trim() }
        if (cueText.isBlank()) continue
        index++
        output.append(index).append('\n').append(srtTime(startMs)).append(" --> ").append(srtTime(endMs)).append('\n')
            .append(cueText).append("\n\n")
    }
    return output.toString().takeIf { index > 0 }
}

private fun srtTime(ms: Long): String {
    val hours = ms / 3_600_000
    val minutes = ms / 60_000 % 60
    val seconds = ms / 1_000 % 60
    val millis = ms % 1_000
    return "%02d:%02d:%02d,%03d".format(Locale.ROOT, hours, minutes, seconds, millis)
}
