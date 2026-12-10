package app.kleer.playback

import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

/** Chapter marks read from Matroska and MP4 bytes, within a byte budget, and nothing from anything malformed. */
class ContainerChaptersTest {
    private fun resource(name: String) = requireNotNull(javaClass.getResourceAsStream("/chapters/$name")).readBytes()

    /** A file in memory, counting what was read. */
    private class Bytes(val data: ByteArray) : ChapterRangeReader {
        val reads = mutableListOf<Pair<Long, Int>>()
        override fun read(offset: Long, length: Int): ByteArray? {
            reads += offset to length
            if (offset >= data.size) return ByteArray(0)
            return data.copyOfRange(offset.toInt(), minOf(data.size.toLong(), offset + length).toInt())
        }
    }

    // Minimal EBML writer: IDs as written, sizes as 8-byte vints (or the unknown size).
    private fun id(value: Long): ByteArray { var v = value; val out = ArrayList<Byte>(); while (v != 0L) { out.add(0, (v and 0xFF).toByte()); v = v shr 8 }; return out.toByteArray() }
    private fun size(value: Long): ByteArray = ByteArray(8) { i -> if (i == 0) 0x01 else (value shr (8 * (7 - i))).toByte() }
    private fun el(i: Long, vararg body: ByteArray): ByteArray { val payload = cat(*body); return cat(id(i), size(payload.size.toLong()), payload) }
    private fun uint(i: Long, v: Long) = el(i, ByteArray(8) { k -> (v shr (8 * (7 - k))).toByte() })
    private fun str(i: Long, s: String) = el(i, s.toByteArray())
    private fun cat(vararg parts: ByteArray) = ByteArrayOutputStream().apply { parts.forEach { write(it) } }.toByteArray()
    private val header = el(0x1A45DFA3, str(0x4282, "matroska"))
    private fun segment(vararg children: ByteArray) = cat(id(0x18538067), byteArrayOf(0x01, -1, -1, -1, -1, -1, -1, -1), *children)
    private fun atom(startMs: Long, title: String?, vararg extra: ByteArray) = el(0xB6, uint(0x91, startMs * 1_000_000),
        *(if (title != null) arrayOf(el(0x80, str(0x85, title), str(0x437C, "eng"))) else emptyArray()), *extra)
    private fun chapters(vararg editions: ByteArray) = el(0x1043A770, *editions)
    private fun edition(vararg parts: ByteArray) = el(0x45B9, *parts)
    private fun cluster(bytes: Int) = el(0x1F43B675, ByteArray(bytes))
    private fun seekHead(position: Long) = el(0x114D9B74, el(0x4DBB, el(0x53AB, id(0x1043A770)), uint(0x53AC, position)))
    private val three = chapters(edition(atom(0, "Opening"), atom(60_000, "Into the city"), atom(120_000, "Chapter 03")))
    private val expected = listOf(Chapter(0, "Opening"), Chapter(60_000, "Into the city"), Chapter(120_000, null))

    @Test fun matroskaFromFfmpegAtTheHead() {
        val file = Bytes(resource("head.mkv"))
        assertEquals(listOf(Chapter(0, "Opening"), Chapter(4_000, "The Heist"), Chapter(7_000, null)),
            ContainerChapters.read(file, 10_000))
        assertEquals("one request for the head", 1, file.reads.size)
    }

    @Test fun mp4NeroChaptersFromFfmpeg() {
        val file = Bytes(resource("head.mp4"))
        assertEquals(listOf(Chapter(0, "Opening"), Chapter(4_000, "The Heist"), Chapter(7_000, null)),
            ContainerChapters.read(file, 10_000, budget = ChapterBudget(headBytes = 64)))
    }

    @Test fun matroskaFollowsTheSeekHeadPastTheHead() {
        val clusters = cluster(4_000)
        val seek = seekHead(0) // measured below: the position is relative to the segment's data
        val position = seek.size.toLong() + clusters.size
        val file = cat(header, segment(seekHead(position), clusters, three))
        val bytes = Bytes(file)
        assertEquals(expected, ContainerChapters.read(bytes, 600_000, budget = ChapterBudget(headBytes = 1024)))
        assertEquals("head, then the Chapters element", 2, bytes.reads.size)
    }

