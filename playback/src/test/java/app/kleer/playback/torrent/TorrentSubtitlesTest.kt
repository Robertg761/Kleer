package app.kleer.playback.torrent

import app.kleer.playback.languageTagForWord
import app.kleer.playback.normalizePlaybackLanguage
import org.junit.Assert.*
import org.junit.Test

class TorrentSubtitlesTest {
    private val gib = 1L shl 30
    /** Consecutive files: (path, size). */
    private fun layout(vararg files: Pair<String, Long>): TorrentLayout {
        var offset = 0L
        val list = files.mapIndexed { index, (path, size) -> TorrentFile(index, path, offset, size).also { offset += size } }
        return TorrentLayout(1 shl 20, offset, list)
    }
    private fun TorrentLayout.file(path: String) = files.single { it.path == path }
    private fun candidates(layout: TorrentLayout, video: String, hint: Pair<Int, Int>? = null) =
        torrentSubtitleCandidates(layout, layout.file(video), hint)
    /** The one candidate for [subtitle] next to "movie.mkv". */
    private fun parsed(subtitle: String, video: String = "Movie/movie.mkv"): TorrentSubtitleCandidate =
        candidates(layout(video to 2 * gib, subtitle to 40_000L), video).single()

    @Test fun languageAndFlagsComeFromTheFileName() {
        fun check(path: String, language: String?, forced: Boolean = false, sdh: Boolean = false) {
            val candidate = parsed(path)
            assertEquals(path, language, candidate.language)
            assertEquals("$path forced", forced, candidate.forced)
            assertEquals("$path SDH", sdh, candidate.hearingImpaired)
            candidate.language?.let { assertEquals("$path tag must be storable", it, normalizePlaybackLanguage(it)) }
        }
        check("Movie/Subs/English.srt", "en")
        check("Movie/Subs/2_English.srt", "en")
        check("Movie/Subs/3_English_SDH.srt", "en", sdh = true)
        check("Movie/movie.en.forced.srt", "en", forced = true)
        check("Movie/movie.eng.sdh.srt", "en", sdh = true)
        check("Movie/movie.en.hi.srt", "en", sdh = true)
        check("Movie/movie.hi.srt", "hi")
        check("Movie/movie.pt-BR.srt", "pt-br")
        check("Movie/movie.pob.srt", "pt-br")
        check("Movie/Subs/Brazilian.srt", "pt-br")
        check("Movie/Subs/Brazilian Portuguese.srt", "pt-br")
        check("Movie/movie.chi.srt", "zh")
        check("Movie/movie.zh-Hant.srt", "zh-hant")
        check("Movie/movie.chs.ass", "zh-hans")
        check("Movie/Subs/Spanish (Latin America).srt", "es-419")
        check("Movie/movie.lat.srt", "es-419")
        check("Movie/movie.es-419.srt", "es-419")
        check("Movie/movie.ger.srt", "de")
        check("Movie/Subs/Français.srt", "fr")
        check("Movie/Subs/Русский.srt", "ru")
        check("Movie/Subs/English.Signs.Songs.ass", "en", forced = true)
        check("Movie/movie.forced.srt", null, forced = true)
        check("Movie/movie.srt", null)
        // A language name elsewhere in the name, after a word that is not a language.
        check("Movie/Subs/movie.English.WEB.srt", "en")
    }

    @Test fun aLanguageFolderLabelsTheFilesInIt() {
        assertEquals("fr", parsed("Movie/Subs/French/movie.srt").language)
        assertEquals("fr", parsed("Movie/Subs/French/movie.forced.srt").language)
        assertTrue(parsed("Movie/Subs/French/movie.forced.srt").forced)
        // A release folder is not a language folder.
        assertNull(parsed("Movie/Subs/movie.srt").language)
    }

    @Test fun titleWordsAreNotALanguage() {
        val video = "The.English.Patient.1996/The.English.Patient.1996.mkv"
        assertNull(parsed("The.English.Patient.1996/The.English.Patient.1996.srt", video).language)
        assertNull(parsed("The.English.Patient.1996/Subs/The.English.Patient.1996.1080p.srt", video).language)
        assertEquals("en", parsed("The.English.Patient.1996/The.English.Patient.1996.eng.srt", video).language)
        // Short words are never guessed: "It" is not Italian unless it is the language suffix.
        assertNull(parsed("It.2017/Subs/It.2017.srt", "It.2017/It.2017.mkv").language)
    }

