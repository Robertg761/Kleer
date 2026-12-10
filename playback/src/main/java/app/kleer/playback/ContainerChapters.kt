package app.kleer.playback

import java.util.Locale

/**
 * A chapter mark of the playing file. [title] is null when the file has no useful name for it ("Chapter 3", "00:12:00.000"):
 * the player then shows "Chapter N".
 */
data class Chapter(val startMs: Long, val title: String?)

/**
 * Reads bytes of the playing file. Returns up to [length] bytes from [offset] (fewer at the end of the file), or null when
 * the bytes cannot be had cheaply. Blocking; called off the main thread.
 */
fun interface ChapterRangeReader {
    fun read(offset: Long, length: Int): ByteArray?
}

/** Hard limits for one chapter read. Exceeding any of them gives up with no chapters. */
data class ChapterBudget(val headBytes: Int = 256 * 1024, val elementBytes: Int = 128 * 1024,
    val totalBytes: Long = 512 * 1024, val reads: Int = 24)

internal class ChapterBudgetExceeded : RuntimeException()

/**
 * Counts what a parser reads and serves reads inside the file's head from one cached head range, so walking the head costs
 * a single request.
 */
internal class BudgetedReader(private val source: ChapterRangeReader, private val budget: ChapterBudget) {
    private var head: ByteArray? = null
    private var spent = 0L
    private var reads = 0
    /** Requests allowed for this read; a container may lower it below the budget's. */
    var readLimit = budget.reads
    fun head(): ByteArray = head ?: fetch(0, budget.headBytes).also { head = it }
    fun read(offset: Long, length: Int): ByteArray {
        if (offset < 0 || length < 0) throw ChapterBudgetExceeded()
        val cached = head()
        if (offset + length <= cached.size) return cached.copyOfRange(offset.toInt(), (offset + length).toInt())
        // The head was shorter than asked: that is the end of the file.
        if (cached.size < budget.headBytes && offset >= cached.size) return ByteArray(0)
        return fetch(offset, length)
    }
    private fun fetch(offset: Long, length: Int): ByteArray {
        if (++reads > minOf(budget.reads, readLimit) || spent + length > budget.totalBytes) throw ChapterBudgetExceeded()
        if (Thread.currentThread().isInterrupted) throw ChapterBudgetExceeded()
        val bytes = source.read(offset, length) ?: throw ChapterBudgetExceeded()
        if (bytes.size > length) throw ChapterBudgetExceeded()
        spent += bytes.size
        return bytes
    }
}

object ContainerChapters {
    /**
     * Chapters of a Matroska/WebM or MP4/MOV file, or an empty list (no chapters, unknown container, malformed bytes, or a
     * budget exceeded). Never throws except for thread interruption being turned into an empty result.
     * [languages] are the viewer's preferred languages (ISO 639-1/2 or BCP 47), best first.
     */
    fun read(source: ChapterRangeReader, durationMs: Long, languages: List<String> = emptyList(),
        budget: ChapterBudget = ChapterBudget()): List<Chapter> {
        val raw = try {
            val reader = BudgetedReader(source, budget)
            val head = reader.head()
            when {
                head.size >= 4 && be32(head, 0) == 0x1A45DFA3L -> MatroskaChapters.read(reader, budget, languages)
                head.size >= 8 && looksLikeMp4(head) -> Mp4Chapters.read(reader, budget)
                else -> emptyList()
            }
        } catch (_: ChapterBudgetExceeded) { emptyList() }
        catch (_: MalformedChapters) { emptyList() }
        catch (_: IndexOutOfBoundsException) { emptyList() }
        catch (_: java.io.IOException) { emptyList() }
        return tidy(raw, durationMs)
    }

    /** Sorted, inside the duration, one per start, and at least two of them; generic titles become null. */
    fun tidy(chapters: List<Chapter>, durationMs: Long): List<Chapter> {
        val kept = chapters.filter { it.startMs >= 0 && (durationMs <= 0 || it.startMs < durationMs) }
            .sortedBy { it.startMs }.distinctBy { it.startMs }.take(MAX_CHAPTERS)
            .map { it.copy(title = it.title?.trim()?.takeUnless { title -> isGeneric(title) }) }
        return if (kept.size >= 2) kept else emptyList()
    }

