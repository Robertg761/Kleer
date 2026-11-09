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
        // Blu-ray clips play since the BDAV extractor; a lone disc clip is its disc's main clip.
        val disc = TorrentLayout(8, 300, listOf(TorrentFile(0, "BDMV/STREAM/00800.m2ts", 0, 300)))
        assertEquals(0, selectTorrentFile(disc, null).index)
        val image = TorrentLayout(8, 300, listOf(TorrentFile(0, "Movie.iso", 0, 300)))
        assertEquals(TorrentReadFailure.UNSUPPORTED_FORMAT, assertThrows(TorrentReadException::class.java) { selectTorrentFile(image, null) }.failure)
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
        // A loose .m2ts is an ordinary playable video now (it used to be refused as unplayable).
        val named = TorrentLayout(8, 2_000, listOf(TorrentFile(0, "Movie.m2ts", 0, 1_000), TorrentFile(1, "Trailer.mp4", 1_000, 900)))
        assertEquals(0, selectTorrentFile(named, null, "Movie.m2ts").index)
        assertEquals(0, selectTorrentFile(named, null).index)
        val image = TorrentLayout(8, 2_000, listOf(TorrentFile(0, "Movie.iso", 0, 1_000), TorrentFile(1, "Trailer.mp4", 1_000, 900)))
        assertEquals(TorrentReadFailure.UNSUPPORTED_FORMAT,
            assertThrows(TorrentReadException::class.java) { selectTorrentFile(image, null, "Movie.iso") }.failure)
        assertEquals(1, selectTorrentFile(image, null).index) // comparable sizes: the playable file is fine
    }

    private fun layout(vararg files: Pair<String, Long>): TorrentLayout {
        var offset = 0L
        return TorrentLayout(16 shl 20, files.sumOf { it.second }, files.mapIndexed { index, (path, size) -> TorrentFile(index, path, offset, size).also { offset += size } })
    }
    private fun failure(layout: TorrentLayout, hint: String? = null) =
        assertThrows(TorrentReadException::class.java) { selectTorrentFile(layout, null, hint) }.failure
    private val gb = 1_000_000_000L

    @Test fun aBlurayFolderPlaysOnlyADominantMainClip() {
        val extras = (1..12).map { "Movie/BDMV/STREAM/%05d.m2ts".format(it) to (100L + it * 15) * 1_000_000 }
        val dominant = layout(*(extras + ("Movie/BDMV/STREAM/00800.m2ts" to 30 * gb)).toTypedArray())
        assertEquals("Movie/BDMV/STREAM/00800.m2ts", selectTorrentFile(dominant, null).path)
        // Seamless branching: no clip holds 70% of the disc. Never play a fragment, nor a trailer instead.
        val split = layout("BDMV/STREAM/00001.m2ts" to 10 * gb, "BDMV/STREAM/00002.m2ts" to 9 * gb, "BDMV/STREAM/00003.m2ts" to 8 * gb)
        assertEquals(TorrentReadFailure.DISC_WITHOUT_MAIN, failure(split))
        val withTrailer = layout("BDMV/STREAM/00001.m2ts" to 10 * gb, "BDMV/STREAM/00002.m2ts" to 9 * gb,
            "BDMV/STREAM/00003.m2ts" to 8 * gb, "Trailer.mkv" to 300_000_000)
        assertEquals(TorrentReadFailure.DISC_WITHOUT_MAIN, failure(withTrailer))
        // The disc's total weighs in: a 2 GB bonus clip of disc 2 does not stand in for a 15 GB split film on disc 1.
        val bonus = layout("Disc1/BDMV/STREAM/00001.m2ts" to 6 * gb, "Disc1/BDMV/STREAM/00002.m2ts" to 5 * gb,
            "Disc1/BDMV/STREAM/00003.m2ts" to 4 * gb, "Disc2/BDMV/STREAM/00010.m2ts" to 2 * gb, "Disc2/BDMV/STREAM/00011.m2ts" to 100_000_000)
        assertEquals(TorrentReadFailure.DISC_WITHOUT_MAIN, failure(bonus))
        // Nor does a film-sized one: a 10 GB documentary (a main of disc 2) next to a film split 14/12/10 GB on disc 1.
        val disc1Extras = (1..6).map { "Disc1/BDMV/STREAM/%05d.m2ts".format(100 + it) to 150_000_000L }
        val bigBonus = layout(*(disc1Extras + listOf("Disc1/BDMV/STREAM/00001.m2ts" to 14 * gb, "Disc1/BDMV/STREAM/00002.m2ts" to 12 * gb,
            "Disc1/BDMV/STREAM/00003.m2ts" to 10 * gb, "Disc2/BDMV/STREAM/00010.m2ts" to 10 * gb,
            "Disc2/BDMV/STREAM/00011.m2ts" to gb)).toTypedArray())
        assertEquals(TorrentReadFailure.DISC_WITHOUT_MAIN, failure(bigBonus))
        // Twice its size in small pieces, or one fragment larger than it, is enough.
        val pieces = layout(*((1..9).map { "Disc1/BDMV/STREAM/%05d.m2ts".format(it) to 4 * gb } +
            listOf("Disc2/BDMV/STREAM/00010.m2ts" to 10 * gb)).toTypedArray())
        assertEquals(TorrentReadFailure.DISC_WITHOUT_MAIN, failure(pieces))
        val fragment = layout("Disc1/BDMV/STREAM/00001.m2ts" to 11 * gb, "Disc1/BDMV/STREAM/00002.m2ts" to 8 * gb,
            "Disc2/BDMV/STREAM/00010.m2ts" to 10 * gb)
        assertEquals(TorrentReadFailure.DISC_WITHOUT_MAIN, failure(fragment))
        // A dominant main still plays next to a split disc of its own size: a theatrical cut and a seamless-branched
        // extended cut, a 2D disc and a 3D disc (base and dependent views), or a film and a split bonus disc.
        val cuts = layout("Theatrical/BDMV/STREAM/00800.m2ts" to 30 * gb, "Theatrical/BDMV/STREAM/00001.m2ts" to gb,
            "Extended/BDMV/STREAM/00001.m2ts" to 18 * gb, "Extended/BDMV/STREAM/00002.m2ts" to 12 * gb,
            "Extended/BDMV/STREAM/00003.m2ts" to 5 * gb)
        assertEquals(0, selectTorrentFile(cuts, null).index)
        val threeD = layout("2D/BDMV/STREAM/00800.m2ts" to 30 * gb, "3D/BDMV/STREAM/00800.m2ts" to 20 * gb,
            "3D/BDMV/STREAM/00801.m2ts" to 12 * gb, "3D/BDMV/STREAM/00001.m2ts" to gb / 2)
        assertEquals(0, selectTorrentFile(threeD, null).index)
        val comparable = layout("Disc1/BDMV/STREAM/00800.m2ts" to 25 * gb, "Disc1/BDMV/STREAM/00001.m2ts" to gb,
            "Disc2/BDMV/STREAM/00001.m2ts" to 12 * gb, "Disc2/BDMV/STREAM/00002.m2ts" to 10 * gb, "Disc2/BDMV/STREAM/00003.m2ts" to 8 * gb)
        assertEquals(0, selectTorrentFile(comparable, null).index)
        // The addon's explicit index or a hint naming a clip is honoured, main or not.
        assertEquals(1, selectTorrentFile(split, 1).index)
        assertEquals(2, selectTorrentFile(split, null, "00003.m2ts").index)
        assertEquals("Movie/BDMV/STREAM/00001.m2ts", selectTorrentFile(dominant, null, "00001.m2ts").path)
        // A comparable remux next to a split disc is fine.
        val remux = layout("BDMV/STREAM/00001.m2ts" to 5 * gb, "BDMV/STREAM/00002.m2ts" to 4 * gb, "Movie.REMUX.mkv" to 20 * gb)
        assertEquals(2, selectTorrentFile(remux, null).index)
    }

    @Test fun discLayoutsAreRecognisedWhereverTheyLive() {
        val withSample = layout("Movie/BDMV/STREAM/00800.m2ts" to 20 * gb, "Movie/BDMV/STREAM/00001.m2ts" to gb / 2, "Sample/sample.mkv" to 50_000_000)
        assertEquals(0, selectTorrentFile(withSample, null).index)
        val twoDiscs = layout("Disc1/BDMV/STREAM/00800.m2ts" to 25 * gb, "Disc1/BDMV/STREAM/00001.m2ts" to gb,
            "Disc2/BDMV/STREAM/00010.m2ts" to 8 * gb, "Disc2/BDMV/STREAM/00011.m2ts" to gb / 2)
        assertEquals(0, selectTorrentFile(twoDiscs, null).index)
        assertEquals(setOf(0, 2), discMainFeatures(twoDiscs.files).map { it.index }.toSet())
        val lower = layout("movie/bdmv/stream/00800.M2TS" to 20 * gb, "movie/bdmv/stream/00001.m2ts" to 10 * gb)
        assertEquals(TorrentReadFailure.DISC_WITHOUT_MAIN, failure(lower)) // 67%: not dominant
        val avchd = layout("PRIVATE/AVCHD/BDMV/STREAM/00000.MTS" to 4 * gb, "PRIVATE/AVCHD/BDMV/STREAM/00001.MTS" to 200_000_000)
        assertEquals(0, selectTorrentFile(avchd, null).index)
        assertTrue(isDiscClip(TorrentFile(0, "PRIVATE/AVCHD/BDMV/STREAM/00000.MTS", 0, 1)))
        assertTrue(isDiscClip(TorrentFile(0, "Disc\\BDMV\\STREAM\\00000.m2ts", 0, 1)))
        assertFalse(isDiscClip(TorrentFile(0, "Movie.m2ts", 0, 1)))
        assertFalse(isDiscClip(TorrentFile(0, "BDMV/STREAM/SSIF/00800.ssif", 0, 1)))
        assertFalse(isDiscClip(TorrentFile(0, "NOTBDMV/STREAM/00800.m2ts", 0, 1)))
        // An episode disc (similar clips) is refused unless the addon names one.
        val episodes = layout("BDMV/STREAM/00001.m2ts" to 2 * gb, "BDMV/STREAM/00002.m2ts" to 2 * gb, "BDMV/STREAM/00003.m2ts" to 2 * gb)
        assertEquals(TorrentReadFailure.DISC_WITHOUT_MAIN, failure(episodes))
        assertEquals(listOf("Movie/BDMV/STREAM/00800.m2ts", "Sample/sample.mkv"), listableVideoFiles(withSample.files).map { it.path })
        assertEquals(emptyList<TorrentFile>(), listableVideoFiles(episodes.files))
    }
}
