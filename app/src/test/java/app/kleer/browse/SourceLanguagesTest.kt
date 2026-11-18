package app.kleer.browse

import app.kleer.core.StreamDescriptor
import app.kleer.core.StreamGroup
import app.kleer.playback.PlaybackFailure
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

/** Which language a release is in, and what that does to the order of the source list. */
class SourceLanguagesTest {
    private val english = setOf("en")
    private fun languages(text: String) = parseReleaseLanguages(text)
    private var serial = 0
    /** A source as Comet lists it: the debrid mark in the name, the release and its language flags in the description. */
    private fun comet(release: String, flags: String? = null, mark: String = "⚡", resolution: String = "", binge: String? = null) =
        StreamDescriptor("comet", buildJsonObject {
            put("name", "[RD$mark] Comet $resolution".trim())
            put("description", listOfNotNull("📄 $release", "💾 4 GB 🔎 Tracker", flags).joinToString("\n"))
            put("url", "https://resolver.test/playback/${serial++}")
            putJsonObject("behaviorHints") { put("filename", "$release.mkv"); if (binge != null) put("bingeGroup", binge) }
        })
    private fun group(vararg streams: StreamDescriptor) = listOf(StreamGroup("comet", "tt1586680:1:1", "series", streams.toList(), false))
    private fun order(groups: List<StreamGroup>, wanted: Set<String> = english) = rankedSources(groups, wanted).map { it.stream }

    @Test fun flagsAndWordsBehindTheTitleNameARelease() {
        assertEquals(setOf("ja"), languages("Shameless.US.S01E01.JAPANESE.1080p.BluRay.x264-GRP").declared)
        assertEquals(setOf("ja"), languages("[RD⚡] Comet 1080p\n📄 Shameless.US.S01E01.1080p.BluRay.x264-GRP.mkv\n🇯🇵").declared)
        assertEquals(setOf("en", "ja"), languages("Shameless S01 1080p BluRay DUAL\n🇬🇧 / 🇯🇵").declared)
        assertEquals(setOf("de", "en"), languages("Shameless.US.S01-S11.Ger.Eng.DL.1080p.BluRay.x265-FuN").declared)
        assertEquals(setOf("fr"), languages("Shameless (US) Saison 1 FRENCH HDTV").declared)
        assertEquals(setOf("es"), languages("Shameless - Temp.1 [HDTV][Cap.101][Spanish]").declared)
        assertEquals(setOf("it"), languages("Shameless US 1x01 I Gallagher ITALiAN DLmux-DarkSideMux").declared)
        assertEquals(setOf("it", "ko"), languages("Parasite.2019.ITA.KOR.4K.2160p.UHD.BluRay.x265-GRP.mkv").declared)
        assertEquals(setOf("ko"), languages("Parasite.2019.1080p.KORSUB.HDRip.x264-GRP").declared)
        // An addon's own line about languages counts whole.
        assertEquals(setOf("en", "ja"), languages("Some Provider\n🌐 English, Japanese").declared)
        assertEquals(setOf("ja"), languages("Some Provider\nAudio: Japanese").declared)
    }

    @Test fun theOrdinaryReleaseDeclaresNothing() {
        listOf("Shameless.US.S01E01.Pilot.1080p.AMZN.WEB-DL.DDP5.1.H.264-playWEB", "Shameless (US) (2011) Season 1-11 S01-S11 (1080p Mixed x265 HEVC 10bit Mixed afm72) [QxR]",
            "[RD⚡] Comet 2160p\n📄 Film.2026.2160p.WEB-DL.DV.HEVC.DDP5.1-GRP.mkv\n👤 134 💾 2.02 GB ⚙️ 1337x", "Torrentio\n4k HDR DV").forEach {
            assertEquals(it, ReleaseLanguages(), languages(it))
        }
    }

