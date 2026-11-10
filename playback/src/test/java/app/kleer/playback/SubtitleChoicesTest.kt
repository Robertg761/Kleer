package app.kleer.playback

import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class SubtitleChoicesTest {
    private fun sub(id: String, language: String, url: String = "https://s.test/$id", forced: Boolean = false,
        sdh: Boolean = false, name: String? = null) = ExternalSubtitle(id, language, url, forced, sdh, name)

    @Test fun sourceThenTorrentThenAddonEachByPreferredLanguage() {
        val list = listOf(sub("addon:a:1", "fr"), sub("addon:a:2", "en"), sub("torrent:7", "fr"), sub("stream:0", "de"),
            sub("torrent:3", "en"), sub("addon:b:1", "en"), sub("stream:1", "fr"))
        val ordered = orderExternalSubtitles(list, preferred = "en", deviceLanguage = "ja")
        assertEquals(listOf("stream:0", "stream:1", "torrent:3", "torrent:7", "addon:a:2", "addon:b:1", "addon:a:1"), ordered.map { it.id })
    }

    @Test fun labelsNameTheOriginAndTorrentFlags() {
        val ordered = listOf(sub("stream:0", "en"), sub("torrent:1", "en", forced = true), sub("torrent:2", "eng", sdh = true),
            sub("torrent:3", "en"), sub("torrent:4", "en"), sub("addon:a:1", "fr"), sub("addon:a:2", "und"))
        assertEquals(listOf("English · Source", "English · Forced · Torrent", "English · SDH · Torrent", "English · Torrent (1)",
            "English · Torrent (2)", "French · Addon", "und · Addon"), externalSubtitleLabels(ordered, Locale.ENGLISH))
    }

    @Test fun unknownTorrentLanguageShowsTheSanitizedFileName() {
        val labels = externalSubtitleLabels(listOf(sub("torrent:1", "und", name = "movie.srt"),
            sub("torrent:2", "und", name = "‮gnp.\u0007" + "x".repeat(60) + ".srt", forced = true),
            sub("torrent:3", "und")), Locale.ENGLISH)
        assertEquals("movie.srt · Torrent", labels[0])
        assertEquals("gnp." + "x".repeat(36) + " · Forced · Torrent", labels[1])
        assertEquals("Unknown language · Torrent", labels[2])
        assertNull(fileLabel("\u0000‏ "))
        // A surrogate pair is never cut in half.
        assertEquals("a".repeat(39), fileLabel("a".repeat(39) + "😀" + "b"))
    }

    @Test fun automaticChoicePrefersReleaseFilesOverAddonsAndSkipsForcedAndTried() {
        val list = listOf(sub("addon:a:1", "en"), sub("torrent:1", "en", forced = true), sub("torrent:2", "en"),
            sub("torrent:3", "fr"), sub("stream:0", "fr"))
        assertEquals("torrent:2", automaticExternalCandidate(list, "en", emptySet())?.id)
        assertEquals("addon:a:1", automaticExternalCandidate(list, "en", setOf("torrent:2"))?.id)
        assertNull(automaticExternalCandidate(list, "en", setOf("torrent:2", "addon:a:1")))
        assertEquals("stream:0", automaticExternalCandidate(list, "fr", emptySet())?.id)
    }

    @Test fun automaticChoicePrefersFullSubtitlesInTheRememberedRegionalVariant() {
        val chinese = listOf(sub("torrent:1", "zh-hans"), sub("torrent:2", "zh-hant"), sub("addon:a:1", "zt"))
        assertEquals("torrent:2", automaticExternalCandidate(chinese, "zh-hant", emptySet())?.id)
        assertEquals("torrent:1", automaticExternalCandidate(chinese, "zh-hans", emptySet())?.id)
        assertEquals("torrent:1", automaticExternalCandidate(chinese, "zh", emptySet())?.id) // No variant: list order.
        // Tiers still come first: a release file in the other variant before an addon subtitle.
        assertEquals("torrent:1", automaticExternalCandidate(chinese, "zh-hant", setOf("torrent:2"))?.id)
        assertEquals("addon:a:1", automaticExternalCandidate(chinese, "zh-hant", setOf("torrent:1", "torrent:2"))?.id)
        // SDH ("[door creaks]") only when no full subtitle in the language is left, even of another variant.
        val english = listOf(sub("torrent:1", "en", sdh = true), sub("torrent:2", "en"), sub("addon:a:1", "pt"), sub("addon:a:2", "pob"))
        assertEquals("torrent:2", automaticExternalCandidate(english, "eng", emptySet())?.id)
        assertEquals("torrent:1", automaticExternalCandidate(english, "en", setOf("torrent:2"))?.id)
        assertEquals("addon:a:2", automaticExternalCandidate(english, "pt-br", emptySet())?.id)
        val sdhOnly = listOf(sub("torrent:1", "zh-hant", sdh = true), sub("torrent:2", "zh-hans"))
        assertEquals("torrent:2", automaticExternalCandidate(sdhOnly, "zh-hant", emptySet())?.id)
        // The menu lists the remembered variant first too.
        val ordered = orderExternalSubtitles(chinese + sub("torrent:3", "en"), preferred = "zh-hant", deviceLanguage = "en")
        assertEquals(listOf("torrent:2", "torrent:1", "torrent:3", "addon:a:1"), ordered.map { it.id })
        assertTrue(sameVariant("pt-BR", "pob") && sameVariant("en", "eng") && !sameVariant("pt", "pt-br") && !sameVariant("zh-hans", "zh-tw"))
    }

    @Test fun aFailedTorrentFileLetsAnAddonSubtitleGoNextAndEachTierHasItsOwnTries() {
        val list = listOf(sub("torrent:1", "en"), sub("torrent:2", "en"), sub("torrent:3", "en"), sub("torrent:4", "en"),
            sub("addon:a:1", "en"), sub("addon:a:2", "en"))
        assertEquals("torrent:1", automaticExternalCandidate(list, "en", emptySet())?.id)
        // A slow swarm: after one torrent file failed, the addon subtitles go first, then the other torrent files.
        assertEquals("addon:a:1", automaticExternalCandidate(list, "en", setOf("torrent:1"), torrentFailed = true)?.id)
        assertEquals("torrent:2", automaticExternalCandidate(list, "en", setOf("torrent:1", "addon:a:1", "addon:a:2"), torrentFailed = true)?.id)
        // Three torrent tries never use up the addon tier's three.
        val torrentTried = setOf("torrent:1", "torrent:2", "torrent:3")
        assertEquals("addon:a:1", automaticExternalCandidate(list, "en", torrentTried)?.id)
        assertNull(automaticExternalCandidate(list, "en", torrentTried + setOf("addon:a:1", "addon:a:2")))
        assertNull(automaticExternalCandidate(list + listOf(sub("addon:b:1", "en"), sub("addon:b:2", "en")), "en",
            setOf("addon:a:1", "addon:a:2", "addon:b:1") + torrentTried))
    }

    @Test fun unrankedMergeKeepsFirstSeenOrder() {
        val current = listOf(sub("stream:0", "en"), sub("addon:a:1", "en"))
        val merged = mergeAddonSubtitles(current, listOf(sub("addon:a:2", "en"), sub("addon:a:1", "en")), ranked = false)
        assertEquals(listOf("stream:0", "addon:a:1", "addon:a:2"), merged.map { it.id })
    }

    @Test fun rankedMergePutsTheHashAwareAnswerFirstAndDropsNothing() {
        val current = listOf(sub("stream:0", "en"), sub("torrent:1", "en"), sub("addon:a:1", "en"), sub("addon:a:2", "en"))
        // The core resets every addon to Loading first: an emission with only the source subtitles changes nothing.
        assertEquals(current.map { it.id }, mergeAddonSubtitles(current, listOf(sub("stream:0", "en")), ranked = true).map { it.id })
        val ranked = mergeAddonSubtitles(current, listOf(sub("stream:0", "en"), sub("addon:a:3", "en"), sub("addon:a:2", "en")), ranked = true)
        assertEquals(listOf("stream:0", "torrent:1", "addon:a:3", "addon:a:2", "addon:a:1"), ranked.map { it.id })
        // Deduplicated by URL, so the active entry keeps exactly one place.
        assertEquals(ranked.size, ranked.distinctBy { it.url }.size)
    }

    @Test fun hashUpgradeSwitchesOnlyAnAutomaticChoiceOfTheSameAddon() {
        val active = sub("addon:os:1", "en")
        val better = sub("addon:os:9", "en")
        val latest = listOf(sub("addon:other:5", "en"), sub("addon:os:8", "en", forced = true), better, active)
        assertSame(better, hashUpgrade(latest, active, activeAutomatic = true, manualChoice = false, delayMs = 0, preferred = "en"))
        assertTrue(addonAnswered(latest, active))
        // No upgrade: manual choices, a timing adjustment, no preference, a source/torrent choice, the same top entry.
        assertNull(hashUpgrade(latest, active, activeAutomatic = false, manualChoice = false, delayMs = 0, preferred = "en"))
        assertNull(hashUpgrade(latest, active, activeAutomatic = true, manualChoice = true, delayMs = 0, preferred = "en"))
        assertNull(hashUpgrade(latest, active, activeAutomatic = true, manualChoice = false, delayMs = 250, preferred = "en"))
        assertNull(hashUpgrade(latest, active, activeAutomatic = true, manualChoice = false, delayMs = 0, preferred = null))
        assertNull(hashUpgrade(latest, sub("torrent:1", "en"), activeAutomatic = true, manualChoice = false, delayMs = 0, preferred = "en"))
        assertNull(hashUpgrade(listOf(active, better), active, activeAutomatic = true, manualChoice = false, delayMs = 0, preferred = "en"))
        // Another addon answering first cannot cause a swap, and does not count as the active addon's answer.
        val otherOnly = listOf(sub("addon:other:5", "en"))
        assertNull(hashUpgrade(otherOnly, active, activeAutomatic = true, manualChoice = false, delayMs = 0, preferred = "en"))
        assertFalse(addonAnswered(otherOnly, active))
        assertFalse(addonAnswered(latest, null))
    }
}