    private val generic = Regex("""^(chapter|chapitre|kapitel|cap[ií]tulo|capitolo|hoofdstuk|chap\.?|ch\.?)?\s*#?\s*\d{0,4}$""", RegexOption.IGNORE_CASE)
    private val timestamp = Regex("""^\d{1,2}:\d{2}(:\d{2})?([.,]\d+)?$""")
    internal fun isGeneric(title: String): Boolean = title.isBlank() || generic.matches(title) || timestamp.matches(title)

    private fun looksLikeMp4(head: ByteArray): Boolean {
        val type = String(head, 4, 4, Charsets.ISO_8859_1)
        return type in setOf("ftyp", "moov", "free", "skip", "wide", "mdat", "pnot")
    }
    /** More than this is a compilation or a concert; the list and the bar stay light. */
    internal const val MAX_CHAPTERS = 150
}

internal class MalformedChapters : RuntimeException()

internal fun be32(bytes: ByteArray, at: Int): Long =
    ((bytes[at].toLong() and 0xFF) shl 24) or ((bytes[at + 1].toLong() and 0xFF) shl 16) or
        ((bytes[at + 2].toLong() and 0xFF) shl 8) or (bytes[at + 3].toLong() and 0xFF)

internal fun be64(bytes: ByteArray, at: Int): Long = (be32(bytes, at) shl 32) or be32(bytes, at + 4)

/** Chooses the title in the viewer's language when the file has several. */
internal fun pickTitle(titles: List<Pair<String, List<String>>>, languages: List<String>): String? {
    if (titles.isEmpty()) return null
    for (wanted in languages.map(::languageKey)) {
        titles.firstOrNull { (_, codes) -> codes.any { languageKey(it) == wanted } }?.let { return it.first }
    }
    return titles.first().first
}

private val threeLetter = mapOf("eng" to "en", "fre" to "fr", "fra" to "fr", "ger" to "de", "deu" to "de", "spa" to "es",
    "ita" to "it", "dut" to "nl", "nld" to "nl", "por" to "pt", "jpn" to "ja", "chi" to "zh", "zho" to "zh", "kor" to "ko",
    "rus" to "ru", "swe" to "sv", "nor" to "no", "dan" to "da", "fin" to "fi", "pol" to "pl")
internal fun languageKey(code: String): String {
    val base = code.substringBefore('-').substringBefore('_').lowercase(Locale.ROOT)
    return threeLetter[base] ?: base
}

/** Matroska `Chapters` from the head of the file, or where the SeekHead says it is. */
internal object MatroskaChapters {
    private const val EBML = 0x1A45DFA3L
    private const val SEGMENT = 0x18538067L
    private const val SEEK_HEAD = 0x114D9B74L
    private const val SEEK = 0x4DBBL
    private const val SEEK_ID = 0x53ABL
    private const val SEEK_POSITION = 0x53ACL
    private const val CHAPTERS = 0x1043A770L
    private const val CLUSTER = 0x1F43B675L
    private const val EDITION = 0x45B9L
    private const val EDITION_HIDDEN = 0x45BDL
    private const val EDITION_DEFAULT = 0x45DBL
    private const val EDITION_ORDERED = 0x45DDL
    private const val SEGMENT_UUID = 0x6E67L
    private const val ATOM = 0xB6L
    private const val TIME_START = 0x91L
    private const val ATOM_HIDDEN = 0x98L
    private const val ATOM_ENABLED = 0x4598L
    private const val DISPLAY = 0x80L
    private const val STRING = 0x85L
    private const val LANGUAGE = 0x437CL
    private const val LANGUAGE_BCP47 = 0x437DL
    private const val UNKNOWN = -1L