    @Test fun unknownLanguageKeepsTheFileName() {
        val candidate = parsed("Movie/movie.srt")
        assertNull(candidate.language)
        assertEquals("movie.srt", candidate.name)
    }

    private val pack = layout(*(1..10).map { "Show.S01.1080p/Show.S01E%02d.1080p.WEB.mkv".format(it) to gib + it * 1000L }.toTypedArray(),
        "Show.S01.1080p/Subs/Show.S01E03.1080p.WEB/2_English.srt" to 50_000L,
        "Show.S01.1080p/Subs/Show.S01E03.1080p.WEB/3_English.srt" to 60_000L,
        "Show.S01.1080p/Subs/Show.S01E04.1080p.WEB/2_English.srt" to 50_000L,
        "Show.S01.1080p/Show.S01E03.1080p.WEB.en.srt" to 40_000L,
        "Show.S01.1080p/Show.S01E04.1080p.WEB.en.srt" to 40_000L,
        "Show.S01.1080p/Subs/English.srt" to 40_000L,
        "Show.S01.1080p/Subs/S01E03.fr.srt" to 40_000L)

    @Test fun seasonPackOffersOnlyTheSelectedEpisodesSubtitles() {
        val found = candidates(pack, "Show.S01.1080p/Show.S01E03.1080p.WEB.mkv", 1 to 3)
        assertEquals(listOf(
            "Show.S01.1080p/Show.S01E03.1080p.WEB.en.srt", // Same name, same folder.
            "Show.S01.1080p/Subs/Show.S01E03.1080p.WEB/2_English.srt", // Folder named after the video.
            "Show.S01.1080p/Subs/Show.S01E03.1080p.WEB/3_English.srt",
            "Show.S01.1080p/Subs/S01E03.fr.srt", // Same episode token.
        ), found.map { it.file.path })
        assertEquals(listOf("en", "en", "en", "fr"), found.map { it.language })
    }

    @Test fun episodeFormsAndHintsMatch() {
        val other = layout("Show/Show.3x03.mkv" to gib, "Show/Show.3x04.mkv" to gib,
            "Show/Subs/Show - Season 3 Episode 3.srt" to 1000L, "Show/Subs/Show - Season 3 Episode 4.srt" to 1000L, "Show/Subs/3x03.de.srt" to 1000L)
        assertEquals(listOf("Show/Subs/3x03.de.srt", "Show/Subs/Show - Season 3 Episode 3.srt"),
            candidates(other, "Show/Show.3x03.mkv").map { it.file.path })
        // An explicit file index without a hint: the video's own name decides.
        val named = layout("Pack/Episode A.mkv" to gib, "Pack/Episode B.mkv" to gib, "Pack/Subs/S02E05.srt" to 1000L, "Pack/Subs/S02E06.srt" to 1000L)
        assertTrue(candidates(named, "Pack/Episode A.mkv").isEmpty())
        assertEquals(listOf("Pack/Subs/S02E05.srt"), candidates(named, "Pack/Episode A.mkv", 2 to 5).map { it.file.path })
    }

    @Test fun moviesOfferLooseSubtitlesButSamplesDoNotMakeAPack() {
        val movie = layout("Movie (2020)/Movie.2020.1080p.mkv" to 4 * gib, "Movie (2020)/Sample/sample.mkv" to 30_000_000L,
            "Movie (2020)/Subs/English.srt" to 40_000L, "Movie (2020)/Subs/S01E02.srt" to 40_000L, "Movie (2020)/Extras/notes.srt" to 1000L,
            "Movie (2020)/Movie.2020.1080p.en.forced.srt" to 2000L, "Movie (2020)/Movie.2020.1080p.en.srt" to 40_000L)
        val found = candidates(movie, "Movie (2020)/Movie.2020.1080p.mkv")
        assertEquals(listOf("Movie (2020)/Movie.2020.1080p.en.srt", "Movie (2020)/Movie.2020.1080p.en.forced.srt",
            "Movie (2020)/Subs/English.srt", "Movie (2020)/Extras/notes.srt"), found.map { it.file.path })
        assertEquals(listOf(100, 100, 50, 40), found.map { it.score })
    }