    @Test fun aLanguageInATitleIsNotALanguageOfTheRelease() {
        assertEquals(emptySet<String>(), languages("The.French.Dispatch.2021.1080p.BluRay.x264-GRP").declared)
        assertEquals(emptySet<String>(), languages("The Italian Job (1969) [1080p] [BluRay]").declared)
        assertEquals(emptySet<String>(), languages("Japanese.Story.2003.720p.WEB-DL").declared)
        assertEquals(setOf("fr"), languages("The.French.Dispatch.2021.FRENCH.1080p.BluRay.x264-GRP").declared)
        // A provider that is a year or a number is not where a title ends.
        assertEquals(emptySet<String>(), languages("👤 12 💾 1.4 GB ⚙️ 1337x").declared)
    }

    @Test fun aNameInAnotherScriptIsAReleaseForThatMarket() {
        assertEquals(setOf("ja"), languages("シェイムレス 俺たちに恥はない S01E01 1080p BluRay").declared)
        assertEquals(setOf("en", "ru"), languages("Бесстыжие / Shameless (US) [S01] (2011) BDRemux 1080p | AlexFilm\n🇬🇧 / 🇷🇺").declared)
        assertEquals(setOf("ko"), languages("기생충 Parasite 2019 1080p BluRay").declared)
        assertEquals(setOf("zh"), languages("寄生虫 Parasite 2019 1080p 中英字幕").declared)
    }

    @Test fun severalLanguagesWithoutNamesAreNotedAsSuch() {
        assertTrue(languages("Shameless.US.S01.MULTi.1080p.HMAX.WEB-DL.DDP2.0.H264-Ralf").multi)
        assertTrue(languages("Shameless (Integrale) MULTI 1080p HDTV\nMulti Audio / 🇫🇷").multi)
        assertTrue(languages("[Group] Show - 01 (1080p) [Dual Audio]").multi)
        assertTrue(languages("Squid.Game.S01E01.DUBBED.1080p.NF.WEB-DL").multi)
        assertFalse(languages("Shameless.US.S01E01.1080p.BluRay.x264-GRP").multi)
    }

    @Test fun theViewersLanguagesAndTheTitlesOwnAreWanted() {
        assertEquals(setOf("en"), wantedLanguages(null, listOf("en-CA")))
        assertEquals(setOf("en"), wantedLanguages("United States", listOf("eng")))
        assertEquals(setOf("en", "ko"), wantedLanguages("South Korea", listOf("en-US")))
        assertEquals(setOf("en", "ja"), wantedLanguages("Japan, United States", listOf("en")))
        assertEquals(setOf("ja", "en"), wantedLanguages(null, listOf("ja", "en-US")))
        // Nothing known about the viewer: no release is judged by its language.
        assertEquals(emptySet<String>(), wantedLanguages("Japan", emptyList()))
        assertEquals(emptySet<String>(), wantedLanguages("Japan", listOf("und")))
    }

    @Test fun aReleaseForAnotherMarketComesAfterEveryReleaseInTheViewersLanguage() {
        // What was on offer for Shameless: the sharpest file was a Japanese release.
        val japanese = comet("Shameless.US.S01E01.2160p.UHD.BluRay.HDR.HEVC-JPN", "🇯🇵", resolution = "2160p")
        val plain1080 = comet("Shameless.US.S01E01.1080p.AMZN.WEB-DL.DDP5.1.H.264-playWEB", resolution = "1080p")
        val plain720 = comet("Shameless.US.S01E01.720p.HDTV.x264-CTU", resolution = "720p")
        val both = comet("Shameless.US.S01E01.1080p.BluRay.x265-GRP", "🇬🇧 / 🇯🇵", resolution = "1080p")
        val groups = group(japanese, plain720, plain1080, both)
        assertEquals(listOf(both, plain1080, plain720, japanese), order(groups, wantedLanguages("United States", listOf("en-CA"))))
        assertSame(both, bestSource(groups, wanted = english)!!.stream)
        assertTrue(rankedSources(groups, english).last().foreign)
        // It is still what plays when it is all there is, and it never drops under a source that has to be downloaded.
        assertSame(japanese, bestSource(group(japanese), wanted = english)!!.stream)
        val download = comet("Shameless.US.S01E01.1080p.WEB-DL.x264-GRP", mark = "⬇️", resolution = "1080p")
        assertEquals(listOf(japanese, download), order(group(download, japanese)))
        // A viewer whose language is not known gets the list as it always was.
        assertSame(japanese, order(groups, emptySet()).first())
    }

