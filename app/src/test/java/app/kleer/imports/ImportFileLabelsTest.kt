package app.kleer.imports

import app.kleer.playback.torrent.TorrentFile
import org.junit.Assert.*
import org.junit.Test

class ImportFileLabelsTest {
    @Test fun duplicateBasenamesKeepTheirDistinctRelativePaths() {
        val choices = importFiles(listOf(
            TorrentFile(0, "Disc1/video.mp4", 0, 30),
            TorrentFile(1, "Disc2\\video.mp4", 30, 40)))
        assertEquals(listOf("Disc1/video.mp4", "Disc2/video.mp4"), choices.map { it.name })
        assertEquals(listOf(0, 1), choices.map { it.index })
    }
    @Test fun untrustedFileLabelsRemoveTraversalAndPrivateAddresses() {
        val choices = importFiles(listOf(TorrentFile(0, "../../Disc1/https://secret.test/token/video.mp4", 0, 30)))
        assertFalse(choices.single().name.contains(".."))
        assertFalse(choices.single().name.contains("secret.test"))
    }
    @Test fun mixedTorrentProjectsOnlyPlayableVideosWithTypeAndSize() {
        val choices = importFiles(listOf(
            TorrentFile(0, "Movie.mp4", 0, 1_500_000),
            TorrentFile(1, "README.txt", 1_500_000, 200),
            TorrentFile(2, "cover.jpg", 1_500_200, 1_000),
            TorrentFile(3, "subs.srt", 1_501_200, 500),
            TorrentFile(4, "Disc2/Extra.MKV", 1_501_700, 2_000_000)))
        assertEquals(listOf(0, 4), choices.map { it.index })
        assertEquals(listOf("MP4 · 1.5 MB", "MKV · 2 MB"), choices.map { it.detail })
    }
}