    @Test fun onlyTextFormatsWithinSizeLimitsAreOffered() {
        val movie = layout("movie.mkv" to 4 * gib, "movie.idx" to 100_000L, "movie.sub" to 900_000L,
            "movie.en.sub" to 50_000L, "movie.fr.sub" to 3_000_000L, "movie.sup" to 20_000_000L, "movie.zip" to 40_000L,
            "movie.rar" to 40_000L, "movie.txt" to 40_000L, "movie.smi" to 40_000L, "movie.de.srt" to 9_000_000L,
            "movie.it.srt" to 0L, "movie.es.ass" to 100_000L, "movie.nl.vtt" to 1_000L, "movie.ja.ttml" to 1_000L, "movie.ko.dfxp" to 1_000L)
        assertEquals(setOf("movie.en.sub", "movie.es.ass", "movie.nl.vtt", "movie.ja.ttml", "movie.ko.dfxp"),
            candidates(movie, "movie.mkv").map { it.file.path }.toSet())
        assertTrue(isTorrentSubtitleFile(movie.file("movie.en.sub")))
        assertFalse(isTorrentSubtitleFile(movie.file("movie.fr.sub")))
        assertFalse(isTorrentSubtitleFile(movie.file("movie.de.srt")))
        assertFalse(isTorrentSubtitleFile(movie.file("movie.it.srt")))
    }

    @Test fun nonForcedComeFirstAndTheListIsCapped() {
        val many = layout("movie.mkv" to 4 * gib, *(0 until 60).map { "Subs/$it.srt" to 1000L }.toTypedArray(),
            "movie.en.forced.srt" to 1000L, "movie.en.srt" to 1000L)
        val found = candidates(many, "movie.mkv")
        assertEquals(40, found.size)
        assertEquals(listOf("movie.en.srt", "movie.en.forced.srt"), found.take(2).map { it.file.path })
    }

    private val seasons = layout("Show/Season 1/Show - 01.mkv" to gib, "Show/Season 1/Show - 02.mkv" to gib + 1,
        "Show/Season 2/Show - 01.mkv" to gib + 2, "Show/Season 2/Show - 02.mkv" to gib + 3,
        "Show/Season 1/Show - 01.fr.srt" to 1000L, "Show/Season 2/Show - 01.fr.srt" to 1000L,
        "Show/Season 1/Subs/Show - 01.en.ass" to 1000L, "Show/Season 2/Subs/Show - 01.en.ass" to 1000L,
        "Show/Subs/Season 2/Show - 01.es.srt" to 1000L,
        "Show/Subs/Show - 01.de.srt" to 1000L) // Season 1's or season 2's? Offered for neither.

    @Test fun seasonFoldersWithTheSameEpisodeNamesKeepTheirOwnSubtitles() {
        for (hint in listOf(2 to 1, null)) {
            assertEquals("hint $hint", listOf("Show/Season 2/Show - 01.fr.srt", "Show/Season 2/Subs/Show - 01.en.ass",
                "Show/Subs/Season 2/Show - 01.es.srt"), candidates(seasons, "Show/Season 2/Show - 01.mkv", hint).map { it.file.path })
        }
        for (hint in listOf(1 to 1, null)) {
            assertEquals("hint $hint", listOf("Show/Season 1/Show - 01.fr.srt", "Show/Season 1/Subs/Show - 01.en.ass"),
                candidates(seasons, "Show/Season 1/Show - 01.mkv", hint).map { it.file.path })
        }
        assertEquals(listOf("fr", "en", "es"), candidates(seasons, "Show/Season 2/Show - 01.mkv", 2 to 1).map { it.language })
        assertTrue(candidates(seasons, "Show/Season 2/Show - 02.mkv", 2 to 2).isEmpty())
        // A folder named after the video under another season's folder is not this video's either.
        val nested = layout("Show/Season 1/Episode 1.mkv" to gib, "Show/Season 1/Episode 2.mkv" to gib + 1,
            "Show/Season 2/Episode 1.mkv" to gib + 2, "Show/Subs/Season 1/Episode 1/English.srt" to 1000L,
            "Show/Subs/Season 2/Episode 1/English.srt" to 1000L, "Show/Subs/Specials/Episode 1/English.srt" to 1000L)
        for (hint in listOf(1 to 1, null)) {
            assertEquals("hint $hint", listOf("Show/Subs/Season 1/Episode 1/English.srt"),
                candidates(nested, "Show/Season 1/Episode 1.mkv", hint).map { it.file.path })
        }
        assertEquals(listOf("Show/Subs/Season 2/Episode 1/English.srt"), candidates(nested, "Show/Season 2/Episode 1.mkv").map { it.file.path })
    }