    private class Element(val id: Long, val dataStart: Int, val size: Long) {
        val end: Long get() = if (size == UNKNOWN) Long.MAX_VALUE else dataStart + size
    }

    fun read(reader: BudgetedReader, budget: ChapterBudget, languages: List<String>): List<Chapter> {
        val head = reader.head()
        val ebml = element(head, 0) ?: return emptyList()
        if (ebml.id != EBML || ebml.size == UNKNOWN) return emptyList()
        val segment = element(head, ebml.end.toInt()) ?: return emptyList()
        if (segment.id != SEGMENT) return emptyList()
        val segmentStart = segment.dataStart.toLong()
        var at = segment.dataStart
        var chaptersAt: Long? = null
        var steps = 0
        while (at < head.size && steps++ < 64) {
            val child = element(head, at) ?: break
            when (child.id) {
                CHAPTERS -> return if (child.end <= head.size) parseChapters(head, child, languages)
                    else readAt(reader, budget, at.toLong(), languages)
                SEEK_HEAD -> if (chaptersAt == null && child.end <= head.size) chaptersAt = seekTarget(head, child)?.let { it + segmentStart }
                CLUSTER -> break
            }
            if (child.size == UNKNOWN) break
            val next = child.end
            if (next > Int.MAX_VALUE) break
            at = next.toInt()
        }
        val target = chaptersAt ?: return emptyList()
        if (target < head.size) {
            return element(head, target.toInt())?.takeIf { it.id == CHAPTERS && it.end <= head.size }
                ?.let { parseChapters(head, it, languages) } ?: emptyList()
        }
        return readAt(reader, budget, target, languages)
    }

    private fun readAt(reader: BudgetedReader, budget: ChapterBudget, offset: Long, languages: List<String>): List<Chapter> {
        val bytes = reader.read(offset, budget.elementBytes)
        val chapters = element(bytes, 0) ?: return emptyList()
        if (chapters.id != CHAPTERS || chapters.end > bytes.size) return emptyList()
        return parseChapters(bytes, chapters, languages)
    }

    private fun seekTarget(bytes: ByteArray, seekHead: Element): Long? {
        for (seek in children(bytes, seekHead)) {
            if (seek.id != SEEK) continue
            var id: Long? = null
            var position: Long? = null
            for (field in children(bytes, seek)) when (field.id) {
                SEEK_ID -> id = unsigned(bytes, field)
                SEEK_POSITION -> position = unsigned(bytes, field)
            }
            if (id == CHAPTERS && position != null && position >= 0) return position
        }
        return null
    }

    private fun parseChapters(bytes: ByteArray, chapters: Element, languages: List<String>): List<Chapter> {
        class Edition(val hidden: Boolean, val default: Boolean, val chapters: List<Chapter>)
        val editions = children(bytes, chapters).filter { it.id == EDITION }.map { edition ->
            var hidden = false
            var default = false
            val atoms = mutableListOf<Chapter>()
            for (field in children(bytes, edition)) when (field.id) {
                EDITION_HIDDEN -> hidden = unsigned(bytes, field) == 1L
                EDITION_DEFAULT -> default = unsigned(bytes, field) == 1L
                // Ordered chapters play parts in another order (or from other files): their times are not this file's.
                EDITION_ORDERED -> if (unsigned(bytes, field) != 0L) hidden = true
                // Only the edition's own atoms: nested (sub-)chapters are left out.
                ATOM -> if (linked(bytes, field)) hidden = true else atom(bytes, field, languages)?.let(atoms::add)
            }
            // Left out entirely rather than shown with wrong marks.
            Edition(hidden, default, atoms)
        }.toList()
        val visible = editions.filter { !it.hidden }
        val chosen = visible.firstOrNull { it.default } ?: visible.firstOrNull() ?: return emptyList()
        return chosen.chapters
    }

