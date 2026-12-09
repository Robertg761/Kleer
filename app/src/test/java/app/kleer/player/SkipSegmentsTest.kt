package app.kleer.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Reading and reconciling the three intro databases, with answers recorded from them on 2026-12-02. */
class SkipSegmentsTest {
    private fun merge(durationMs: Long?, theIntroDb: String? = null, introDb: String? = null, skipDb: String? = null) =
        SkipSegmentMerge.merge(listOfNotNull(theIntroDb?.let { SkipSegmentParsers.theIntroDb(it, durationMs) },
            skipDb?.let(SkipSegmentParsers::skipDb), introDb?.let(SkipSegmentParsers::introDb)).flatten(), durationMs)

    @Test fun agreeingDatabasesGiveTheIntro() {
        // Breaking Bad S1E5: all three within a second of each other.
        val result = merge(2_890_000,
            theIntroDb = """{"tvdb_id":81189,"type":"tv","season":1,"episode":5,"intro":[{"start_ms":226728,"end_ms":243932}],"credits":[{"start_ms":2841481,"end_ms":null}]}""",
            introDb = """{"imdb_id":"tt0903747","intro":{"start_ms":227000,"end_ms":244000,"confidence":1},"recap":null,"outro":{"start_ms":2841000,"end_ms":2888000}}""",
            skipDb = """{"segments":{"intro":{"start_ms":227500,"end_ms":244500,"match":"agnostic","confidence":0.77},"recap":null,"outro":{"start_ms":2842000,"end_ms":2888000,"match":"agnostic"},"preview":null}}""")
        assertEquals(listOf(SkipSegment(SkipKind.INTRO, 226_728, 243_932)), result.segments)
        assertEquals(2_841_481L, result.creditsStartMs)
    }

    @Test fun twoAgreeingDatabasesOutvoteAnOddOne() {
        // The Mandalorian S1E1: IntroDB's lone answer is somewhere else entirely.
        val result = merge(2_440_000,
            theIntroDb = """{"intro":[{"start_ms":null,"end_ms":24806}]}""",
            introDb = """{"intro":{"start_ms":200000,"end_ms":207000},"recap":null,"outro":null}""",
            skipDb = """{"segments":{"intro":{"start_ms":0,"end_ms":21800,"match":"agnostic"}}}""")
        assertEquals(listOf(SkipSegment(SkipKind.INTRO, 0, 24_806)), result.segments)
    }

    @Test fun aTimingMeasuredOnThisReleaseBeatsAgreementOnAnother() {
        // Succession S2E3: TheIntroDB measured a 59:36 release; the other two match a release 26 s longer.
        val theIntroDb = """{"tvdb_id":338186,"group_duration_ms":3576000,"intro":[{"start_ms":134188,"end_ms":223059,"confidence":0.85,"submission_count":13}]}"""
        val introDb = """{"intro":{"start_ms":195000,"end_ms":287000},"recap":null,"outro":null}"""
        val skipDbOut = """{"segments":{"intro":{"start_ms":196700,"end_ms":286300,"match":"out-of-range"}}}"""
        assertEquals(134_188L, merge(3_577_000, theIntroDb, introDb, skipDbOut).segments.single().startMs)
        // On the longer release, TheIntroDB's timing is the odd one out.
        val skipDbExact = """{"segments":{"intro":{"start_ms":196700,"end_ms":286300,"match":"exact"}}}"""
        assertEquals(196_700L, merge(3_603_000, theIntroDb, introDb, skipDbExact).segments.single().startMs)
    }

    @Test fun implausibleAnswersAreIgnored() {
        val result = merge(2_900_000,
            // A zero-length recap (as TheIntroDB sometimes returns), an "intro" of eight minutes, credits at the start.
            theIntroDb = """{"intro":[{"start_ms":100000,"end_ms":580000}],"recap":[{"start_ms":0,"end_ms":0}],"credits":[{"start_ms":60000,"end_ms":null}]}""")
        assertEquals(emptyList<SkipSegment>(), result.segments)
        assertNull(result.creditsStartMs)
    }

