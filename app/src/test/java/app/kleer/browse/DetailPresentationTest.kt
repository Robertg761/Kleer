package app.kleer.browse

import app.kleer.core.StreamDescriptor
import app.kleer.core.StreamGroup
import app.kleer.core.VideoInfo
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.util.Locale

class DetailPresentationTest {
    private fun stream(vararg fields: Pair<String, String>) = StreamDescriptor("addon", buildJsonObject {
        fields.forEach { (key, value) -> put(key, value) }
    })

    @Test fun parsesTorrentioStyleNameAndTitle() {
        val display = describeStream(stream(
            "name" to "Torrentio\n4k HDR DV",
            "title" to "The.Film.2024.2160p.UHD.BluRay.x265-GRP\n👤 87 💾 12.3 GB ⚙️ YTS",
            "infoHash" to "0123456789012345678901234567890123456789"))
        assertTrue(display.playable)
        assertEquals("The.Film.2024.2160p.UHD.BluRay.x265-GRP", display.headline)
        assertEquals(2160, display.quality.resolution)
        assertEquals("4K", display.quality.resolutionLabel)
        assertTrue(display.quality.hdr)
        assertTrue(display.quality.dolbyVision)
        assertTrue(display.quality.hevc)
        assertEquals("12.3 GB", display.quality.size)
        assertEquals(87, display.quality.seeders)
        assertFalse(display.quality.instant)
    }

    @Test fun parsesCachedMarkersAndSeederLabels() {
        val q = parseStreamQuality("[RD+] Provider 1080p Seeders: 12 | 700 MB ⚡")
        assertEquals(1080, q.resolution)
        assertTrue(q.instant)
        assertEquals(12, q.seeders)
        assertEquals("700 MB", q.size)
        assertEquals(34, parseStreamQuality("34 seeds").seeders)
        assertEquals("1.5 GB", parseStreamQuality("1,5 GiB").size)
    }

    @Test fun singleLineNameStaysTheHeadlineAndLegacyFieldsAreUnchanged() {
        val display = describeStream(stream("name" to "Working video", "description" to "Cache status: ready", "url" to "https://example.test/video"))
        assertEquals("Working video", display.title)
        assertEquals("Working video", display.headline)
        assertEquals("Cache status: ready", display.description)
        assertEquals("Direct video", display.kind)
        assertFalse(display.quality.instant)
    }

    @Test fun plainWordsAreNotMistakenForQuality() {
        val q = parseStreamQuality("Fixture Direct A, mid-720 range, hdrive 4kids")
        assertNull(q.resolution)
        assertFalse(q.hdr)
        assertNull(q.size)
    }

    @Test fun bestMatchPrefersInstantThenResolutionAndSkipsUnplayable() {
        fun group(key: String, vararg streams: StreamDescriptor) = StreamGroup(key, "film", "movie", streams.toList(), false)
        val torrent4k = stream("name" to "Slow\n4k", "infoHash" to "0123456789012345678901234567890123456789")
        val cached1080 = stream("name" to "[RD+] Fast\n1080p", "url" to "https://example.test/fast")
        val direct720 = stream("name" to "Plain 720p", "url" to "https://example.test/plain")
        val notice = stream("name" to "Configuration needed")
        val ranked = rankedSources(listOf(group("a", torrent4k, notice), group("b", direct720, cached1080)))
        assertEquals(listOf("[RD+] Fast\n1080p", "Slow\n4k", "Plain 720p"), ranked.map { it.display.title })
        assertEquals(1, ranked.first().index)
    }

