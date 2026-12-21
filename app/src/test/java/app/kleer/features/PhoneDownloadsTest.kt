package app.kleer.features

import app.kleer.browse.rankedSources
import app.kleer.core.StreamDescriptor
import app.kleer.core.StreamGroup
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneDownloadsTest {
    private class FakeTransfers : Transfers {
        val enqueued = mutableListOf<TransferRequest>()
        val statuses = HashMap<Long, TransferStatus>()
        val removed = mutableListOf<Long>()
        val folder = HashSet<String>()
        var free = 10_000_000_000L
        override fun enqueue(request: TransferRequest): Long { enqueued += request; folder += request.fileName; return enqueued.size.toLong() }
        override fun query(ids: Collection<Long>) = ids.mapNotNull { id -> statuses[id]?.let { id to it } }.toMap()
        override fun remove(id: Long) { removed += id; statuses.remove(id) }
        override fun files(): Set<String> = folder.toSet()
        override fun deleteFile(name: String) { folder -= name }
        override fun renameFile(from: String, to: String): Boolean = folder.remove(from).also { if (it) folder += to }
        override fun freeBytes() = free
    }

    private fun store(): Pair<DownloadStore, () -> String?> {
        var saved: String? = null
        return DownloadStore({ saved }, { saved = it }) to { saved }
    }

    private fun record(key: String, sys: Long, state: DownloadState = DownloadState.Queued, file: String = "$key.mkv") =
        DownloadRecord(key, "movie", key, key, "Film $key", null, null, file, sys, state)

    @Test fun storeKeepsRecordsAcrossReadsAndRemoves() {
        val (s, saved) = store()
        s.put(record("a", 1)); s.put(record("b", 2).copy(episodeLabel = "S1 E2 · Pilot", type = "series"))
        val again = DownloadStore({ saved() }, {})
        assertEquals(listOf("b", "a"), again.all().map { it.key })
        assertEquals("S1 E2 · Pilot", again.get("b")!!.episodeLabel)
        s.remove("a"); s.remove("b")
        assertNull(saved())
        assertFalse(saved().orEmpty().contains("http"))
    }

    @Test fun refreshFollowsStatesAndHandsOverFinishedFiles() {
        val (s, _) = store(); val t = FakeTransfers()
        s.put(record("a", 1)); s.put(record("b", 2)); s.put(record("c", 3))
        t.folder += setOf("a.mkv", "b.mkv", "c.mkv")
        t.statuses[1] = TransferStatus(DownloadState.Downloading, 50_000_000, 200_000_000)
        t.statuses[2] = TransferStatus(DownloadState.Done, 300, 300)
        t.statuses[3] = TransferStatus(DownloadState.Failed, 0, -1, 1006)
        s.refresh(t)
        assertEquals(25, s.get("a")!!.percent)
        assertEquals("Downloading · 25% · 200 MB", downloadStatusWords(s.get("a")!!))
        val b = s.get("b")!!
        assertEquals(DownloadState.Done, b.state); assertEquals(-1L, b.systemId); assertEquals("kept-b.mkv", b.fileName)
        assertTrue("kept-b.mkv" in t.folder); assertTrue(2L in t.removed)
        assertEquals("Failed · Not enough space on the phone · Tap to try again", downloadStatusWords(s.get("c")!!))
        assertEquals(50_000_300L, s.usedBytes())
    }

    @Test fun expiredLinkIsAskedForOnceMore() {
        val (s, _) = store(); val t = FakeTransfers()
        s.put(record("a", 1))
        t.statuses[1] = TransferStatus(DownloadState.Failed, 0, -1, 403)
        val again = mutableListOf<DownloadRecord>()
        s.refresh(t) { again += it }
        assertEquals(1, again.size); assertEquals(1, s.get("a")!!.attempts); assertEquals(DownloadState.Queued, s.get("a")!!.state)
        assertTrue(shouldResolveAgain(410, 0)); assertFalse(shouldResolveAgain(403, 1)); assertFalse(shouldResolveAgain(1006, 0))
    }

    @Test fun reconcileDropsMissingFilesAndOrphans() {
        val (s, _) = store(); val t = FakeTransfers()
        s.put(record("gone", -1, DownloadState.Done, "kept-gone.mkv"))
        s.put(record("kept", -1, DownloadState.Done, "kept-kept.mkv"))
        s.put(record("forgot", 9))
        t.folder += setOf("kept-kept.mkv", "stray.mkv")
        s.reconcile(t)
        assertNull(s.get("gone")); assertEquals(DownloadState.Done, s.get("kept")!!.state)
        assertEquals(DownloadState.Failed, s.get("forgot")!!.state)
        assertEquals(setOf("kept-kept.mkv"), t.folder)
    }

    @Test fun anExpiredDownloadThatCannotStartAgainBecomesFailedNotStuckWaiting() {
        val (s, _) = store(); val t = FakeTransfers()
        s.put(record("a", 1)); s.put(record("b", 2))
        t.statuses[1] = TransferStatus(DownloadState.Failed, 0, -1, 410)
        t.statuses[2] = TransferStatus(DownloadState.Failed, 0, -1, 410)
        s.refresh(t)
        // "a": the fresh link could not be handed to the system (no connection, no room, no source).
        s.settleRestart("a", "No connection. Try again when the phone is online")
        assertEquals("Failed · No connection. Try again when the phone is online · Tap to try again", downloadStatusWords(s.get("a")!!))
        // "b": the app was closed before the fresh link was asked for; at the next start it can be tapped again.
        s.reconcile(t)
        assertEquals(DownloadState.Failed, s.get("b")!!.state)
        // A restart that did reach the system is left alone.
        s.put(record("c", 7)); t.statuses[7] = TransferStatus(DownloadState.Downloading, 1, 10)
        s.settleRestart("c", "ignored")
        assertEquals(DownloadState.Queued, s.get("c")!!.state)
    }

    @Test fun twoRefreshesAtOnceHandAFinishedFileOverOnce() {
        val (s, _) = store()
        val inQuery = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val t = object : Transfers by FakeTransfers() {
            val inner = FakeTransfers()
            var calls = java.util.concurrent.atomic.AtomicInteger()
            override fun query(ids: Collection<Long>): Map<Long, TransferStatus> {
                val answer = inner.query(ids)
                if (calls.incrementAndGet() == 1) { inQuery.countDown(); release.await(2, java.util.concurrent.TimeUnit.SECONDS) }
                return answer
            }
            override fun remove(id: Long) = inner.remove(id)
            override fun files() = inner.files()
            override fun renameFile(from: String, to: String) = inner.renameFile(from, to)
        }
        t.inner.folder += "a.mkv"; t.inner.statuses[1] = TransferStatus(DownloadState.Done, 300, 300)
        s.put(record("a", 1))
        // App start's reconcile and the Downloads page's poll, on two threads.
        val first = Thread { s.refresh(t) }.apply { start() }
        assertTrue(inQuery.await(2, java.util.concurrent.TimeUnit.SECONDS))
        val second = Thread { s.refresh(t) }.apply { start() }
        Thread.sleep(200); release.countDown()
        first.join(); second.join()
        assertEquals(DownloadState.Done, s.get("a")!!.state)
        assertEquals("kept-a.mkv", s.get("a")!!.fileName)
        assertEquals(setOf("kept-a.mkv"), t.inner.folder)
    }

    @Test fun freeSpace() {
        assertTrue(hasRoomFor(null, 0)); assertTrue(hasRoomFor(1_000_000_000, 2_000_000_000))
        assertFalse(hasRoomFor(1_900_000_000, 2_000_000_000))
    }

    private fun stream(name: String, url: String? = null, hash: String? = null, headers: Map<String, String> = emptyMap()) =
        StreamDescriptor("a", buildJsonObject {
            put("name", name); put("title", name)
            url?.let { put("url", it) }; hash?.let { put("infoHash", it) }
            if (headers.isNotEmpty()) putJsonObject("behaviorHints") { putJsonObject("proxyHeaders") { putJsonObject("request") { headers.forEach { (k, v) -> put(k, v) } } } }
        })

    @Test fun downloadTakesTheBestDirectLinkNeverATorrent() {
        val torrent = stream("Film 2160p", hash = "0123456789abcdef0123456789abcdef01234567")
        val direct720 = stream("[RD+] Film 720p", "https://debrid.example/a")
        val direct1080 = stream("[RD+] Film 1080p", "https://debrid.example/b")
        val secret = stream("[RD+] Film 2160p", "https://debrid.example/c", headers = mapOf("Authorization" to "x"))
        val ranked = rankedSources(listOf(StreamGroup("a", "tt1", "movie", listOf(torrent, direct720, direct1080, secret), false)), emptySet())
        assertEquals(direct1080.payload, downloadableSource(ranked, null) { true }!!.stream.payload)
        val onlyTorrent = rankedSources(listOf(StreamGroup("a", "tt1", "movie", listOf(torrent), false)), emptySet())
        assertNull(downloadableSource(onlyTorrent, null) { true })
        assertNull(downloadHeaders(secret))
        assertEquals(mapOf("User-Agent" to "K"), downloadHeaders(stream("x", "https://a.b/c", headers = mapOf("User-Agent" to "K"))))
    }

    @Test fun fileNamesCarryNoAddonText() {
        val name = DownloadRecord.fileNameFor("tt1/tt1:1:2", "MP4")
        assertTrue(name.endsWith(".mp4"))
        assertFalse(name.contains("tt1"))
        assertTrue(DownloadRecord.fileNameFor("tt9", "php?x").endsWith(".mkv"))
        assertFalse(DownloadRecord.fileNameFor("studio:42", "mp4") == DownloadRecord.fileNameFor("studio-42", "mp4"))
    }

    @Test fun duplicateAndStaleTransfersCannotReplaceTheCurrentRecord() {
        val s = store().first
        val first = s.reserve("a", false, false)!!
        assertNull(s.reserve("a", false, false))
        assertTrue(s.publish(record("a", 1, DownloadState.Done), first))
        assertNull(s.reserve("a", false, false))
        s.put(record("a", -1, DownloadState.Queued))
        val retry = s.reserve("a", false, true)!!
        assertTrue(s.owns("a", retry))
        s.remove("a")
        assertFalse(s.owns("a", retry))
        val next = s.reserve("a", false, false)!!
        assertFalse(s.publish(record("a", 2), retry))
        assertTrue(s.publish(record("a", 3), next))
        assertEquals(3L, s.get("a")!!.systemId)
    }

    @Test fun nothingOnATelevision() {
        assertFalse(DownloadTitleAction.placement.shows(television = true))
        assertFalse(DownloadEpisodeAction.placement.shows(television = true))
        assertTrue(DownloadTitleAction.placement.shows(television = false))
    }
}
