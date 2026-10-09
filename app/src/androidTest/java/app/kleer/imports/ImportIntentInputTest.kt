package app.kleer.imports

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import org.junit.Assert.*
import org.junit.Test

class ImportIntentInputTest {
    @Test fun coldAndWarmInputsStayPendingAndCredentialsAreConsumed() {
        val owner = PendingInputs()
        val magnet = "magnet:?xt=urn:btih:${"a".repeat(40)}"
        val cold = Intent(Intent.ACTION_VIEW, Uri.parse(magnet))
        owner.accept(cold)
        assertEquals(magnet, (owner.imported as ImportInput.Magnet).value)
        assertNull(owner.addon); assertNull(cold.data)
        // Reading retained owner on recreation cannot consume/restart metadata work.
        assertNotNull(owner.imported)
        val warm = Intent(Intent.ACTION_SEND).setType(ImportIntentInput.MIME)
            .putExtra(Intent.EXTRA_STREAM, Uri.parse("content://fixture/torrent"))
        warm.clipData = ClipData.newRawUri("Torrent", Uri.parse("content://fixture/torrent"))
        owner.accept(warm)
        assertEquals("content://fixture/torrent", (owner.imported as ImportInput.Document).uri)
        assertFalse(warm.hasExtra(Intent.EXTRA_STREAM)); assertNull(warm.clipData)
        val addon = Intent(Intent.ACTION_VIEW, Uri.parse("stremio://fixture/manifest.json"))
        owner.accept(addon); assertNull(owner.imported); assertEquals("stremio://fixture/manifest.json", owner.addon)
    }
    @Test fun onlyExplicitTorrentContentIntentsAreDocuments() {
        assertNull(ImportIntentInput.read(Intent(Intent.ACTION_VIEW, Uri.parse("https://fixture/video.torrent"))))
        assertNull(ImportIntentInput.read(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("file:///private/file"), ImportIntentInput.MIME)))
        assertNull(ImportIntentInput.read(Intent(Intent.ACTION_VIEW, Uri.parse("content://fixture/file"))))
        val document = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://fixture/file"), ImportIntentInput.MIME)
        assertTrue(ImportIntentInput.read(document) is ImportInput.Document)
        val shared = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "magnet:?invalid")
        assertTrue(ImportIntentInput.read(shared) is ImportInput.Magnet)
    }
    @Test fun documentReaderStopsAtBoundPlusOneAndKeepsExactBytes() {
        val fixture = byteArrayOf(1, 2, 3, 4)
        assertArrayEquals(fixture, readTorrentBytes(java.io.ByteArrayInputStream(fixture), 4))
        var reads = 0
        val endless = object : java.io.InputStream() { override fun read(): Int { reads++; return 1 } }
        assertThrows(IllegalArgumentException::class.java) { readTorrentBytes(endless, 4) }
        assertEquals(5, reads)
    }
}