    @Test fun perEpisodeFoldersWithAGenericVideoNameKeepTheirOwnSubtitles() {
        val folders = layout("Show.S01E03/video.mkv" to gib, "Show.S01E04/video.mkv" to gib + 1,
            "Show.S01E03/video.en.srt" to 1000L, "Show.S01E04/video.en.srt" to 1000L, "Show.S01E04/Subs/video.fr.srt" to 1000L,
            "Subs/Show.S01E03/video.de.srt" to 1000L, "Subs/Show.S01E04/video.de.srt" to 1000L, "Subs/S01E04.it.srt" to 1000L)
        for (hint in listOf(1 to 3, null)) {
            assertEquals("hint $hint", listOf("Show.S01E03/video.en.srt", "Subs/Show.S01E03/video.de.srt"),
                candidates(folders, "Show.S01E03/video.mkv", hint).map { it.file.path })
        }
        assertEquals(listOf("Show.S01E04/video.en.srt", "Show.S01E04/Subs/video.fr.srt", "Subs/Show.S01E04/video.de.srt", "Subs/S01E04.it.srt"),
            candidates(folders, "Show.S01E04/video.mkv").map { it.file.path })
    }

    @Test fun aFolderForARangeOfEpisodesNamesNoneOfThem() {
        val range = layout(*(1..10).map { "X/Show.S01E01-E10.1080p/Show.S01E%02d.mkv".format(it) to gib + it }.toTypedArray(),
            "X/Show.S01E01-E10.1080p/Subs/Show.S01E05.srt" to 1000L, "X/Show.S01E01-E10.1080p/Subs/English.srt" to 1000L,
            "X/Show.S01E01-E10.1080p/Subs/S01E01/English.srt" to 1000L)
        assertEquals(listOf("X/Show.S01E01-E10.1080p/Subs/S01E01/English.srt"),
            candidates(range, "X/Show.S01E01-E10.1080p/Show.S01E01.mkv").map { it.file.path })
        assertEquals(listOf("X/Show.S01E01-E10.1080p/Subs/Show.S01E05.srt"),
            candidates(range, "X/Show.S01E01-E10.1080p/Show.S01E05.mkv").map { it.file.path })
        // A video name with its episode: the same name elsewhere (another quality) is still this episode's.
        val qualities = layout("Show/1080p/Show.S01E01.mkv" to 2 * gib, "Show/720p/Show.S01E01.mkv" to gib, "Show/1080p/Show.S01E02.mkv" to 2 * gib,
            "Show/Subs/Show.S01E01.en.srt" to 1000L, "Show/Subs.S01E01-E02/Show.S01E01.fr.srt" to 1000L)
        assertEquals(listOf("Show/Subs.S01E01-E02/Show.S01E01.fr.srt", "Show/Subs/Show.S01E01.en.srt"),
            candidates(qualities, "Show/720p/Show.S01E01.mkv").map { it.file.path })
    }

    @Test fun fullSubtitlesComeBeforeSdhAndForcedInEveryNamingStyle() {
        val movie = layout("Movie/Movie.mkv" to 4 * gib, "Movie/Movie.en.sdh.srt" to 1000L, "Movie/Movie.en.forced.srt" to 1000L,
            "Movie/Movie.en.srt" to 1000L, "Movie/Subs/English.SDH.srt" to 1000L, "Movie/Subs/English (SDH).srt" to 1000L,
            "Movie/Subs/English.srt" to 1000L, "Movie/Subs/Chinese (Traditional).srt" to 1000L, "Movie/Subs/Chinese (Simplified).srt" to 1000L)
        val found = candidates(movie, "Movie/Movie.mkv")
        assertEquals(listOf("Movie/Movie.en.srt", "Movie/Movie.en.sdh.srt", "Movie/Movie.en.forced.srt",
            "Movie/Subs/Chinese (Simplified).srt", "Movie/Subs/Chinese (Traditional).srt", "Movie/Subs/English.srt",
            "Movie/Subs/English (SDH).srt", "Movie/Subs/English.SDH.srt"), found.map { it.file.path })
        assertEquals(listOf(false, true, false, false, false, false, true, true), found.map { it.hearingImpaired })
        assertEquals(listOf("zh-hans", "zh-hant"), found.filter { it.file.path.contains("Chinese") }.map { it.language })
    }