    private fun atom(bytes: ByteArray, atom: Element, languages: List<String>): Chapter? {
        var start: Long? = null
        var hidden = false
        var enabled = true
        val titles = mutableListOf<Pair<String, List<String>>>()
        for (field in children(bytes, atom)) when (field.id) {
            TIME_START -> start = unsigned(bytes, field)
            ATOM_HIDDEN -> hidden = unsigned(bytes, field) == 1L
            ATOM_ENABLED -> enabled = unsigned(bytes, field) != 0L
            DISPLAY -> {
                var text: String? = null
                val codes = mutableListOf<String>()
                for (part in children(bytes, field)) when (part.id) {
                    STRING -> text = utf8(bytes, part)
                    LANGUAGE, LANGUAGE_BCP47 -> utf8(bytes, part)?.let(codes::add)
                }
                if (text != null) titles += text to codes.ifEmpty { listOf("eng") }
            }
        }
        if (hidden || !enabled || start == null || start < 0) return null
        return Chapter(start / 1_000_000, pickTitle(titles, languages))
    }

    /** An atom that points into another file (linked segment): its times are not this file's. */
    private fun linked(bytes: ByteArray, atom: Element): Boolean = children(bytes, atom).any { it.id == SEGMENT_UUID }

    /** Direct children of [parent]; stops at the first malformed one. Bounded by the parent's bytes and a count. */
    private fun children(bytes: ByteArray, parent: Element): Sequence<Element> = sequence {
        val end = minOf(parent.end, bytes.size.toLong()).toInt()
        var at = parent.dataStart
        var count = 0
        while (at < end && count++ < 2048) {
            val child = element(bytes, at) ?: break
            if (child.size == UNKNOWN || child.end > end) break
            yield(child)
            at = child.end.toInt()
        }
    }

    private fun element(bytes: ByteArray, at: Int): Element? {
        if (at < 0 || at >= bytes.size) return null
        val idLength = vintLength(bytes[at]) ?: return null
        if (idLength > 4 || at + idLength > bytes.size) return null
        var id = 0L
        for (i in 0 until idLength) id = (id shl 8) or (bytes[at + i].toLong() and 0xFF)
        val sizeAt = at + idLength
        if (sizeAt >= bytes.size) return null
        val sizeLength = vintLength(bytes[sizeAt]) ?: return null
        if (sizeAt + sizeLength > bytes.size) return null
        var size = (bytes[sizeAt].toLong() and 0xFF) and (0xFF shr sizeLength).toLong()
        var allOnes = size == (0xFF shr sizeLength).toLong()
        for (i in 1 until sizeLength) {
            val b = bytes[sizeAt + i].toLong() and 0xFF
            if (b != 0xFFL) allOnes = false
            size = (size shl 8) or b
        }
        if (allOnes) size = UNKNOWN
        if (size != UNKNOWN && size > (1L shl 48)) return null
        return Element(id, sizeAt + sizeLength, size)
    }

    private fun vintLength(first: Byte): Int? {
        val b = first.toInt() and 0xFF
        if (b == 0) return null
        return Integer.numberOfLeadingZeros(b) - 23
    }

    private fun unsigned(bytes: ByteArray, element: Element): Long? {
        if (element.size !in 0..8) return null
        var value = 0L
        for (i in 0 until element.size.toInt()) value = (value shl 8) or (bytes[element.dataStart + i].toLong() and 0xFF)
        return value
    }

    private fun utf8(bytes: ByteArray, element: Element): String? {
        if (element.size !in 0..4096) return null
        return String(bytes, element.dataStart, element.size.toInt(), Charsets.UTF_8).trimEnd('\u0000')
    }
}

/** Nero chapters (`moov/udta/chpl`), which MP4 muxers such as FFmpeg and mp4v2 write. */
internal object Mp4Chapters {
    /** Requests for one MP4 read, head included: walking to `moov`, its tail, and a few box headers at most. */
    internal const val MP4_READS = 8

