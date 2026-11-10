package app.kleer.playback

import app.kleer.playback.torrent.TorrentFile
import java.nio.charset.Charset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** The JVM half of loading a subtitle file from inside a torrent: Media3's parsers need Android. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TorrentSubtitleReadTest {
    private val file = TorrentFile(3, "Movie/Subs/movie.ru.srt", 1_000_000, 64)

    @Test fun readWaitsForStartUpThenReadsTheWholeFile() = runTest {
        val startup = CompletableDeferred<Unit>()
        val reads = mutableListOf<Triple<TorrentFile, Long, Int>>()
        val fetch = torrentSubtitleBytes(startup, file, { f, start, length -> reads += Triple(f, start, length); ByteArray(length) { 7 } })
        val loaded = async { fetch() }
        advanceTimeBy(600_000); runCurrent()
        assertTrue("no read before the first frame", reads.isEmpty())
        startup.complete(Unit); runCurrent()
        assertEquals(listOf(Triple(file, 0L, 64)), reads)
        val fetched = loaded.await()
        assertEquals(64, fetched.bytes.size)
        assertEquals("Movie/Subs/movie.ru.srt", fetched.path)
        assertNull(fetched.contentType)
    }

    @Test fun aReadThatCannotFinishFailsLikeADownloadAfterNinetySeconds() = runTest {
        val startup = CompletableDeferred(Unit)
        val fetch = torrentSubtitleBytes(startup, file, { _, _, _ -> awaitCancellation() })
        val loaded = async { runCatching { fetch() } }
        advanceTimeBy(89_999); runCurrent()
        assertFalse(loaded.isCompleted)
        advanceTimeBy(2); runCurrent()
        assertTrue(loaded.await().exceptionOrNull() is SubtitlePayloadException)
    }

    @Test fun timeSpentPausedDoesNotCountAgainstTheReadBudget() = runTest {
        val paused = MutableStateFlow(false)
        val fetch = torrentSubtitleBytes(CompletableDeferred(Unit), file, { _, _, _ -> awaitCancellation() }, paused = paused, clock = testTimeSource)
        val loaded = async { runCatching { fetch() } }
        advanceTimeBy(30_000); runCurrent()
        paused.value = true; runCurrent()
        advanceTimeBy(600_000); runCurrent() // A long pause on TV: the torrent reads nothing meanwhile.
        assertFalse(loaded.isCompleted)
        paused.value = false; runCurrent()
        advanceTimeBy(59_999); runCurrent()
        assertFalse("30 s before the pause plus 60 s after it", loaded.isCompleted)
        advanceTimeBy(2); runCurrent()
        assertEquals("Subtitle read timed out", loaded.await().exceptionOrNull()?.message)
    }

    @Test fun aSubtitleChosenWhilePausedGetsTheWholeBudgetAfterResuming() = runTest {
        val paused = MutableStateFlow(true)
        val bytes = CompletableDeferred<ByteArray>()
        val fetch = torrentSubtitleBytes(CompletableDeferred(Unit), file, { _, _, _ -> bytes.await() }, paused = paused, clock = testTimeSource)
        val loaded = async { fetch() }
        advanceTimeBy(3_600_000); runCurrent()
        assertFalse(loaded.isCompleted)
        paused.value = false; runCurrent()
        advanceTimeBy(89_000); runCurrent()
        bytes.complete(ByteArray(64) { 1 })
        assertEquals(64, loaded.await().bytes.size)
    }

    @Test fun anAutomaticChoiceGetsAShortBudget() = runTest {
        val fetch = torrentSubtitleBytes(CompletableDeferred(Unit), file, { _, _, _ -> awaitCancellation() }, AUTOMATIC_TORRENT_SUBTITLE_TIMEOUT_MS)
        val loaded = async { runCatching { fetch() } }
        advanceTimeBy(19_999); runCurrent()
        assertFalse(loaded.isCompleted)
        advanceTimeBy(2); runCurrent()
        assertTrue(loaded.await().exceptionOrNull() is SubtitlePayloadException)
        assertTrue(AUTOMATIC_TORRENT_SUBTITLE_TIMEOUT_MS < TORRENT_SUBTITLE_TIMEOUT_MS)
    }

    @Test fun unpausedTimeoutReturnsResultsAndErrorsAndCountsEveryRunningStretch() = runTest {
        val paused = MutableStateFlow(false)
        assertEquals("hash", withUnpausedTimeoutOrNull(120_000, paused, testTimeSource) { delay(1_000); "hash" })
        assertNull(withUnpausedTimeoutOrNull(120_000, paused, testTimeSource) { null as String? })
        val failure = runCatching { withUnpausedTimeoutOrNull(120_000, paused, testTimeSource) { error("swarm failed") } }
        assertEquals("swarm failed", failure.exceptionOrNull()?.message)
        // Paused and resumed several times: only the running stretches add up to the budget.
        val started = currentTime
        val result = async { withUnpausedTimeoutOrNull(120_000, paused, testTimeSource) { awaitCancellation() } }
        repeat(4) {
            advanceTimeBy(20_000); runCurrent()
            paused.value = true; runCurrent()
            advanceTimeBy(500_000); runCurrent()
            paused.value = false; runCurrent()
        }
        assertFalse("80 s of 120 s used", result.isCompleted)
        advanceTimeBy(40_001); runCurrent()
        assertTrue(result.isCompleted)
        assertNull(result.await())
        assertEquals(4 * 520_000L + 40_001L, currentTime - started)
    }

    @Test fun aStoppedTorrentIsAFailedLoadButCallerCancellationPropagates() = runTest {
        val stopped = torrentSubtitleBytes(CompletableDeferred(Unit), file, { _, _, _ -> throw CancellationException("Torrent stopped") })
        assertTrue(runCatching { stopped() }.exceptionOrNull() is SubtitlePayloadException)
        val pending = async { torrentSubtitleBytes(CompletableDeferred(Unit), file, { _, _, _ -> awaitCancellation() })() }
        runCurrent()
        pending.cancel(); runCurrent()
        assertTrue(pending.isCancelled)
        val huge = torrentSubtitleBytes(CompletableDeferred(Unit), file.copy(size = 9L * 1024 * 1024), { _, _, _ -> error("not read") })
        assertTrue(runCatching { huge() }.exceptionOrNull() is SubtitlePayloadException)
    }

    @Test fun legacyCodePageFollowsTheLanguageFromTheFileName() {
        val text = "1\n00:00:01,000 --> 00:00:02,000\nПривет, мир\n"
        val decoded = decodeSubtitlePayload(text.toByteArray(Charset.forName("windows-1251")), file.path, null, "ru")
        assertEquals(SubtitleFormat.SUBRIP, decoded.format)
        assertTrue(String(decoded.bytes, Charsets.UTF_8).contains("Привет, мир"))
    }

    @Test fun microDvdSubIsConvertedAndVobSubBytesAreRejected() {
        val microDvd = decodeSubtitlePayload("{24}{48}Hello|world\n{72}{96}Again\n".toByteArray(), "Movie/movie.sub", null, "und")
        assertEquals(SubtitleFormat.SUBRIP, microDvd.format)
        assertTrue(String(microDvd.bytes).contains("00:00:01,001 --> 00:00:02,002"))
        // A VobSub .sub is an MPEG program stream (pack header 00 00 01 BA), never text.
        val vobSub = byteArrayOf(0, 0, 1, 0xBA.toByte(), 0x44, 0, 4, 0, 4, 1, 1, 0x89.toByte(), 0xC3.toByte(), 0xF8.toByte()) + ByteArray(2034)
        val error = runCatching { decodeSubtitlePayload(vobSub, "Movie/movie.sub", null, "und") }.exceptionOrNull()
        assertTrue(error is SubtitlePayloadException)
        assertEquals("Unrecognized subtitle format", error!!.message)
    }
}