    @Test fun aLanguageWordInTheFileNameCountsAsMuchAsAFlag() {
        val japanese = comet("Shameless.S01E01.JAPANESE.1080p.BluRay.x264-GRP", resolution = "1080p")
        val plain = comet("Shameless.S01E01.720p.WEB-DL.x264-GRP", resolution = "720p")
        assertEquals(listOf(plain, japanese), order(group(japanese, plain)))
    }

    @Test fun aReleaseThatCarriesSeveralLanguagesIsNotHeldBack() {
        val multi = comet("Shameless.US.S01E01.MULTi.2160p.WEB-DL.HEVC-Ralf", "🇫🇷", resolution = "2160p")
        val plain = comet("Shameless.US.S01E01.1080p.WEB-DL.x264-GRP", resolution = "1080p")
        assertEquals(listOf(multi, plain), order(group(plain, multi)))
    }

    @Test fun theTitlesOwnLanguageIsNotForeign() {
        // A Korean film: nearly every release says so, and so does its catalog entry.
        val korean4k = comet("Parasite.2019.KOREAN.2160p.UHD.BluRay.x265.HDR-GRP", "🇰🇷", resolution = "2160p")
        val plain1080 = comet("Parasite.2019.1080p.BluRay.x264-YTS", resolution = "1080p")
        val italian = comet("Parasite.2019.iTALiAN.2160p.UHD.BluRay.x265.HDR-GRP", "🇮🇹", resolution = "2160p")
        val groups = group(plain1080, italian, korean4k)
        assertEquals(listOf(korean4k, plain1080, italian), order(groups, wantedLanguages("South Korea", listOf("en-US"))))
        // Without a country from the catalog, a language most sources declare is taken for the title's own.
        val korean1080 = comet("Parasite.2019.KOREAN.1080p.BluRay.x264-GRP", "🇰🇷", resolution = "1080p")
        val korean720 = comet("Parasite.2019.KOREAN.720p.BluRay.x264-GRP", "🇰🇷", resolution = "720p")
        val most = listOf(plain1080, italian, korean4k, korean1080, korean720)
        assertEquals(setOf("ko"), commonLanguages(most.map { describeStream(it).quality }))
        assertEquals(listOf(korean4k, plain1080, korean1080, korean720, italian), order(group(*most.toTypedArray())))
        // One foreign release among few is not "most".
        assertEquals(listOf(plain1080, korean4k), order(group(korean4k, plain1080)))
    }

    @Test fun theNextEpisodeLeavesAForeignReleaseWhenOneInTheViewersLanguageIsOnOffer() {
        val japanese = comet("Shameless.US.S01E02.1080p.BluRay.x264-JPN", "🇯🇵", resolution = "1080p", binge = "comet|jp")
        val plain = comet("Shameless.US.S01E02.1080p.WEB-DL.x264-GRP", resolution = "1080p", binge = "comet|web")
        val other = comet("Shameless.US.S01E02.1080p.WEB-DL.x264-OTHER", resolution = "1080p", binge = "comet|other")
        // The release the last episode played from is kept when it is in a wanted language,
        assertSame(other, bestSource(group(plain, other, japanese), "comet|other", wanted = english)!!.stream)
        // and left when it is the foreign one,
        assertSame(plain, bestSource(group(plain, other, japanese), "comet|jp", wanted = english)!!.stream)
        // unless nothing else can start: a French and a Japanese release, and the series was on the Japanese one.
        val french = comet("Shameless.US.S01E02.FRENCH.2160p.WEB-DL.HEVC-GRP", resolution = "2160p", binge = "comet|fr")
        val german = comet("Shameless.US.S01E02.GERMAN.2160p.WEB-DL.HEVC-GRP", resolution = "2160p", binge = "comet|de")
        assertSame(japanese, bestSource(group(french, german, japanese), "comet|jp", wanted = english)!!.stream)
    }

