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
    @Test fun aBlurayFolderListsOnlyItsMainClipBesideOrdinaryVideos() {
        val files = listOf(
            TorrentFile(0, "Movie/BDMV/STREAM/00001.m2ts", 0, 200_000_000),
            TorrentFile(1, "Movie/BDMV/STREAM/00800.m2ts", 200_000_000, 30_000_000_000),
            TorrentFile(2, "Movie/BDMV/STREAM/00002.m2ts", 30_200_000_000, 150_000_000),
            TorrentFile(3, "Movie/BDMV/CLIPINF/00800.clpi", 30_350_000_000, 1_000),
            TorrentFile(4, "Extras/Making of.mkv", 30_350_001_000, 900_000_000))
        val choices = importFiles(files, selectedIndex = 1)
        assertEquals(listOf(1, 4), choices.map { it.index })
        assertEquals("M2TS · 30 GB", choices.first().detail)
        // The selected file is always listed, even a clip the addon or the user picked by index.
        assertEquals(listOf(0, 1, 4), importFiles(files, selectedIndex = 0).map { it.index })
        assertEquals(listOf(1, 4), importFiles(files, selectedIndex = 3).map { it.index })
    }
}