    @Test fun aRecapAndTheIntroAreSeparateButOverlapsJoin() {
        val separate = merge(3_000_000,
            introDb = """{"intro":{"start_ms":90000,"end_ms":150000},"recap":{"start_ms":0,"end_ms":45000},"outro":null}""")
        assertEquals(listOf(SkipSegment(SkipKind.RECAP, 0, 45_000), SkipSegment(SkipKind.INTRO, 90_000, 150_000)), separate.segments)
        val joined = merge(3_000_000,
            introDb = """{"intro":{"start_ms":40000,"end_ms":100000},"recap":{"start_ms":0,"end_ms":45000},"outro":null}""")
        assertEquals(listOf(SkipSegment(SkipKind.RECAP, 0, 100_000)), joined.segments)
    }

    @Test fun theButtonGoesJustBeforeThePartEnds() {
        val segments = SkipSegments(listOf(SkipSegment(SkipKind.INTRO, 60_000, 120_000)))
        assertNull(segments.at(59_999))
        assertEquals(60_000L, segments.at(60_000)?.startMs)
        assertEquals(60_000L, segments.at(118_000)?.startMs)
        assertNull(segments.at(118_600))
    }

    @Test fun onlySeriesEpisodesWithAnImdbOrKitsuIdAreLookedUp() {
        assertEquals(SkipLookup("tt1586680", 3, 2), SkipLookup.of("series", "tt1586680", 3, 2))
        assertNull(SkipLookup.of("movie", "tt0111161", null, null))
        assertEquals(SkipLookup(null, 1, 2, kitsuId = "1376"), SkipLookup.of("series", "kitsu:1376", 1, 2))
        assertNull(SkipLookup.of("series", "anilist:1376", 1, 2))
        assertNull(SkipLookup.of("series", "tt1586680", null, 2))
    }

    @Test fun brokenAnswersReadAsNothing() {
        assertEquals(emptyList<Candidate>(), SkipSegmentParsers.skipDb("""{"imdb_id":"tt1"}"""))
        assertEquals(emptyList<Candidate>(), SkipSegmentParsers.introDb("""{"intro":null,"recap":null,"outro":null}"""))
        assertEquals(emptyList<Candidate>(), SkipSegmentParsers.theIntroDb("<html>oops</html>", null))
    }

    /** Issue #74: anime from Kitsu catalogs is looked up in AniSkip (answer recorded 2026-12-09 for MAL 1, episode 1). */
    @Test fun aniSkipGivesTheOpeningAndTheCreditsOfAnAnimeEpisode() {
        val body = """{"found":true,"results":[{"interval":{"startTime":57.397,"endTime":145.737},"skipType":"op","skipId":"7bc18974","episodeLength":1491.506},""" +
            """{"interval":{"startTime":1357.923,"endTime":1480},"skipType":"ed","skipId":"8aecea30","episodeLength":1480.155}],"message":"Successfully found skip times","statusCode":200}"""
        val result = SkipSegmentMerge.merge(SkipSegmentParsers.aniSkip(body, 1_491_000), 1_491_000)
        assertEquals(listOf(SkipSegment(SkipKind.INTRO, 57_397, 145_737)), result.segments)
        assertEquals(1_357_923L, result.creditsStartMs)
        assertEquals(emptyList<Candidate>(), SkipSegmentParsers.aniSkip("""{"found":false,"results":[]}""", null))
    }

    @Test fun kitsuMappingsGiveTheMyAnimeListId() {
        val body = """{"data":[{"id":"64108","type":"mappings","attributes":{"externalSite":"myanimelist/anime","externalId":"1"}}],"meta":{"count":1}}"""
        assertEquals("1", SkipSegmentParsers.kitsuMalId(body))
        assertNull(SkipSegmentParsers.kitsuMalId("""{"data":[{"attributes":{"externalSite":"anidb","externalId":"23"}}]}"""))
    }

    @Test fun kitsuEpisodesHaveSomethingToLookUp() {
        assertEquals(SkipLookup(null, 1, 7, kitsuId = "123"), SkipLookup.of("series", "kitsu:123", null, 7))
        assertEquals(SkipLookup("tt0903747", 1, 5), SkipLookup.of("series", "tt0903747", 1, 5))
        assertNull(SkipLookup.of("movie", "kitsu:123", null, 1))
        assertNull(SkipLookup.of("series", "kitsu:abc", null, 1))
        assertNull(SkipLookup.of("series", "tt0903747", null, 5))
    }
}