    @Test fun chaptersAtTheEndWithoutASeekHeadOrBeyondTheBudgetAreNone() {
        val noSeek = cat(header, segment(cluster(4_000), three))
        assertEquals(emptyList<Chapter>(), ContainerChapters.read(Bytes(noSeek), 600_000, budget = ChapterBudget(headBytes = 1024)))
        val clusters = cluster(4_000)
        val big = chapters(edition(*Array(200) { atom(it * 1_000L, "Part $it with a fairly long name") }))
        val file = cat(header, segment(seekHead(seekHead(0).size.toLong() + clusters.size), clusters, big))
        assertEquals(emptyList<Chapter>(), ContainerChapters.read(Bytes(file), 600_000,
            budget = ChapterBudget(headBytes = 1024, elementBytes = 2048)))
        assertEquals("the total budget stops a second read", emptyList<Chapter>(), ContainerChapters.read(Bytes(cat(header,
            segment(seekHead(seekHead(0).size.toLong() + clusters.size), clusters, three))), 600_000,
            budget = ChapterBudget(headBytes = 1024, totalBytes = 1500)))
    }

    @Test fun hiddenEditionsHiddenAndDisabledChaptersAndNestedAtomsAreLeftOut() {
        val hiddenEdition = edition(uint(0x45BD, 1), atom(0, "Secret"), atom(5_000, "Secret 2"))
        val shown = edition(uint(0x45DB, 1),
            atom(0, "Start", atom(1_000, "Nested")),
            atom(30_000, "Hidden", uint(0x98, 1)),
            atom(40_000, "Disabled", uint(0x4598, 0)),
            atom(50_000, "Middle"), atom(90_000, "End"))
        val file = cat(header, segment(chapters(hiddenEdition, shown), cluster(10)))
        assertEquals(listOf(Chapter(0, "Start"), Chapter(50_000, "Middle"), Chapter(90_000, "End")),
            ContainerChapters.read(Bytes(file), 600_000))
        // Only hidden editions: nothing.
        assertEquals(emptyList<Chapter>(), ContainerChapters.read(Bytes(cat(header, segment(chapters(hiddenEdition)))), 600_000))
    }

    @Test fun theFirstDefaultVisibleEditionWins() {
        val first = edition(atom(0, "A1"), atom(10_000, "A2"))
        val default = edition(uint(0x45DB, 1), atom(0, "B1"), atom(20_000, "B2"))
        assertEquals(listOf(Chapter(0, "B1"), Chapter(20_000, "B2")),
            ContainerChapters.read(Bytes(cat(header, segment(chapters(first, default)))), 600_000))
    }

    @Test fun titlesInTheViewersLanguage() {
        fun display(text: String, language: String) = el(0x80, str(0x85, text), str(0x437C, language))
        val atoms = edition(el(0xB6, uint(0x91, 0), display("Beginning", "eng"), display("Début", "fre")),
            el(0xB6, uint(0x91, 10_000_000_000), display("End", "eng"), display("Fin", "fre")))
        val file = cat(header, segment(chapters(atoms)))
        assertEquals(listOf("Début", "Fin"), ContainerChapters.read(Bytes(file), 600_000, listOf("fr-CA")).map { it.title })
        assertEquals(listOf("Beginning", "End"), ContainerChapters.read(Bytes(file), 600_000, listOf("de")).map { it.title })
    }

    @Test fun chaptersOutsideTheDurationAreDroppedAndOneIsNotEnough() {
        val file = cat(header, segment(three))
        assertEquals(expected.take(2), ContainerChapters.read(Bytes(file), 100_000))
        assertEquals(emptyList<Chapter>(), ContainerChapters.read(Bytes(file), 50_000))
    }

    @Test fun genericTitles() {
        listOf("", "  ", "Chapter 1", "chapter 12", "Chapitre 03", "Kapitel 4", "07", "00:12:30.000", "1:02:03", "Chapter #2")
            .forEach { assertTrue(it, ContainerChapters.isGeneric(it)) }
        listOf("Opening", "Chapter One", "The 39 Steps", "Act 1").forEach { assertFalse(it, ContainerChapters.isGeneric(it)) }
    }