    fun read(reader: BudgetedReader, budget: ChapterBudget): List<Chapter> {
        reader.readLimit = MP4_READS
        val moov = findBox(reader, 0, Long.MAX_VALUE, "moov") ?: return emptyList()
        // FFmpeg and mp4v2 write `udta` last in `moov`: its tail in one request usually holds it, instead of one request
        // per track header.
        fromTail(reader, budget, moov)?.let { return it }
        val udta = findBox(reader, moov.first, moov.second, "udta") ?: return emptyList()
        val chpl = findBox(reader, udta.first, udta.second, "chpl") ?: return emptyList()
        val length = chpl.second - chpl.first
        if (length > budget.elementBytes) return emptyList()
        return parseChpl(reader.read(chpl.first, length.toInt()))
    }

    /**
     * Chapters from a `udta` box that ends `moov`, found in the last [ChapterBudget.elementBytes] of it; null when that tail
     * does not hold one with a whole `chpl` (the caller then walks the boxes).
     */
    private fun fromTail(reader: BudgetedReader, budget: ChapterBudget, moov: Pair<Long, Long>): List<Chapter>? {
        val (start, end) = moov
        if (end == Long.MAX_VALUE || end <= start) return null
        val tailStart = maxOf(start, end - budget.elementBytes)
        val tail = reader.read(tailStart, (end - tailStart).toInt())
        if (tail.size.toLong() != end - tailStart) return null
        var at = tail.size - 4
        while (at >= 4) {
            if (tail[at] == 'u'.code.toByte() && tail[at + 1] == 'd'.code.toByte() && tail[at + 2] == 't'.code.toByte() &&
                tail[at + 3] == 'a'.code.toByte()) {
                val box = at - 4
                val size = be32(tail, box)
                // Only a box that ends exactly where `moov` ends is taken as moov's own udta.
                if (size >= 8 && box + size == tail.size.toLong()) {
                    chplIn(tail, box + 8, tail.size)?.let { (from, to) -> return parseChpl(tail.copyOfRange(from, to)) }
                }
            }
            at--
        }
        return null
    }

    /** Payload (start, end) of a `chpl` child of the box payload [from] until [until], walking in memory. */
    private fun chplIn(bytes: ByteArray, from: Int, until: Int): Pair<Int, Int>? {
        var at = from
        var steps = 0
        while (at + 8 <= until && steps++ < 32) {
            val size = be32(bytes, at)
            if (size < 8 || at + size > until) return null
            if (String(bytes, at + 4, 4, Charsets.ISO_8859_1) == "chpl") return (at + 8) to (at + size.toInt())
            at += size.toInt()
        }
        return null
    }

    /** Payload range (start, end) of the first [type] box between [from] and [until]. */
    private fun findBox(reader: BudgetedReader, from: Long, until: Long, type: String): Pair<Long, Long>? {
        var at = from
        var steps = 0
        while (at < until && steps++ < 32) {
            val header = reader.read(at, 16)
            if (header.size < 8) return null
            var size = be32(header, 0)
            val name = String(header, 4, 4, Charsets.ISO_8859_1)
            var headerSize = 8
            if (size == 1L) {
                if (header.size < 16) return null
                size = be64(header, 8); headerSize = 16
            } else if (size == 0L) {
                if (name != type) return null
                return (at + headerSize) to until
            }
            if (size < headerSize) return null
            if (name == type) return (at + headerSize) to minOf(at + size, until)
            at += size
        }
        return null
    }

    internal fun parseChpl(bytes: ByteArray): List<Chapter> {
        if (bytes.size < 5) return emptyList()
        val version = bytes[0].toInt() and 0xFF
        var at = 4
        if (version == 1) at += 4
        if (at >= bytes.size) return emptyList()
        val count = bytes[at].toInt() and 0xFF
        at += 1
        val chapters = ArrayList<Chapter>(count)
        repeat(count) {
            if (at + 9 > bytes.size) return chapters
            val start = be64(bytes, at) // 100 ns units
            val length = bytes[at + 8].toInt() and 0xFF
            at += 9
            if (at + length > bytes.size) return chapters
            val title = String(bytes, at, length, Charsets.UTF_8)
            at += length
            if (start >= 0) chapters += Chapter(start / 10_000, title)
        }
        return chapters
    }
}