    @Test fun dolbyVisionRemuxRanksBelowPlainHdrOfTheSameResolution() {
        fun cached(name: String) = describeStream(stream("name" to "[RD⚡] Comet", "description" to name, "url" to "https://example.test/v"))
        val remux = cached("Film.2026.UHD.BluRay.2160p.DV.HDR.ReMuX.HEVC.TrueHD.Atmos.7.1-GRP.mkv")
        val profile7 = cached("Film.2026.2160p.UHD.BluRay.x265.DV.P7.HDR-GRP.mkv")
        val hdr10 = cached("Film.2026.2160p.WEB-DL.HDR10.HEVC.DDP5.1-GRP.mkv")
        val webDolby = cached("Film.2026.2160p.WEB-DL.DV.HEVC.DDP5.1-GRP.mkv")
        val cached1080 = cached("Film.2026.1080p.WEB-DL.x264-GRP.mkv")
        assertTrue(remux.quality.dualLayerDolbyVision)
        assertTrue(profile7.quality.dualLayerDolbyVision)
        assertFalse(webDolby.quality.dualLayerDolbyVision)
        assertFalse(cached("Film.2026.2160p.BluRay.REMUX.HDR10.HEVC-GRP.mkv").quality.dualLayerDolbyVision)
        assertTrue(sourceScore(hdr10) > sourceScore(remux))
        assertTrue(sourceScore(hdr10) > sourceScore(profile7))
        assertTrue(sourceScore(hdr10) > sourceScore(webDolby))
        assertTrue(sourceScore(remux) > sourceScore(cached1080))
    }

    @Test fun deadTorrentsDropBelowLivingOnes() {
        val dead = describeStream(stream("name" to "A 1080p 👤 0", "infoHash" to "0123456789012345678901234567890123456789"))
        val alive = describeStream(stream("name" to "B 720p 👤 40", "infoHash" to "0123456789012345678901234567890123456789"))
        assertTrue(sourceTier(alive) > sourceTier(dead))
    }

    private fun comet(icon: String, resolution: String, release: String) = stream("name" to "[RD$icon] Comet $resolution",
        "description" to "📄 $release\n👤 120 💾 8.1 GB 🔎 Torrentio", "url" to "https://comet.elfhosted.com/playback/x")

    @Test fun cometAndTorrentioDownloadMarkersAreNotInstant() {
        val uncached = describeStream(comet("⬇️", "2160p", "Show.S01E01.2160p.WEB-DL.DV.HDR.HEVC-GRP"))
        assertTrue(uncached.quality.needsDownload)
        assertFalse(uncached.quality.instant)
        val cached = describeStream(comet("⚡", "1080p", "Show.S01E01.1080p.WEB-DL.x264-GRP"))
        assertTrue(cached.quality.instant)
        assertFalse(cached.quality.needsDownload)
        assertTrue(parseStreamQuality("[RD download] Torrentio\n1080p").needsDownload)
        assertTrue(parseStreamQuality("⬇️ Not Cached").needsDownload)
        assertFalse(parseStreamQuality("⬇️ Not Cached").instant)
        assertTrue(parseStreamQuality("MediaFusion ⏳ RD 4K").needsDownload)
        assertFalse(parseStreamQuality("[RD+] Torrentio 4k").needsDownload)
    }

    @Test fun instantSourcesLeadThenResolutionAndDownloadsNeverInterleave() {
        fun group(key: String, vararg streams: StreamDescriptor) = StreamGroup(key, "show:1:1", "series", streams.toList(), false)
        val uncached4k = comet("⬇️", "2160p", "Show.S01E01.2160p.WEB-DL.HDR.HEVC-A")
        val uncached1080 = comet("⬇️", "1080p", "Show.S01E01.1080p.WEB-DL-B")
        val cached720 = comet("⚡", "720p", "Show.S01E01.720p.WEB-DL-C")
        val cached4k = comet("⚡", "2160p", "Show.S01E01.2160p.WEB-DL.HDR.HEVC-D")
        val cached1080 = comet("⚡", "1080p", "Show.S01E01.1080p.WEB-DL-E")
        val p2p = stream("name" to "Torrentio\n1080p", "title" to "Show.S01E01.1080p-F\n👤 50", "infoHash" to "0123456789012345678901234567890123456789")
        val ranked = rankedSources(listOf(group("comet", uncached4k, uncached1080, cached720, cached4k, cached1080), group("t", p2p)))
        assertEquals(listOf(cached4k, cached1080, cached720, p2p, uncached4k, uncached1080), ranked.map { it.stream })
        assertEquals(listOf(2, 2, 2, 1, 0, 0), ranked.map { sourceTier(it.display) })
        assertSame(cached4k, bestSource(listOf(group("comet", uncached4k, cached720, cached4k)))!!.stream)
    }

