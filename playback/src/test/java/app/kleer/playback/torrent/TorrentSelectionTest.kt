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

    @Test fun filenameHintPicksTheNamedEpisodeInASeasonPack() {
        val pack = TorrentLayout(8, 400, listOf(TorrentFile(0, "Show/Show.S01E01.1080p.mkv", 0, 150),
            TorrentFile(1, "Show/Show.S01E02.1080p.mkv", 150, 120), TorrentFile(2, "Show/Show.S01E03.1080p.mkv", 270, 130)))
        assertEquals(1, selectTorrentFile(pack, null, "Show.S01E02.1080p.mkv").index)
        assertEquals(1, selectTorrentFile(pack, null, "show.s01e02.1080p.MP4").index) // same stem, different container
        assertEquals(0, selectTorrentFile(pack, null, "Other.S09E09.mkv").index) // unmatched hint: largest
        assertEquals(2, selectTorrentFile(pack, 2, "Show.S01E02.1080p.mkv").index) // explicit index wins
    }
    @Test fun unplayableContainersAreNeverAutoSelectedAndFailPrecisely() {
        val mixed = TorrentLayout(8, 300, listOf(TorrentFile(0, "movie.wmv", 0, 200), TorrentFile(1, "movie.mkv", 200, 100)))
        assertEquals(1, selectTorrentFile(mixed, null).index)
        val explicit = assertThrows(TorrentReadException::class.java) { selectTorrentFile(mixed, 0) }
        assertEquals(TorrentReadFailure.UNSUPPORTED_FORMAT, explicit.failure)
        val disc = TorrentLayout(8, 300, listOf(TorrentFile(0, "BDMV/STREAM/00800.m2ts", 0, 300)))
        assertEquals(TorrentReadFailure.UNSUPPORTED_FORMAT,
            assertThrows(TorrentReadException::class.java) { selectTorrentFile(disc, null) }.failure)
        assertTrue(isSupportedVideoFile(TorrentFile(0, "a.divx", 0, 1)))
        assertFalse(isSupportedVideoFile(TorrentFile(0, "a.rmvb", 0, 1)))
    }

    @Test fun episodeAndFileMustIncludePickTheRequestedEpisodeFromAPack() {
        val pack = TorrentLayout(8, 600, listOf(TorrentFile(0, "Show.S02E04.mkv", 0, 200),
            TorrentFile(1, "Show.S02E05.720p[x].mkv", 200, 150), TorrentFile(2, "extras/Show.2x06.mkv", 350, 100),
            TorrentFile(3, "Show.S12E05.mkv", 450, 150)))
        assertEquals(1, selectTorrentFile(pack, null, episode = 2 to 5).index)
        assertEquals(2, selectTorrentFile(pack, null, episode = 2 to 6).index)
        assertEquals(0, selectTorrentFile(pack, null, episode = 7 to 1).index) // no match: largest
        assertEquals(3, selectTorrentFile(pack, null, mustInclude = listOf("/s12e05/i")).index)
        assertEquals(1, selectTorrentFile(pack, null, mustInclude = listOf("S02E05")).index)
        assertEquals(1, selectTorrentFile(pack, null, mustInclude = listOf("720p[")).index) // invalid regex: substring
        assertEquals(0, selectTorrentFile(pack, null, mustInclude = listOf("nothing")).index) // no match: ignore filter
    }

    @Test fun aSampleIsNotPlayedInPlaceOfAnUnplayableMainVideo() {
        val layout = TorrentLayout(8, 2_000, listOf(TorrentFile(0, "Movie.2009.wmv", 0, 1_900), TorrentFile(1, "Sample/movie-sample.mkv", 1_900, 100)))
        assertEquals(TorrentReadFailure.UNSUPPORTED_FORMAT, assertThrows(TorrentReadException::class.java) { selectTorrentFile(layout, null) }.failure)
        val named = TorrentLayout(8, 2_000, listOf(TorrentFile(0, "Movie.m2ts", 0, 1_000), TorrentFile(1, "Trailer.mp4", 1_000, 900)))
        assertEquals(TorrentReadFailure.UNSUPPORTED_FORMAT,
            assertThrows(TorrentReadException::class.java) { selectTorrentFile(named, null, "Movie.m2ts") }.failure)
        assertEquals(1, selectTorrentFile(named, null).index) // comparable sizes: the playable file is fine
    }
}