    private val languageNames = listOf("English", "French", "German", "Italian", "Spanish", "Portuguese", "Dutch", "Swedish",
        "Danish", "Norwegian", "Finnish", "Polish", "Czech", "Slovak", "Hungarian", "Romanian", "Bulgarian", "Greek", "Turkish",
        "Russian", "Ukrainian", "Hebrew", "Arabic", "Persian", "Hindi", "Albanian", "Tamil", "Telugu", "Thai", "Vietnamese",
        "Indonesian", "Malay", "Japanese", "Korean", "Chinese", "Croatian", "Serbian", "Slovenian", "Estonian", "Latvian",
        "Lithuanian", "Icelandic", "Catalan", "Basque", "Galician")

    @Test fun numberedSubpacksKeepEveryLanguageAndTheWantedOnesFirst() {
        val subpack = layout("Movie/Movie.mkv" to 4 * gib,
            *languageNames.mapIndexed { index, name -> "Movie/Subs/${index + 2}_$name.srt" to 1000L }.toTypedArray())
        val found = candidates(subpack, "Movie/Movie.mkv")
        assertEquals(45, subpack.files.size - 1)
        assertEquals(40, found.size)
        assertEquals(40, found.mapNotNull { it.language }.toSet().size)
        // Numbers compare as numbers: 2_ to 41_ stay, in order; the plain path order dropped 5_ to 9_ instead.
        assertEquals((2..41).map { "Movie/Subs/${it}_${languageNames[it - 2]}.srt" }, found.map { it.file.path })
        // The remembered and device languages are never what is cut.
        val galician = languageTagForWord("Galician")!!
        val kept = torrentSubtitleCandidates(subpack, subpack.file("Movie/Movie.mkv"), null, listOf(galician, "eu"))
        assertEquals((2..39).map { "Movie/Subs/${it}_${languageNames[it - 2]}.srt" } + listOf("Movie/Subs/45_Basque.srt", "Movie/Subs/46_Galician.srt"),
            kept.map { it.file.path })
    }

    @Test fun oneLanguageWithManyFilesCannotCrowdOutTheOthers() {
        val english = (1..30).map { "Movie/Subs/${it}_English.srt" to 1000L }
        val others = languageNames.drop(1).take(15).mapIndexed { index, name -> "Movie/Subs/${index + 31}_$name.srt" to 1000L }
        val subpack = layout("Movie/Movie.mkv" to 4 * gib, *(english + others).toTypedArray())
        val found = candidates(subpack, "Movie/Movie.mkv")
        assertEquals(40, found.size)
        assertEquals(others.map { it.first }, found.filter { it.language != "en" }.map { it.file.path })
        // Every language's first four, then the rest round by round: 25 of the 30 English files, the first ones.
        assertEquals((1..25).map { "Movie/Subs/${it}_English.srt" }, found.filter { it.language == "en" }.map { it.file.path })
    }

    @Test fun namesCompareNumbersByValueAndSeasonsAreReadFromFolders() {
        assertTrue(naturalCompare("subs/2_english.srt", "subs/10_french.srt") < 0)
        assertTrue(naturalCompare("subs/10_french.srt", "subs/9_german.srt") > 0)
        assertTrue(naturalCompare("Subs/b.srt", "subs/A.srt") > 0)
        assertEquals(0, naturalCompare("e01", "e1"))
        assertTrue(naturalCompare("show - 01", "show - 01.en") < 0)
        assertEquals(setOf(2), seasonTokens("Season 2"))
        assertEquals(setOf(2), seasonTokens("Show.S02.1080p.WEB"))
        assertEquals(setOf(1), seasonTokens("Show.S01E04"))
        assertEquals(setOf(3), seasonTokens("Staffel 3"))
        assertEquals(setOf(0), seasonTokens("Specials"))
        assertTrue(seasonTokens("Subs").isEmpty() && seasonTokens("Movie.2020.x264-GRP").isEmpty() && seasonTokens("Special Features").isEmpty())
    }

    @Test fun episodeTokensShareTheSelectionPatterns() {
        assertEquals(setOf(1 to 3), episodeTokens("Show.S01E03.1080p"))
        assertEquals(setOf(3 to 3), episodeTokens("Show 3x03"))
        assertEquals(setOf(1 to 3), episodeTokens("Show Season 1 Episode 3"))
        assertEquals(setOf(10 to 3), episodeTokens("Season 10 Episode 3")) // Not season 1.
        assertTrue(episodeTokens("Movie.1920x1080.720x480.x264").isEmpty())
        assertTrue(episodeTokens("Show.S01E030").none { it == 1 to 3 })
    }
}