    @Test fun bestSourceSkipsDownloadsAndUndecodableAndKeepsTheBingeRelease() {
        fun group(vararg streams: StreamDescriptor) = StreamGroup("comet", "show:1:1", "series", streams.toList(), false)
        val uncached4k = comet("⬇️", "2160p", "Show.S01E01.2160p.WEB-DL-A")
        assertNull(bestSource(listOf(group(uncached4k))))
        val dv = comet("⚡", "2160p", "Show.S01E01.2160p.WEB-DL.DV-B")
        val hd = comet("⚡", "1080p", "Show.S01E01.1080p.WEB-DL-C")
        assertSame(hd, bestSource(listOf(group(uncached4k, dv, hd)), compatible = { it !== dv })!!.stream)
        val binge = StreamDescriptor("addon", buildJsonObject {
            put("name", "[RD⚡] Comet 720p"); put("description", "Show.S01E02.720p-G"); put("url", "https://x.invalid/v")
            put("behaviorHints", buildJsonObject { put("bingeGroup", "comet|realdebrid|abc") })
        })
        assertSame(binge, bestSource(listOf(group(dv, hd, binge)), "comet|realdebrid|abc")!!.stream)
    }

    @Test fun cinemaRecordingsRankUnderRealReleases() {
        val cam = describeStream(stream("name" to "[RD+] Film 1080p", "description" to "Film.2026.1080p.HDCAM.x264", "url" to "https://x.invalid/a"))
        val web = describeStream(stream("name" to "[RD+] Film 720p", "description" to "Film.2026.720p.WEB-DL.x264", "url" to "https://x.invalid/b"))
        assertTrue(cam.quality.lowQuality)
        assertFalse(web.quality.lowQuality)
        assertFalse(parseStreamQuality("Film.2026.1080p.BluRay.DTS-HD.MA.5.1").lowQuality)
        assertTrue(sourceScore(web) > sourceScore(cam))
    }

    @Test fun playPassesOverAFileTooSmallForTheRunningTime() {
        fun source(description: String) = stream("name" to "[RD⚡] Comet 720p", "description" to description, "url" to "https://x.invalid/${description.hashCode()}")
        val trailer = source("📄 Show.S01E01.Trailer.720p.mp4\n💾 48.0 MB")
        val episode = source("📄 Show.S01E01.720p.x264-GRP.mkv\n💾 741.8 MB")
        val hour = 53 * 60_000L
        fun group(vararg streams: StreamDescriptor) = StreamGroup("comet", "show:1:1", "series", streams.toList(), false)
        assertSame(episode, bestSource(listOf(group(trailer, episode)), runtimeMs = hour)!!.stream)
        // Without a running time there is nothing to judge by, and with nothing else on offer the small file still plays.
        assertSame(trailer, bestSource(listOf(group(trailer, episode)))!!.stream)
        assertSame(trailer, bestSource(listOf(group(trailer)), runtimeMs = hour)!!.stream)
        assertTrue(tooSmallFor(48_000_000, hour)); assertFalse(tooSmallFor(741_800_000, hour))
        assertFalse(tooSmallFor(null, hour)); assertFalse(tooSmallFor(48_000_000, null))
        // A two-hour film at the lowest quality anyone posts is still several hundred megabytes.
        assertFalse(tooSmallFor(662_100_000, 169 * 60_000L)); assertTrue(tooSmallFor(200_000_000, 169 * 60_000L))
    }

    @Test fun aStatedHeightBeatsTheNameOfTheDisc() {
        assertEquals(1080, parseStreamQuality("Film 2014 IMAX Hybrid 1080p UHD BluRay DD 5 1 DV HDR x265-GRP.mkv").resolution)
        assertEquals(2160, parseStreamQuality("Film.2014.2160p.4K.BluRay.x265").resolution)
        assertEquals(2160, parseStreamQuality("Film 2014 UHD BluRay REMUX").resolution)
        assertEquals(2160, parseStreamQuality("Torrentio\n4k HDR").resolution)
        assertEquals(2160, parseStreamQuality("[RD⚡] Comet 2160p\n📄 Film.1080p.sample-of-2160p.mkv").resolution)
    }

