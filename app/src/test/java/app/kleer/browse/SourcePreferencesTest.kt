package app.kleer.browse

import app.kleer.core.StreamDescriptor
import app.kleer.core.StreamGroup
import app.kleer.playback.AlternativeRequest
import app.kleer.playback.PlaybackFailure
import app.kleer.settings.AppSettings
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class SourcePreferencesTest {
    private val english = setOf("en")
    private var links = 0
    private fun s(name: String, description: String = "", binge: String? = null, videoSize: Long? = null) = StreamDescriptor("a", buildJsonObject {
        put("name", name); put("description", description); put("url", "https://fixture.invalid/${links++}")
        if (binge != null || videoSize != null) putJsonObject("behaviorHints") {
            if (binge != null) put("bingeGroup", binge)
            if (videoSize != null) put("videoSize", videoSize)
        }
    })
    private fun film(vararg streams: StreamDescriptor) = listOf(StreamGroup("a", "film", "movie", streams.toList(), false))
    private fun episode(vararg streams: StreamDescriptor) = listOf(StreamGroup("a", "show:1:1", "series", streams.toList(), false))
    private fun order(groups: List<StreamGroup>, prefs: SourcePreferences) = rankedSources(groups, english, prefs).map { it.stream }

    @After fun unbind() = SourcePreferencesRuntime.bind(null)

    // Every ranking fixture the other ranking tests use, in one list: Comet, Torrentio and plain direct links, instant
    // and download-first, cams, tiny files, 60 fps re-encodes, Dolby Vision remuxes, foreign and multi-language releases.
    private val fixtures = listOf(
        s("[RD⚡] Comet 2160p", "📄 Film.2160p.UHD.BluRay.REMUX.DV.HDR.HEVC.TrueHD.Atmos.7.1.mkv\n💾 58.2 GB"),
        s("[RD⚡] Comet 2160p", "📄 Film.2160p.WEB-DL.DDP5.1.HDR.H.265.mkv\n💾 16 GB"),
        s("[RD⚡] Comet 1080p", "📄 Film.1080p.BluRay.x264.DTS-HD.MA.5.1.mkv\n💾 12.4 GB"),
        s("[RD⚡] Comet 1080p", "📄 Film.1080p.WEB.h264.mkv\n💾 4.1 GB"),
        s("[RD⚡] Comet 1080p", "📄 Film.1080p.WEBRip.x265.60fps.mkv\n💾 3 GB"),
        s("[RD⚡] Comet 720p", "📄 Film.720p.BRRip.x264.mkv\n💾 1.2 GB"),
        s("[RD⬇️] Comet 2160p", "📄 Film.2160p.REMUX.mkv\n💾 70 GB"),
        s("[RD download] Torrentio\n1080p", "Film.1080p.BluRay.mkv\n👤 40 💾 9 GB"),
        s("Torrentio\n4k", "Film.2160p.FRENCH.WEB-DL.mkv\n🇫🇷 👤 12 💾 20 GB"),
        s("Torrentio\n1080p", "Film.2019.1080p.JAPANESE.BluRay.mkv\n👤 3 💾 8 GB"),
        s("Torrentio\n1080p", "Film.2019.1080p.MULTi.WEB-DL.mkv\n👤 30 💾 6 GB"),
        s("Torrentio\n720p", "Film.2019.HDCAM.720p.mkv\n👤 300 💾 1 GB"),
        s("Direct 1080p", "sample 1080p 12 MB"),
        s("Direct", "Film"),
        s("Direct 480p", "Film.480p.DVDRip.mkv 700 MB"))

    /**
     * Today's order, frozen: main's `sourceOrder` (29f0e3e, StreamBadges.kt) as it stood before preferences: how soon it
     * starts, then the picture score. sourceTier and sourceScore themselves are not changed by this feature.
     */
    private val today = compareByDescending<RankedSource> { sourceTier(it.display) }.thenByDescending { sourceScore(it.display, it.foreign) }

    @Test fun withEveryPreferenceAtItsDefaultTheOrderIsTodays() {
        for (wanted in listOf(english, emptySet(), setOf("fr"))) for (groups in listOf(film(*fixtures.toTypedArray()),
            episode(*fixtures.toTypedArray()), film(*fixtures.reversed().toTypedArray()))) {
            val expected = rankedSources(groups, wanted, SourcePreferences.Default).map { it.stream }
            val reference = rankedSourcesToday(groups, wanted)
            assertEquals(reference, expected)
            // The fixtures do reorder something: the reference is not just the providers' own order.
            assertNotEquals(groups.flatMap { it.streams }.filter { describeStream(it).playable }, reference)
            // Through the runtime too: unbound, and bound to settings that hold nothing or the defaults written out.
            assertEquals(reference, rankedSources(groups, wanted).map { it.stream })
            val settings = AppSettings.inMemory()
            SourcePreferencesRuntime.bind(settings)
            assertEquals(reference, rankedSources(groups, wanted).map { it.stream })
            SourcePreferences.store(settings, SourcePreferences.Default)
            assertEquals(reference, rankedSources(groups, wanted).map { it.stream })
            SourcePreferencesRuntime.bind(null)
            assertSame(bestSource(rankedSources(groups, wanted, SourcePreferences.Default), null, null) { true }?.stream,
                bestSource(groups, wanted = wanted)?.stream)
            assertTrue(rankedSources(groups, wanted, SourcePreferences.Default).none { it.outsideLimits })
        }
    }
    /**
     * The reference: a frozen copy of main's rankedSources (29f0e3e), none of the new code on its path: every playable
     * source, marked foreign as main did, sorted with [today] alone.
     */
    private fun rankedSourcesToday(groups: List<StreamGroup>, wanted: Set<String>): List<StreamDescriptor> {
        val playable = groups.flatMap { group ->
            group.streams.mapIndexedNotNull { index, stream ->
                describeStream(stream).takeIf { it.playable }?.let { RankedSource(group, index, stream, it) }
            }
        }
        if (wanted.isEmpty() || playable.none { it.display.quality.languages.isNotEmpty() }) return playable.sortedWith(today).map { it.stream }
        val accepted = wanted + commonLanguages(playable.map { it.display.quality })
        return playable.map { source ->
            if (foreignRelease(source.display.quality, accepted)) RankedSource(source.group, source.index, source.stream, source.display, true) else source
        }.sortedWith(today).map { it.stream }
    }

    @Test fun releaseKindsAreReadFromWellKnownTagsOnly() {
        assertEquals(ReleaseKind.REMUX, parseReleaseKind("Film.2160p.UHD.BluRay.REMUX.mkv"))
        assertEquals(ReleaseKind.REMUX, parseReleaseKind("Film 1080p BDRemux"))
        assertEquals(ReleaseKind.BLURAY, parseReleaseKind("Film.1080p.Blu-ray.x264"))
        assertEquals(ReleaseKind.BLURAY, parseReleaseKind("Film.720p.BRRip.x264"))
        assertEquals(ReleaseKind.BLURAY, parseReleaseKind("Film.1080p.BDRip"))
        assertEquals(ReleaseKind.WEB, parseReleaseKind("Film.1080p.WEB-DL.DDP5.1"))
        assertEquals(ReleaseKind.WEB, parseReleaseKind("Film 1080p WEBRip"))
        assertEquals(ReleaseKind.WEB, parseReleaseKind("Show.S01E01.1080p.WEB.h264"))
        assertNull(parseReleaseKind("Spider web 1080p"))
        assertNull(parseReleaseKind("Webster.1080p.HDTV"))
        assertNull(parseReleaseKind("Remuxed? no: Film.1080p.HDTV"))
        assertNull(parseReleaseKind("Film.2019.1080p.DVDRip"))
        assertEquals(ReleaseKind.WEB, parseStreamQuality("Film.1080p.WEB-DL.mkv").releaseKind)
    }

    @Test fun aQualityCeilingPutsSharperSourcesBehindAndTheClosestFirstWhenNothingFits() {
        val uhd = s("[RD⚡] 2160p", "Film.2160p.WEB-DL.mkv"); val fhd = s("[RD⚡] 1080p", "Film.1080p.WEB-DL.mkv")
        val hd = s("[RD⚡] 720p", "Film.720p.WEB-DL.mkv"); val unknown = s("[RD⚡] Film")
        val prefs = SourcePreferences(ceiling = QualityCeiling.HD)
        assertEquals(listOf(hd, unknown, fhd, uhd), order(film(uhd, fhd, hd, unknown), prefs))
        // Nothing at or under 720p: the one just above the ceiling.
        assertSame(fhd, bestSource(rankedSources(film(uhd, fhd), english, prefs), null, null) { true }!!.stream)
        assertEquals(listOf(false, true, true), rankedSources(film(hd, uhd, fhd), english, prefs).map { it.outsideLimits })
        assertEquals(listOf(fhd, hd), order(film(uhd, fhd, hd), SourcePreferences(ceiling = QualityCeiling.FHD)).take(2))
    }

    @Test fun aSizeLimitHasOneNumberForFilmsAndAnotherForEpisodesAndAnUnknownSizeComesAfterTheKnownInside() {
        val big = s("[RD⚡] 1080p", "Film.1080p.BluRay 30 GB"); val mid = s("[RD⚡] 1080p", "Film.1080p.WEB-DL 12 GB")
        val small = s("[RD⚡] 1080p", "Film.1080p.WEB-DL 3 GB"); val unknown = s("[RD⚡] 1080p", "Film.1080p.WEB-DL")
        val prefs = SourcePreferences(size = SizeLimit.MEDIUM) // films 20 GB, episodes 5 GB
        assertEquals(listOf(mid, small, unknown, big), order(film(big, mid, small, unknown), prefs))
        assertEquals(listOf(small, unknown, mid, big), order(episode(big, mid, small, unknown), prefs))
        // Nothing fits: the smallest over the limit.
        assertSame(mid, order(episode(big, mid), prefs).first())
    }

    @Test fun aPreferredKindDecidesBetweenSourcesOfTheSameResolutionOnly() {
        val web = s("[RD⚡] 1080p", "Film.1080p.WEB-DL.HDR.x265"); val remux = s("[RD⚡] 1080p", "Film.1080p.BluRay.REMUX.AVC")
        val remux720 = s("[RD⚡] 720p", "Film.720p.REMUX"); val uhdWeb = s("[RD⚡] 2160p", "Film.2160p.WEB-DL")
        assertSame(web, order(film(web, remux), SourcePreferences.Default).first())
        assertEquals(listOf(uhdWeb, remux, web, remux720), order(film(web, remux720, uhdWeb, remux), SourcePreferences(kind = ReleaseKind.REMUX)))
    }

    @Test fun preferencesCombineAndHowSoonASourceStartsStillComesFirst() {
        val instant4k = s("[RD⚡] 2160p", "Film.2160p.REMUX 60 GB"); val instantWeb = s("[RD⚡] 1080p", "Film.1080p.WEB-DL 5 GB")
        val instantBluRay = s("[RD⚡] 1080p", "Film.1080p.BluRay.x264 9 GB"); val instantBig = s("[RD⚡] 1080p", "Film.1080p.BluRay.x264 25 GB")
        val download = s("[RD⬇️] 1080p", "Film.1080p.BluRay 6 GB")
        val prefs = SourcePreferences(QualityCeiling.FHD, SizeLimit.MEDIUM, ReleaseKind.BLURAY)
        assertEquals(listOf(instantBluRay, instantWeb, instantBig, instant4k, download),
            order(film(instant4k, instantWeb, download, instantBig, instantBluRay), prefs))
    }

    @Test fun theViewersLanguageKeepsItsPriorityOverTheLimits() {
        val englishOver = s("[RD⚡] 2160p", "Film.2019.2160p.ENGLISH.WEB-DL 50 GB")
        val frenchInside = s("[RD⚡] 1080p", "Film.2019.1080p.FRENCH.WEB-DL 4 GB")
        val prefs = SourcePreferences(QualityCeiling.FHD, SizeLimit.SMALL)
        val ranked = rankedSources(film(frenchInside, englishOver), english, prefs)
        assertEquals(listOf(englishOver, frenchInside), ranked.map { it.stream })
        assertTrue(ranked.first().outsideLimits)
        assertTrue(ranked.last().foreign)
        // A cinema recording inside the limits never beats a real release over them.
        val cam = s("[RD⚡] 720p", "Film.2019.HDCAM.720p 1 GB")
        assertSame(englishOver, order(film(cam, englishOver), prefs).first())
    }

    @Test fun theSameReleaseAsTheLastEpisodeAndTheRememberedSourceAreKept() {
        val uhd = s("[RD⚡] 2160p", "Show.S01E02.2160p.WEB-DL", binge = "comet|uhd")
        val fhd = s("[RD⚡] 1080p", "Show.S01E02.1080p.WEB-DL", binge = "comet|fhd")
        val prefs = SourcePreferences(ceiling = QualityCeiling.FHD)
        val ranked = rankedSources(episode(uhd, fhd), english, prefs)
        assertSame(fhd, bestSource(ranked, null, null) { true }!!.stream)
        assertSame(uhd, bestSource(ranked, "comet|uhd", null) { true }!!.stream)
        assertSame(uhd, rememberedSource(ranked, uhd, null) { true }!!.stream)
    }

    @Test fun theAlternativeAfterAFailureHonoursThePreferences() {
        val uhd = s("[RD⚡] 2160p", "Film.2160p.WEB-DL"); val fhd = s("[RD⚡] 1080p", "Film.1080p.WEB-DL")
        val hd = s("[RD⚡] 720p", "Film.720p.WEB-DL"); val hd2 = s("[RD⚡] 720p", "Film.720p.BluRay")
        val groups = film(uhd, fhd, hd, hd2)
        assertSame(fhd, alternativeSource(groups, uhd, emptyList(), PlaybackFailure.SOURCE, wanted = english)!!.stream)
        SourcePreferencesRuntime.bind(AppSettings.inMemory().also {
            SourcePreferences.store(it, SourcePreferences(ceiling = QualityCeiling.HD))
        })
        assertSame(hd2, alternativeSource(groups, hd, emptyList(), PlaybackFailure.SOURCE, wanted = english)!!.stream)
        // Every source within the ceiling failed: the closest above it, not the sharpest.
        assertSame(fhd, alternativeSource(groups, hd, listOf(hd2), PlaybackFailure.SOURCE, wanted = english)!!.stream)
    }

    @Test fun preferencesRoundTripThroughTheDevicesSettings() {
        val settings = AppSettings.inMemory()
        assertEquals(SourcePreferences.Default, SourcePreferences.current(settings))
        val chosen = SourcePreferences(QualityCeiling.FHD, SizeLimit.SMALLEST, ReleaseKind.WEB)
        SourcePreferences.store(settings, chosen)
        assertEquals(chosen, SourcePreferences.current(settings))
        assertSame("cached while nothing changed", SourcePreferences.current(settings), SourcePreferences.current(settings))
        SourcePreferences.store(settings, SourcePreferences.Default)
        assertTrue(settings.values.value.asMap().isEmpty())
        settings.set(SourcePreferences.CeilingKey, "8K")
        assertEquals("an unknown stored value reads as the default", SourcePreferences.Default, SourcePreferences.current(settings))
        // Review A5: "4K" limited nothing and is gone; a stored one reads as No limit, so Play's order is today's.
        settings.set(SourcePreferences.CeilingKey, "UHD")
        assertEquals(SourcePreferences.Default, SourcePreferences.current(settings))
        assertEquals(listOf("No limit", "1080p", "720p"), QualityCeiling.entries.map { it.label })
    }

    @Test fun theListMarksSourcesOutsideTheLimitsOnlyWhenALimitIsSet() {
        val uhd = describeStream(s("[RD⚡] 2160p", "Film.2160p.WEB-DL"))
        assertTrue("Above your limit" in sourceBadgeTexts(uhd, foreign = false, outside = true))
        assertFalse("Above your limit" in sourceBadgeTexts(uhd, foreign = false, outside = false))
        assertTrue(rankedSources(film(s("[RD⚡] 2160p", "Film.2160p")), english, SourcePreferences(kind = ReleaseKind.WEB)).none { it.outsideLimits })
        // A screen reader says it too, on the row and on the best match, and only when the badge shows.
        assertTrue(sourceDescription(uhd, "Comet", "The Film", outside = true).endsWith(", above your limit"))
        assertTrue(sourceDescription(uhd, "Comet", "The Film", best = true, outside = true).contains("above your limit"))
        assertFalse(sourceDescription(uhd, "Comet", "The Film").contains("limit"))
    }

    @Test fun rankingAFewHundredSourcesWithPreferencesStaysQuick() {
        val many = (0 until 400).map { s("[RD⚡] ${listOf(2160, 1080, 720)[it % 3]}p", "Film.${listOf(2160, 1080, 720)[it % 3]}p.WEB-DL ${it % 40 + 1} GB") }
        val prefs = SourcePreferences(QualityCeiling.FHD, SizeLimit.MEDIUM, ReleaseKind.WEB)
        rankedSources(film(*many.toTypedArray()), english, prefs) // warm the parse cache
        val started = System.nanoTime()
        repeat(20) { rankedSources(film(*many.toTypedArray()), english, prefs) }
        assertTrue((System.nanoTime() - started) / 20 < 50_000_000)
    }

    // Review A1: the reviewer's probe lists, kept. A preference reorders sources only among those today's order puts side
    // by side with the same start speed and the same penalties; nothing crosses a foreign, cam or tiny-file penalty.
    private val cinemaOnly = listOf(s("Torrentio\n720p", "Film.2024.720p.HDCAM.ENGLISH.mkv\n👤 50 💾 1.4 GB"),
        s("Torrentio\n720p", "Film.2024.720p.HDTS.ENGLISH.mkv\n👤 40 💾 1.3 GB"),
        s("Torrentio\n1080p", "Film.2024.1080p.HDCAM.HINDI.WEB.mkv\n👤 90 💾 2.1 GB"))
    private val camAgainstForeign = listOf(s("Torrentio\n1080p", "Film.2024.1080p.HDCAM.ENGLISH.mkv\n👤 50 💾 2 GB"),
        s("Torrentio\n720p", "Film.2024.720p.HINDI.WEB-DL.mkv\n👤 50 💾 1 GB"))
    private val everyPreference = QualityCeiling.entries.flatMap { c -> SizeLimit.entries.flatMap { z ->
        (ReleaseKind.entries + listOf(null)).map { k -> SourcePreferences(c, z, k) } } }

    @Test fun aPreferenceNeverLiftsASourceAcrossTodaysLanguageCamOrTinyFilePenalties() {
        assertEquals("an English recording, not the Hindi one", cinemaOnly[0],
            order(film(*cinemaOnly.toTypedArray()), SourcePreferences(kind = ReleaseKind.WEB)).first())
        assertEquals(cinemaOnly[0], order(film(*cinemaOnly.toTypedArray()), SourcePreferences(ceiling = QualityCeiling.FHD)).first())
        assertEquals("today the larger English cam wins: it still does", camAgainstForeign[0],
            order(film(*camAgainstForeign.toTypedArray()), SourcePreferences(kind = ReleaseKind.WEB, size = SizeLimit.SMALLEST)).first())
        fun penalties(r: RankedSource) = Triple(r.foreign, r.display.quality.lowQuality, r.display.quality.tiny)
        for (list in listOf(fixtures, cinemaOnly, camAgainstForeign, fixtures + cinemaOnly + camAgainstForeign))
            for (groups in listOf(film(*list.toTypedArray()), episode(*list.reversed().toTypedArray())))
                for (prefs in everyPreference) {
                    val base = rankedSourcesToday(groups, english)
                    val ranked = rankedSources(groups, english, prefs)
                    assertEquals(base.toSet(), ranked.map { it.stream }.toSet())
                    for (i in ranked.indices) for (j in i + 1 until ranked.size) {
                        val a = ranked[i]; val b = ranked[j]
                        if (penalties(a) != penalties(b) || sourceTier(a.display) != sourceTier(b.display))
                            assertTrue("$prefs: ${a.stream.payload["description"]} over ${b.stream.payload["description"]}",
                                base.indexOf(a.stream) < base.indexOf(b.stream))
                    }
                }
    }

    // Review A5: a value that limits nothing is today's order, byte for byte.
    @Test fun preferencesThatLimitNothingKeepTodaysOrderExactly() {
        val settings = AppSettings.inMemory()
        settings.set(SourcePreferences.CeilingKey, "UHD")
        SourcePreferencesRuntime.bind(settings)
        for (list in listOf(fixtures, cinemaOnly + camAgainstForeign)) {
            val groups = film(*list.toTypedArray())
            assertEquals(rankedSourcesToday(groups, english), rankedSources(groups, english).map { it.stream })
            assertTrue(rankedSources(groups, english).none { it.outsideLimits })
        }
    }

    // Review A2: an unknown size is neither inside nor outside; never excluded, never guessed from its kind.
    @Test fun anUnknownSizeRanksAfterTheKnownInsideAndBeforeTheKnownOutside() {
        val remux = s("[RD⚡] 2160p", "Film.2160p.UHD.BluRay.REMUX.HEVC.TrueHD.mkv")
        val web = s("[RD⚡] 1080p", "Film.1080p.WEB-DL 6 GB")
        val over = s("[RD⚡] 1080p", "Film.1080p.BluRay 12 GB")
        val prefs = SourcePreferences(size = SizeLimit.SMALL) // films 8 GB
        val ranked = rankedSources(film(remux, over, web), english, prefs)
        assertEquals(listOf(web, remux, over), ranked.map { it.stream })
        assertEquals("unknown is not marked", listOf(false, false, true), ranked.map { it.outsideLimits })
        // Only unknown sizes: today's order among them, the 4K remux first.
        assertSame(remux, order(film(s("[RD⚡] 1080p", "Film.1080p.WEB-DL"), remux), prefs).first())
    }

    // Review A6: the stream's own size (behaviorHints.videoSize) over a pack's printed size; the title's type decides.
    @Test fun theSizeLimitUsesTheFilesOwnSizeAndTheTitlesType() {
        val prefs = SourcePreferences(size = SizeLimit.SMALL) // episodes 2 GB
        val inPack = s("[RD⚡] 1080p", "Show.S01.1080p.WEB-DL\nShow.S01E03.1080p.WEB-DL.mkv\n💾 45 GB", videoSize = 1_400_000_000)
        val single = s("[RD⚡] 1080p", "Show.S01E03.1080p.WEB-DL.mkv\n💾 2.5 GB")
        assertEquals(listOf(inPack, single), order(episode(single, inPack), prefs))
        // The pack's size without the file's: over, as before (the text gives nothing better).
        val packOnly = s("[RD⚡] 1080p", "Show.S01.1080p.WEB-DL\n💾 45 GB")
        assertEquals(listOf(single, packOnly), order(episode(packOnly, single), prefs))
        // A double episode and a special are episodes too: over the limit, the closest first.
        val double = s("[RD⚡] 1080p", "Show.S01E01-E02.1080p.WEB-DL.mkv 3 GB")
        val special = s("[RD⚡] 1080p", "Show.S00E01.1080p.WEB-DL.mkv 1.8 GB")
        assertEquals(listOf(special, single, double), order(episode(double, single, special), prefs))
        // Anime and TV have episodes; a film of another type gets the film number.
        val anime = listOf(StreamGroup("a", "kitsu:1:3", "anime", listOf(single, special), false))
        assertEquals(listOf(special, single), rankedSources(anime, english, prefs).map { it.stream })
        val other = listOf(StreamGroup("a", "x", "other", listOf(single, special), false))
        assertTrue(rankedSources(other, english, prefs).none { it.outsideLimits })
    }

    // Review A7: unambiguous names are read; ambiguous ones stay unrecognised.
    @Test fun releaseKindMisreadsTheReviewFound() {
        assertEquals(ReleaseKind.BLURAY, parseReleaseKind("[Group] Show - 01 (BD 1080p HEVC)"))
        assertEquals(ReleaseKind.BLURAY, parseReleaseKind("Film.720p.BR-Rip.x264"))
        assertEquals(ReleaseKind.BLURAY, parseReleaseKind("Film.1080p.BD-Rip"))
        assertEquals(ReleaseKind.WEB, parseReleaseKind("Film.2160p.Web.x265"))
        assertEquals(ReleaseKind.WEB, parseReleaseKind("[RD+] Comet\nFilm.1080p.WEB.h264"))
        assertNull("a title word", parseReleaseKind("DARK.WEB.S01E01.720p.HDTV"))
        assertNull("an addon's name", parseReleaseKind("[RD+] WEB Player\n1080p"))
        assertNull("a full disc", parseReleaseKind("Film.2019.COMPLETE.BLURAY-GROUP"))
        assertNull("a full disc", parseReleaseKind("Film.2019.1080p.BD50"))
        assertNull("a bare BD with no resolution beside it", parseReleaseKind("Show BD Box"))
        assertNull("web in prose after a resolution", parseReleaseKind("1080p, found on the web"))
    }
}
