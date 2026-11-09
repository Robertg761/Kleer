package app.kleer.playback.torrent

import app.kleer.playback.SubtitleLoads
import app.kleer.playback.launchReplacing
import java.nio.file.Files
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** Media3Engine.loadExternal replaces a loading torrent subtitle with launchReplacing; the session allows two background reads. */
@OptIn(ExperimentalCoroutinesApi::class)
class SubtitleReadReplacementTest {
    /** Runs its tasks only when flushed: an IO thread that has not reached a cancelled read's finally blocks yet. */
    private class HeldDispatcher : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { tasks += block }
        fun flush() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
    }
    private val layout = TorrentLayout(4, 24, listOf(TorrentFile(0, "Movie/movie.mp4", 0, 12),
        TorrentFile(1, "Movie/movie.en.srt", 12, 6), TorrentFile(2, "Movie/movie.fr.srt", 18, 6)))
    private fun piece(index: Int) = ByteArray(4) { (index * 4 + it).toByte() }

    @Test fun aReplacedSubtitleReadGivesItsSlotBackBeforeTheNextOneAsks() = runTest {
        val root = Files.createTempDirectory("replace-test").toFile()
        val backend = TorrentSessionTest.FakeBackend()
        val session = TorrentSession(TorrentSource.magnet("magnet:?xt=urn:btih:opaque", 0), TorrentStorage(root) { Long.MAX_VALUE }, backend)
        session.start()
        try {
            backend.events.metadata(layout, "0123456789abcdef0123456789abcdef01234567")
            // The video hash holds one of the two background slots for up to two minutes on a slow swarm.
            val hash = async { session.readBackground(layout.files[0], 0, 4) }; runCurrent()
            val englishIo = HeldDispatcher()
            val english = launchReplacing(null) { withContext(englishIo) { session.readBackground(layout.files[1], 0, 6) } }
            runCurrent(); englishIo.flush(); runCurrent()
            assertEquals(setOf(0, 3, 4), backend.background)
            // The user picks French while English loads. English's unwinding has not run yet, so a read started
            // right away finds both slots taken.
            english.cancel()
            val early = runCatching { session.readBackground(layout.files[2], 0, 6) }.exceptionOrNull() as? TorrentSessionException
            assertEquals(TorrentSessionFailure.LIMIT, early?.failure)
            val frenchIo = HeldDispatcher()
            var french: Result<ByteArray>? = null
            launchReplacing(english) { french = runCatching { withContext(frenchIo) { session.readBackground(layout.files[2], 0, 6) } } }
            runCurrent(); frenchIo.flush(); runCurrent()
            assertNull("waits for the replaced read to unwind", french)
            englishIo.flush(); runCurrent() // English gives its slot back; French starts only now.
            frenchIo.flush(); runCurrent()
            assertEquals(setOf(0, 4, 5), backend.background)
            for (index in 4..5) {
                backend.events.piece(backend.backgroundRequests.last().first, index, piece(index))
                frenchIo.flush(); runCurrent()
            }
            assertArrayEquals(byteArrayOf(18, 19, 20, 21, 22, 23), french!!.getOrThrow())
            hash.cancelAndJoin()
        } finally {
            session.close()
            root.deleteRecursively()
        }
    }

    @Test fun aReplacementCancelledWhileWaitingStillKeepsTheOrder() = runTest {
        val unwound = CompletableDeferred<Unit>()
        val first = launch { try { awaitCancellation() } finally { withContext(NonCancellable) { unwound.await() } } }
        runCurrent()
        val second = launchReplacing(first) { error("never started") }
        runCurrent()
        val started = mutableListOf<String>()
        val third = launchReplacing(second) { started += "third" }
        runCurrent()
        assertTrue("the second load is cancelled but still waiting for the first", started.isEmpty() && !second.isCompleted)
        unwound.complete(Unit); runCurrent()
        assertEquals(listOf("third"), started)
        assertTrue(first.isCancelled && second.isCancelled && third.isCompleted && !third.isCancelled)
    }

    @Test fun onlyATorrentReadWaitsForTheReplacedTorrentRead() = runTest {
        val loads = SubtitleLoads(this)
        val started = mutableListOf<String>()
        /** A cancelled load whose unwinding has not finished: a torrent read's finally, or a stalled body read. */
        fun stuck(unwound: CompletableDeferred<Unit>): suspend CoroutineScope.() -> Unit =
            { try { awaitCancellation() } finally { withContext(NonCancellable) { unwound.await() } } }
        val torrentUnwound = CompletableDeferred<Unit>()
        loads.launch(torrentRead = true, stuck(torrentUnwound)).also { runCurrent() }.cancel()
        // An addon download holds no background-read slot: it never waits for the torrent read.
        loads.launch(torrentRead = false) { started += "addon" }
        runCurrent()
        assertEquals(listOf("addon"), started)
        val downloadUnwound = CompletableDeferred<Unit>()
        loads.launch(torrentRead = false, stuck(downloadUnwound)).also { runCurrent() }.cancel()
        // The next torrent read waits for the last torrent read only, not for the stalled download.
        loads.launch(torrentRead = true) { started += "torrent" }
        runCurrent()
        assertEquals(listOf("addon"), started)
        torrentUnwound.complete(Unit); runCurrent()
        assertEquals(listOf("addon", "torrent"), started)
        // A new session has slots of its own.
        val oldSession = CompletableDeferred<Unit>()
        loads.launch(torrentRead = true, stuck(oldSession)).also { runCurrent() }.cancel()
        loads.reset()
        loads.launch(torrentRead = true) { started += "next session" }
        runCurrent()
        assertEquals(listOf("addon", "torrent", "next session"), started)
        downloadUnwound.complete(Unit); oldSession.complete(Unit)
    }
}