    @Test fun aReleaseAdvertisesItsBestSound() {
        assertEquals("TrueHD Atmos 7.1", parseStreamAudio("Film.2014.2160p.REMUX.DV.HDR10+.TrueHD.7.1.Atmos-GRP.mkv"))
        assertEquals("DTS-HD 5.1", parseStreamAudio("📄 Film.UHD.BluRay.2160p.DTS-HD.MA.5.1.HEVC.REMUX.mkv\n📹 hevc | 🔊 DTS Lossless • 5.1"))
        assertEquals("DTS-HD 5.1", parseStreamAudio("Film [2014].2160p.DDP+DTS.HDMA.5.1.Msub.mkv"))
        assertEquals("DD+ Atmos 5.1", parseStreamAudio("Show.S01E06.2160p.WEB-DL.DDP5.1.Atmos.DV.HEVC"))
        assertEquals("DD+ 5.1", parseStreamAudio("Film.2014.1080p.BluRay.DD+5.1.x264"))
        assertEquals("DD 5.1", parseStreamAudio("Film 2014 BluRay 1080p DD 5 1 x264-GRP.mp4"))
        assertEquals("DD 5.1", parseStreamAudio("Film AC3 5.1 ITA 1080p H265"))
        assertEquals("AAC 5.1", parseStreamAudio("Film.2014.2160p.4K.BluRay.x265.10bit.AAC5.1-[YTS.MX].mkv"))
        assertEquals("AAC 2.0", parseStreamAudio("Film.720p.BluRay.AAC2.0.H.264"))
        assertEquals("5.1", parseStreamAudio("Film 2014 IMAX 1080p 10bit BluRay 6CH x265 HEVC-PSA.mkv"))
        assertEquals("Opus 5.1", parseStreamAudio("film.2014.bluray.hdr.2160p.av1.5.1.opus.subs.mkv"))
        assertNull(parseStreamAudio("Film 2014 1080p BluRay x265-GRP.mkv"))
        assertNull(parseStreamAudio("Film.2014.H.264.1080p"))
    }

    @Test fun theFileNameIsShownWhenEveryRowSharesAHeadline() {
        val comet = describeStream(stream("name" to "[RD⚡] Comet 2160p", "url" to "https://x.invalid/c",
            "description" to "📄 Film.2014.2160p.REMUX.TrueHD.7.1-GRP.mkv\n📹 hevc • HDR10+ | 🔊 TrueHD • 7.1\n💾 67.0 GB 🔎 DMM"))
        assertEquals("[RD⚡] Comet 2160p", comet.headline)
        assertEquals("Film.2014.2160p.REMUX.TrueHD.7.1-GRP.mkv", comet.release)
        assertEquals("TrueHD 7.1", comet.quality.audio)
        // A provider whose headline already is the release does not repeat it.
        val torrentio = describeStream(stream("name" to "Torrentio\n4k HDR", "title" to "The.Film.2160p\n👤 12 💾 8.1 GB",
            "infoHash" to "0123456789012345678901234567890123456789"))
        assertEquals("The.Film.2160p", torrentio.headline)
        assertNull(torrentio.release)
    }

    @Test fun inventedFramesAndCallingCardsNeverLead() {
        fun source(description: String, name: String = "[RD⚡] Comet 2160p") =
            describeStream(stream("name" to name, "description" to description, "url" to "https://x.invalid/${description.hashCode()}"))
        val interpolated = source("📄 Film [2014].2160p.10bit.DV.HDR10.[60FPS].Bluray.x265.mkv\n💾 36.1 GB")
        val honest = source("📄 Film.2014.2160p.UHD.BluRay.x265-GRP.mkv\n💾 32.7 GB")
        val lower = source("📄 Film.2014.1080p.BluRay.x264-GRP.mkv\n💾 10 GB", "[RD⚡] Comet 1080p")
        assertTrue(interpolated.quality.interpolated)
        assertFalse(honest.quality.interpolated)
        assertFalse(parseStreamQuality("Film.2160p.59.94fps.sport").interpolated)
        assertTrue(sourceScore(honest) > sourceScore(interpolated))
        assertTrue(sourceScore(interpolated) > sourceScore(lower))
        // A megabyte called a 2160p REMUX is somebody's advert.
        val card = source("📄 RARBG.com.mp4\n📹 avc | 🔊 DTS Lossless • 5.1\n⭐ BluRay REMUX\n👤 0 💾 992.9 KB")
        assertTrue(card.quality.tiny)
        assertEquals("992.9 KB", card.quality.size)
        assertTrue(sourceScore(lower) > sourceScore(card))
        assertFalse(source("📄 Film (2014) BR-Rip - (AAC 2.0) - 650MB - ESub.mkv\n💾 662.1 MB").quality.tiny)
        assertFalse(source("📄 Film.2014.1080p.AC3.384kb.mkv\n💾 2.1 GB").quality.tiny)
    }

