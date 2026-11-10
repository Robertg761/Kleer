package app.kleer.playback

import androidx.media3.common.C
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import java.lang.reflect.Modifier
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class BdavExtractorTest {
    private fun sniff(bytes: ByteArray) = BdavExtractor { error("sniffing must not build the TS extractor") }.sniff(Bdav.input(bytes))

    @Test fun sniffAcceptsOnlyAlignedBdavPackets() {
        assertTrue(sniff(Bdav.stream(12, Random(1)).physical))
        assertTrue(sniff(Bdav.stream(5, Random(2)).physical)) // TsExtractor's depth is enough for short clips
        // A plain 188-byte stream: syncs every 188 bytes, random payload at 4 + 192n.
        assertFalse(sniff(Bdav.stream(12, Random(3)).logical))
        // AACS aligned units: only the first packet of every 32 is readable.
        val encrypted = Bdav.stream(64, Random(4)).physical
        for (packet in 0 until 64) if (packet % 32 != 0) encrypted[packet * 192 + 4] = Random(packet).nextInt(0x48, 0x100).toByte()
        assertFalse(sniff(encrypted))
        // Any one of the first ten packets out of step is enough to refuse.
        val broken = Bdav.stream(12, Random(5)).physical.also { it[9 * 192 + 4] = 0x00 }
        assertFalse(sniff(broken))
        assertFalse(sniff(Bdav.stream(4, Random(6)).physical)) // fewer than five packets, no exception
        assertFalse(sniff(ByteArray(0)))
        // Bytes that are also a 188-byte stream stay with TsExtractor.
        assertFalse(sniff(ByteArray(12 * 192) { 0x47 }))
    }

    @Test fun offsetsAreTranslatedAcrossTheBoundary() {
        val inner = FakeInner()
        val extractor = BdavExtractor { inner }
        val output = RecordingOutput()
        extractor.init(output)
        val stream = Bdav.stream(4, Random(7))
        val first = Bdav.input(stream.physical)
        val holder = PositionHolder()

        inner.next = { input, _ -> assertEquals(0L, input.position); Extractor.RESULT_CONTINUE }
        assertEquals(Extractor.RESULT_CONTINUE, extractor.read(first, holder))
        inner.next = { _, seek -> seek.position = 190; Extractor.RESULT_SEEK }
        assertEquals(Extractor.RESULT_SEEK, extractor.read(first, holder))
        assertEquals(198L, holder.position)
        inner.next = { _, seek -> seek.position = 376; Extractor.RESULT_SEEK } // packet boundary: the header start
        extractor.read(first, holder)
        assertEquals(384L, holder.position)
        assertEquals(1, inner.inputs.distinct().size) // one wrapper while the loader keeps its input

        val restarted = Bdav.input(stream.physical, start = 198)
        inner.next = { input, _ -> assertEquals(190L, input.position); assertEquals(stream.logical.size.toLong(), input.length); Extractor.RESULT_CONTINUE }
        extractor.read(restarted, holder)
        assertEquals(2, inner.inputs.distinct().size)
        assertSame(restarted, (inner.inputs.last() as BdavInput).physical)

        extractor.seek(198, 5_000_000)
        assertEquals(listOf(190L to 5_000_000L), inner.seeks)
        extractor.seek(0, 0)
        assertEquals(0L to 0L, inner.seeks.last())

        inner.output!!.seekMap(object : SeekMap {
            override fun isSeekable() = true
            override fun getDurationUs() = 9_000_000L
            override fun getSeekPoints(timeUs: Long) =
                if (timeUs == 1L) SeekMap.SeekPoints(SeekPoint(1, 188)) else SeekMap.SeekPoints(SeekPoint(timeUs, 100), SeekPoint(timeUs + 1, 376))
        })
        val map = output.seekMap!!
        assertTrue(map.isSeekable); assertEquals(9_000_000L, map.durationUs)
        val single = map.getSeekPoints(1)
        assertEquals(SeekPoint(1, 192), single.first); assertSame(single.first, single.second)
        val pair = map.getSeekPoints(7)
        assertEquals(SeekPoint(7, 104), pair.first)
        assertEquals(SeekPoint(8, 384), pair.second)

        inner.next = { _, _ -> Extractor.RESULT_END_OF_INPUT }
        assertEquals(Extractor.RESULT_END_OF_INPUT, extractor.read(restarted, holder))
        extractor.release()
        assertTrue(inner.released)
    }

    @Test fun nothingIsBuiltUntilInit() {
        var built = 0
        val extractor = BdavExtractor { built++; FakeInner() }
        extractor.seek(0, 0)
        extractor.release()
        assertEquals(0, built)
        assertSame(extractor, extractor.underlyingImplementation)
    }

    @Test fun wrappersDeclareEveryInterfaceMethod() {
        for ((wrapper, contract) in listOf(BdavInput::class.java to ExtractorInput::class.java, BdavExtractor::class.java to Extractor::class.java,
            BdavOutput::class.java to ExtractorOutput::class.java, BdavSeekMap::class.java to SeekMap::class.java,
            WatchedTrackOutput::class.java to TrackOutput::class.java)) {
            for (method in contract.methods.filterNot { Modifier.isStatic(it.modifiers) || it.isDefault && it.name in setOf("getSniffFailureDetails", "getUnderlyingImplementation") }) {
                try { wrapper.getDeclaredMethod(method.name, *method.parameterTypes) }
                catch (_: NoSuchMethodException) { fail("${wrapper.simpleName} does not implement ${method.name}(${method.parameterTypes.joinToString { it.simpleName }})") }
            }
        }
    }

    @Test fun bdavIsTriedFirstOnlyForBlurayNames() {
        assertEquals(listOf("b", "x", "y"), orderWithBdav(listOf("x", "y"), "b", first = true))
        assertEquals(listOf("x", "y", "b"), orderWithBdav(listOf("x", "y"), "b", first = false))
        val made = mutableListOf<Pair<Boolean, SubtitleParser.Factory>>()
        val delegate = Delegate()
        fun factory(hint: String?) = KleerExtractorsFactory(delegate, hint, matroskaFrameRate = false) { transcoding, parsers ->
            made += transcoding to parsers; BdavExtractor { FakeInner() }
        }
        val plain = factory(null).createExtractors()
        assertEquals(listOf(delegate.first, delegate.second), plain.take(2)); assertTrue(plain[2] is BdavExtractor)
        assertTrue(factory("m2ts").createExtractors()[0] is BdavExtractor)
        assertTrue(factory("mts").createExtractors()[0] is BdavExtractor)
        assertTrue(factory("ts").createExtractors().last() is BdavExtractor)
        assertTrue(made.all { it.first } && made.all { it.second is DefaultSubtitleParserFactory })

        val configured = factory(null)
        val parsers = DefaultSubtitleParserFactory()
        configured.experimentalSetTextTrackTranscodingEnabled(false).setSubtitleParserFactory(parsers)
        configured.createExtractors()
        assertEquals(false to parsers, made.last())
        assertEquals(listOf(false), delegate.transcoding); assertEquals(listOf<SubtitleParser.Factory>(parsers), delegate.parsers)
        assertTrue(kleerExtractors(null) is KleerExtractorsFactory)
        assertEquals("m2ts", extensionHint("BDMV/STREAM/00800.M2TS")); assertEquals("mts", extensionHint("00000.mts"))
    }

    private class FakeInner : Extractor {
        var next: (ExtractorInput, PositionHolder) -> Int = { _, _ -> Extractor.RESULT_CONTINUE }
        val inputs = mutableListOf<ExtractorInput>()
        val seeks = mutableListOf<Pair<Long, Long>>()
        var output: ExtractorOutput? = null
        var released = false
        override fun sniff(input: ExtractorInput) = error("BdavExtractor sniffs by itself")
        override fun init(output: ExtractorOutput) { this.output = output }
        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int { inputs += input; return next(input, seekPosition) }
        override fun seek(position: Long, timeUs: Long) { seeks += position to timeUs }
        override fun release() { released = true }
    }

    private class RecordingOutput : ExtractorOutput {
        var seekMap: SeekMap? = null
        override fun track(id: Int, type: Int): TrackOutput = error("unused")
        override fun endTracks() {}
        override fun seekMap(seekMap: SeekMap) { this.seekMap = seekMap }
    }

    private class Delegate : ExtractorsFactory {
        val first = BdavExtractor { FakeInner() }
        val second = BdavExtractor { FakeInner() }
        val transcoding = mutableListOf<Boolean>()
        val parsers = mutableListOf<SubtitleParser.Factory>()
        override fun experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled: Boolean): ExtractorsFactory {
            transcoding += textTrackTranscodingEnabled; return this
        }
        override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory {
            parsers += subtitleParserFactory; return this
        }
        override fun createExtractors(): Array<Extractor> = arrayOf(first, second)
    }
}