    @Test fun truncatedAndMalformedInputGivesNothingAndNeverThrows() {
        val real = resource("head.mkv")
        for (cut in 0 until real.size) ContainerChapters.read(Bytes(real.copyOf(cut)), 10_000)
        val mp4 = resource("head.mp4")
        for (cut in 0 until mp4.size) ContainerChapters.read(Bytes(mp4.copyOf(cut)), 10_000)
        val random = java.util.Random(7)
        repeat(300) {
            val junk = ByteArray(random.nextInt(2048)).also(random::nextBytes)
            if (junk.size > 4 && it % 2 == 0) { junk[0] = 0x1A; junk[1] = 0x45; junk[2] = -0x21; junk[3] = -0x5D }
            if (junk.size > 8 && it % 3 == 0) "ftyp".toByteArray().copyInto(junk, 4)
            ContainerChapters.read(Bytes(junk), 10_000)
        }
        // A size that claims the whole address space, and a box loop that never advances.
        val huge = cat(header, id(0x18538067), byteArrayOf(0x01, 0x7F, -1, -1, -1, -1, -1, -2), el(0x1043A770, ByteArray(0)))
        assertEquals(emptyList<Chapter>(), ContainerChapters.read(Bytes(huge), 10_000))
        val zeroBoxes = ByteArray(64).also { "ftyp".toByteArray().copyInto(it, 4) }
        assertEquals(emptyList<Chapter>(), ContainerChapters.read(Bytes(zeroBoxes), 10_000))
    }

    @Test fun aReaderThatCannotServeTheBytesGivesNothing() {
        assertEquals(emptyList<Chapter>(), ContainerChapters.read({ _, _ -> null }, 10_000))
        assertEquals(emptyList<Chapter>(), ContainerChapters.read({ _, _ -> throw java.io.IOException("gone") }, 10_000))
        // More bytes than asked for is a misbehaving source.
        assertEquals(emptyList<Chapter>(), ContainerChapters.read({ _, length -> ByteArray(length + 1) }, 10_000))
    }

    @Test fun theReadCountIsBounded() {
        // An MP4 of many tiny boxes: the walk stops at its read limit instead of fetching them all.
        val boxes = cat(*Array(100) { cat(byteArrayOf(0, 0, 0, 8), "free".toByteArray()) }, byteArrayOf(0, 0, 0, 8), "moov".toByteArray())
        val file = Bytes(boxes)
        assertEquals(emptyList<Chapter>(), ContainerChapters.read(file, 10_000, budget = ChapterBudget(headBytes = 16, reads = 5)))
        assertTrue(file.reads.size <= 5)
    }

    @Test fun anInterruptedReadStops() {
        val file = Bytes(cat(header, segment(seekHead(seekHead(0).size.toLong() + cluster(4_000).size), cluster(4_000), three)))
        Thread.currentThread().interrupt()
        try {
            assertEquals(emptyList<Chapter>(), ContainerChapters.read(file, 600_000, budget = ChapterBudget(headBytes = 1024)))
        } finally { Thread.interrupted() }
    }

    // MP4 writer: boxes with 32-bit sizes; Nero `chpl` version 1.
    private fun box(type: String, vararg body: ByteArray): ByteArray { val payload = cat(*body)
        return cat(be(payload.size + 8L, 4), type.toByteArray(Charsets.ISO_8859_1), payload) }
    private fun be(value: Long, bytes: Int) = ByteArray(bytes) { i -> (value shr (8 * (bytes - 1 - i))).toByte() }
    private fun chpl(vararg marks: Pair<Long, String>) = box("chpl", byteArrayOf(1, 0, 0, 0), ByteArray(4), byteArrayOf(marks.size.toByte()),
        *marks.map { (ms, title) -> cat(be(ms * 10_000, 8), byteArrayOf(title.length.toByte()), title.toByteArray()) }.toTypedArray())
    private val mp4Marks = listOf(Chapter(0, "Opening"), Chapter(60_000, "Into the city"), Chapter(120_000, "Finale"))
    private val udta = box("udta", chpl(0L to "Opening", 60_000L to "Into the city", 120_000L to "Finale"))
    private fun moov(tracks: Int, trackBytes: Int, vararg tail: ByteArray) =
        box("moov", box("mvhd", ByteArray(100)), *Array(tracks) { box("trak", ByteArray(trackBytes)) }, *tail)
    private val ftyp = box("ftyp", "isom".toByteArray(), ByteArray(4))