    @Test fun aSourceThatFailsIsNotReplacedByAForeignOneWhileOthersAreLeft() {
        val top = comet("Shameless.US.S01E01.2160p.WEB-DL.HEVC-GRP", resolution = "2160p")
        val mid = comet("Shameless.US.S01E01.1080p.WEB-DL.x264-GRP", resolution = "1080p")
        val japanese = comet("Shameless.US.S01E01.2160p.UHD.BluRay.HEVC-JPN", "🇯🇵", resolution = "2160p")
        val groups = group(japanese, top, mid)
        // The viewer picked the middle one; below it in the list is only the foreign release.
        assertSame(top, alternativeSource(groups, mid, emptyList(), PlaybackFailure.EXPIRED, wanted = english)!!.stream)
        assertSame(japanese, alternativeSource(groups, top, listOf(mid), PlaybackFailure.EXPIRED, wanted = english)!!.stream)
    }

    @Test fun theSameReleaseIsRecognisedUnderANewLink() {
        fun listing(url: String, file: String?, binge: String? = "comet|abc", size: Long? = 4_000_000_000, addon: String = "comet") =
            StreamDescriptor(addon, buildJsonObject {
                put("name", "[RD⚡] Comet 1080p"); put("url", url)
                putJsonObject("behaviorHints") { file?.let { put("filename", it) }; binge?.let { put("bingeGroup", it) }; size?.let { put("videoSize", it) } }
            })
        val saved = listing("https://resolver.test/playback/old", "Show.S01E01.1080p.mkv")
        assertTrue(sameRelease(saved, listing("https://resolver.test/playback/new", "Show.S01E01.1080p.mkv")))
        // The core keeps fewer fields than the addon lists: a missing one is not a difference.
        assertTrue(sameRelease(listing("https://resolver.test/playback/old", "Show.S01E01.1080p.mkv", binge = null, size = null),
            listing("https://resolver.test/playback/new", "Show.S01E01.1080p.mkv")))
        assertFalse(sameRelease(saved, listing("https://resolver.test/playback/new", "Show.S01E01.720p.mkv")))
        assertFalse(sameRelease(saved, listing("https://resolver.test/playback/new", "Show.S01E01.1080p.mkv", binge = "comet|other")))
        assertFalse(sameRelease(saved, listing("https://resolver.test/playback/new", "Show.S01E01.1080p.mkv", size = 1)))
        assertFalse("another addon's listing is another source", sameRelease(saved, listing("https://resolver.test/playback/old", "Show.S01E01.1080p.mkv", addon = "other")))
        // Without a file name the link itself is all there is.
        assertTrue(sameRelease(listing("https://cdn.test/a.mkv", null), listing("https://cdn.test/a.mkv", null)))
        assertFalse(sameRelease(listing("https://cdn.test/a.mkv", null), listing("https://cdn.test/b.mkv", null)))
        fun torrent(hash: String, index: Int) = StreamDescriptor("torrents", buildJsonObject { put("infoHash", hash); put("fileIdx", index) })
        assertTrue(sameRelease(torrent("ABCDEF0123456789abcdef0123456789abcdef01", 3), torrent("abcdef0123456789abcdef0123456789abcdef01", 3)))
        assertFalse(sameRelease(torrent("abcdef0123456789abcdef0123456789abcdef01", 3), torrent("abcdef0123456789abcdef0123456789abcdef01", 4)))
    }

    @Test fun aForeignReleaseIsNamedOnItsBadge() {
        assertEquals("Japanese", languageLabel(setOf("ja"), Locale.ENGLISH))
        assertEquals("French, German", languageLabel(linkedSetOf("fr", "de", "it"), Locale.ENGLISH))
        assertNull(languageLabel(emptySet(), Locale.ENGLISH))
    }
}