    @Test fun specialsSortLastAndAreNamed() {
        val videos = listOf(0, 2, 1, 2, 0).mapIndexed { i, season -> VideoInfo("v$i", "T$i", season, i, null) }
        assertEquals(listOf(1, 2, 0), orderedSeasons(videos))
        assertEquals("Specials", seasonLabel(0))
        assertEquals("Season 3", seasonLabel(3))
    }

    @Test fun airDatesFormatAndFlagFutureEpisodes() {
        val now = Instant.parse("2026-06-01T00:00:00Z")
        assertEquals("Mar 2, 2019", formatAirDate("2019-03-02T00:00:00.000Z", now, Locale.US))
        assertEquals("Mar 2, 2019", formatAirDate("2019-03-02", now, Locale.US))
        assertEquals("Premieres Jan 5, 2027", formatAirDate("2027-01-05", now, Locale.US))
        assertNull(formatAirDate("", now, Locale.US))
        assertNull(formatAirDate("soon", now, Locale.US))
        assertNull(formatAirDate(null, now, Locale.US))
    }

    private fun media(id: String, type: String = "movie", genres: List<String> = emptyList(), name: String = id) =
        app.kleer.core.MediaItem(id, type, name, payload = buildJsonObject {
            put("links", buildJsonArray { genres.forEach { g -> add(buildJsonObject { put("name", g); put("category", "Genres"); put("url", "x://g") }) } })
        })

    @Test fun similarTitlesPreferSharedGenresThenSameTypeAndExcludeSelf() {
        val current = media("a", genres = listOf("Drama", "Crime"))
        val rows = listOf(app.kleer.core.CatalogRow("r1", "k", "movie", "top", "Top", listOf(
            current, media("b", genres = listOf("Comedy")), media("c", genres = listOf("Crime")),
            media("d", genres = listOf("drama", "crime")), media("c", genres = listOf("Crime")),
            media("e", "series", genres = listOf("Crime"))), false))
        assertEquals(listOf("d", "c", "e"), similarTitles(current, rows).map { it.id })
        val noGenres = media("z")
        assertEquals(listOf("a", "b", "c", "d"), similarTitles(noGenres, rows).map { it.id })
        assertTrue(similarTitles(media("q", genres = listOf("Western")), rows).map { it.id }.containsAll(listOf("a", "b")))
    }

    @Test fun firstEpisodeSkipsSpecialsAndLabelsPlay() {
        val videos = listOf(VideoInfo("sp", "Special", 0, 1, null), VideoInfo("b", "B", 2, 1, null),
            VideoInfo("a2", "A2", 1, 2, null), VideoInfo("a1", "A1", 1, 1, null))
        val show = app.kleer.core.MediaItem("show", "series", "Show", videos = videos, payload = buildJsonObject {})
        assertEquals("a1", firstEpisode(show)?.id)
        assertEquals("Play S1 · E1", playEpisodeLabel(firstEpisode(show)))
        assertEquals("Play", playEpisodeLabel(null))
        assertEquals("sp", firstEpisode(app.kleer.core.MediaItem("s", "series", "S", videos = videos.take(1), payload = buildJsonObject {}))?.id)
        assertNull(firstEpisode(media("m")))
    }

    @Test fun detailsFailureNeedsAnExplicitErrorOrAnExpiredGrace() {
        assertFalse(showDetailsFailure(hasMedia = false, loading = true, explicitError = true, graceElapsed = true))
        assertFalse(showDetailsFailure(hasMedia = false, loading = false, explicitError = false, graceElapsed = false))
        assertTrue(showDetailsFailure(hasMedia = false, loading = false, explicitError = true, graceElapsed = false))
        assertTrue(showDetailsFailure(hasMedia = false, loading = false, explicitError = false, graceElapsed = true))
        assertFalse(showDetailsFailure(hasMedia = true, loading = false, explicitError = true, graceElapsed = true))
    }