    /** [prefix], then [gap] bytes of media data never stored, then [suffix]; counts requests. */
    private class Sparse(val prefix: ByteArray, val gap: Long, val suffix: ByteArray) : ChapterRangeReader {
        var requests = 0
        val size = prefix.size + gap + suffix.size
        override fun read(offset: Long, length: Int): ByteArray {
            requests++
            val end = minOf(size, offset + length)
            return ByteArray(maxOf(0, (end - offset).toInt())) { i ->
                val at = offset + i
                when {
                    at < prefix.size -> prefix[at.toInt()]
                    at < prefix.size + gap -> 0
                    else -> suffix[(at - prefix.size - gap).toInt()]
                }
            }
        }
    }
    private fun mdatHeader(bytes: Long) = cat(be(bytes, 4), "mdat".toByteArray())

    @Test fun mp4WithMoovAtTheEndReadsItsTailOnceWhateverTheTrackCount() {
        for (tracks in listOf(3, 8, 20)) {
            val gap = 50_000_000L
            val file = Sparse(cat(ftyp, mdatHeader(gap + 8)), gap, moov(tracks, 40_000, udta))
            assertEquals("$tracks tracks", mp4Marks, ContainerChapters.read(file, 600_000))
            assertEquals("$tracks tracks: head, moov header, moov tail", 3, file.requests)
        }
    }

    @Test fun mp4WithALargeMoovFirstReadsItsTailOnceWhateverTheTrackCount() {
        for (tracks in listOf(3, 8, 20)) {
            val file = Sparse(cat(ftyp, moov(tracks, 200 * 1024, udta), mdatHeader(1_000_008)), 1_000_000, ByteArray(0))
            assertEquals("$tracks tracks", mp4Marks, ContainerChapters.read(file, 600_000))
            assertEquals("$tracks tracks: head, moov tail", 2, file.requests)
        }
    }

    @Test fun mp4WithUdtaNotLastIsWalkedWithinAFewRequests() {
        // udta early in moov: the tail holds no udta, the walk finds it after two box headers.
        val early = Sparse(cat(ftyp, moov(0, 0, udta, *Array(4) { box("trak", ByteArray(300 * 1024)) })), 0, ByteArray(0))
        assertEquals(mp4Marks, ContainerChapters.read(early, 600_000))
        assertTrue(early.requests <= Mp4Chapters.MP4_READS)
        // udta after many large tracks and before a large free box: past the request cap, no chapters, few requests.
        val late = Sparse(cat(ftyp, moov(20, 300 * 1024, udta, box("free", ByteArray(200 * 1024)))), 0, ByteArray(0))
        assertEquals(emptyList<Chapter>(), ContainerChapters.read(late, 600_000, budget = ChapterBudget(totalBytes = 64L shl 20)))
        assertTrue("${late.requests} requests", late.requests <= Mp4Chapters.MP4_READS)
    }

    @Test fun orderedEditionsAndLinkedChaptersAreLeftOut() {
        val ordered = edition(uint(0x45DD, 1), atom(0, "Part A"), atom(30_000, "Part B"))
        assertEquals(emptyList<Chapter>(), ContainerChapters.read(Bytes(cat(header, segment(chapters(ordered)))), 600_000))
        val linked = edition(atom(0, "Episode"), atom(30_000, "OP", el(0x6E67, ByteArray(16))), atom(60_000, "Part B"))
        assertEquals(emptyList<Chapter>(), ContainerChapters.read(Bytes(cat(header, segment(chapters(linked)))), 600_000))
        // A plain edition next to an ordered one is still used.
        val plain = edition(atom(0, "Start"), atom(45_000, "Middle"))
        assertEquals(listOf(Chapter(0, "Start"), Chapter(45_000, "Middle")),
            ContainerChapters.read(Bytes(cat(header, segment(chapters(ordered, plain)))), 600_000))
        // An ordered flag of 0 is a plain edition.
        val notOrdered = edition(uint(0x45DD, 0), atom(0, "Start"), atom(45_000, "Middle"))
        assertEquals(2, ContainerChapters.read(Bytes(cat(header, segment(chapters(notOrdered)))), 600_000).size)
    }

    @Test fun atMost150ChaptersAreKept() {
        val many = (0 until 400).map { Chapter(it * 1_000L, "Song $it") }
        val kept = ContainerChapters.tidy(many, 1_000_000)
        assertEquals(150, kept.size)
        assertEquals(many.take(150), kept)
    }
}
