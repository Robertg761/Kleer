package app.kleer.playback.torrent

import org.junit.Assert.*
import org.junit.Test

class TorrentSelectionTest {
    private val files = listOf(TorrentFile(0, "../tiny.MKV", 0, 4), TorrentFile(1, "large.mp4", 4, 12), TorrentFile(2, "huge.zip", 16, 16))
    private val layout = TorrentLayout(8, 32, files)
    @Test fun explicitSmallerVideoWinsButNonvideoCannotBeSelected() {
        assertEquals(files[0], selectTorrentFile(layout, 0))
        val failure = assertThrows(TorrentReadException::class.java) { selectTorrentFile(layout, 2) }
        assertEquals(TorrentReadFailure.INVALID_FILE, failure.failure)
    }
    @Test fun invalidExplicitIndexDoesNotFallBack() {
        for (index in listOf(-1, 3, Int.MAX_VALUE)) {
            assertThrows(TorrentReadException::class.java) { selectTorrentFile(layout, index) }
        }
    }
    @Test fun absentIndexSelectsLargestRecognizedVideo() { assertEquals(files[1], selectTorrentFile(layout, null)) }
    @Test fun noRecognizedVideoFails() {
        assertThrows(TorrentReadException::class.java) { selectTorrentFile(TorrentLayout(8, 16, listOf(TorrentFile(0,"archive.zip",0,16))), null) }
    }
    @Test fun rejectsMalformedAndOverflowingMetadataBeforeReading() {
        val invalid = listOf(
            TorrentLayout(0, 1, listOf(TorrentFile(0, "x.mkv", 0, 1))),
            TorrentLayout(33 * 1024 * 1024, 1, listOf(TorrentFile(0, "x.mkv", 0, 1))),
            TorrentLayout(1, Long.MAX_VALUE, listOf(TorrentFile(0, "x.mkv", Long.MAX_VALUE-2, 10))),
            TorrentLayout(1, Int.MAX_VALUE.toLong()+2, listOf(TorrentFile(0, "x.mkv", 0, 1))),
            TorrentLayout(8, 1, listOf(TorrentFile(-1, "x.mkv", 0, 1))),
            TorrentLayout(8, 1, listOf(TorrentFile(0, "x.mkv", -1, 1)))
        )
        for (candidate in invalid) assertThrows(TorrentReadException::class.java) { selectTorrentFile(candidate, null) }
    }
}