    @Test fun sourceDescriptionKeepsPinnedPrefixAndAddsQuality() {
        val display = describeStream(stream("name" to "Torrentio\n4k HDR",
            "title" to "The.Film.2160p\n👤 12 💾 8.1 GB", "infoHash" to "0123456789012345678901234567890123456789"))
        val text = sourceDescription(display, "Torrentio", "The Film", best = true)
        assertTrue(text.startsWith("Select Torrentio\n4k HDR from Torrentio for The Film, best match"))
        assertTrue(text.contains("The.Film.2160p"))
        assertTrue(text.contains("4K")); assertTrue(text.contains("8.1 GB")); assertTrue(text.contains("12 seeds"))
    }

    @Test fun unavailableKindsUseCalmCopy() {
        assertEquals("Usenet isn't supported", describeStream(stream("nzbUrl" to "https://example.test/f.nzb")).kind)
        assertEquals("Status message from the addon", describeStream(stream("name" to "Fixture Status", "url" to "https://example.test/s")).kind)
    }
    @Test fun resumeLabelNamesTheEpisodeAndAnUnstartedNextEpisodeReadsPlay() {
        fun entry(type: String, video: String?, position: Long) =
            app.kleer.core.LibraryEntry("tt1", type, "Title", null, true, false, video, position, 3_000_000)
        // The same words as the cards: time left (the entries are 50 minutes long).
        assertEquals("Resume · 38m left", resumeLabel(entry("movie", "tt1", 12 * 60_000L + 5)))
        assertEquals("Resume", resumeLabel(entry("movie", "tt1", 20_000)))
        assertEquals("Resume S2 E5 · 43m left", resumeLabel(entry("series", "tt1:2:5", 7 * 60_000L)))
        assertEquals("Play S2 E6", resumeLabel(entry("series", "tt1:2:6", 1)))
    }
    @Test fun anEpisodeNotBegunShowsNoTimeLeftAndNoProgress() {
        fun entry(type: String, video: String?, position: Long, duration: Long) =
            app.kleer.core.LibraryEntry("tt1", type, "Title", null, true, false, video, position, duration)
        // Six minutes into a ten-minute episode.
        val playing = entry("series", "tt1:1:11", 6 * 60_000L, 10 * 60_000L)
        assertEquals("4m left", remainingLabel(playing))
        assertEquals(0.6f, progressFraction(playing)!!, 0.001f)
        assertEquals("4m left", playing.caption())
        // The core has moved on to the next episode and still holds the finished one's eighteen minutes.
        val waiting = entry("series", "tt1:1:12", 1, 18 * 60_000L)
        assertNull("the next episode is not eighteen minutes from its end", remainingLabel(waiting))
        assertNull(progressFraction(waiting))
        assertEquals("Next: S1 E12", waiting.caption())
        assertEquals("Play S1 E12", resumeLabel(waiting))
        // A place without a known length keeps its plain wording, and a finished title has nothing to continue.
        assertNull(remainingLabel(entry("movie", "tt1", 90_000, 0)))
        assertEquals("Resume from 1m", entry("movie", "tt1", 90_000, 0).caption())
        assertEquals("Resume from 1m", resumeLabel(entry("movie", "tt1", 90_000, 0)))
        assertEquals("Movie", entry("movie", "tt1", 0, 7_000_000).caption())
    }
    @Test fun aSeriesInProgressOpensOnItsCurrentSeason() {
        fun video(id: String, season: Int) = VideoInfo(id, "Episode", season, 1, null)
        fun media(vararg videos: VideoInfo) = app.kleer.core.MediaItem("tt1", "series", "Show", videos = videos.toList(), payload = buildJsonObject { put("id", "tt1") })
        fun entry(video: String?) = app.kleer.core.LibraryEntry("tt1", "series", "Show", null, true, false, video, 60_000, 3_000_000)
        val twoSeasons = media(video("tt1:1:1", 1), video("tt1:2:1", 2))
        assertEquals(2, resumeSeason(twoSeasons, entry("tt1:2:1")))
        assertNull(resumeSeason(twoSeasons, entry("tt1:9:9")))
        assertNull(resumeSeason(twoSeasons, null))
        assertNull(resumeSeason(media(video("tt1:1:1", 1)), entry("tt1:1:1")))
    }
}
