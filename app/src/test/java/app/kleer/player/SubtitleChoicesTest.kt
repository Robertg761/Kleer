package app.kleer.player

import app.kleer.playback.PlaybackTrack
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class SubtitleChoicesTest {
    private fun addon(id: String, label: String, language: String?, selected: Boolean = false) =
        PlaybackTrack("external:addon:k:$id", label, selected, language)
    private fun source(n: Int, label: String, language: String?) = PlaybackTrack("external:stream:$n", label, false, language)
    private fun embedded(id: String, label: String, language: String?) = PlaybackTrack(id, label, false, language)
    private fun entries(tracks: List<PlaybackTrack>, preferred: String? = null, device: List<String> = emptyList()) =
        subtitleEntries(tracks, preferred, device, Locale.ENGLISH)
    private fun names(entries: List<SubtitleEntry>) = entries.map {
        when (it) { is SubtitleEntry.Track -> it.track.label; is SubtitleEntry.Language -> it.summary }
    }
    private fun languages(entries: List<SubtitleEntry>) = entries.map {
        when (it) { is SubtitleEntry.Track -> subtitleLanguageName(it.track); is SubtitleEntry.Language -> it.name }
    }
    /** Two files each, so every language is a group. */
    private fun pairs(vararg languages: Pair<String, String?>) = languages.flatMap { (name, tag) ->
        (1..2).map { addon("$name$it", "$name · Addon ($it)", tag) }
    }

    @Test fun shortListsKeepTheEngineOrderUngrouped() {
        val tracks = listOf(embedded("2:0", "English · Forced", "eng")) +
            (1..SUBTITLE_FLAT_LIMIT).map { if (it % 2 == 0) addon("es$it", "Spanish · Addon ($it)", "spa") else addon("en$it", "English · Addon ($it)", "eng") }
        val result = entries(tracks, preferred = "spa", device = listOf("en-US"))
        assertTrue(result.all { it is SubtitleEntry.Track })
        assertEquals(tracks.map { it.label }, names(result))
    }

    @Test fun limitBoundary() {
        fun english(count: Int) = (1..count).map { addon("en$it", "English · Addon ($it)", "eng") }
        assertTrue(entries(english(SUBTITLE_FLAT_LIMIT)).all { it is SubtitleEntry.Track })
        val grouped = entries(english(SUBTITLE_FLAT_LIMIT + 1))
        assertEquals(listOf("English · ${SUBTITLE_FLAT_LIMIT + 1} subtitles"), names(grouped))
        // Embedded tracks never count towards the limit.
        val withEmbedded = (1..20).map { embedded("2:$it", "Track $it", "eng") } + english(SUBTITLE_FLAT_LIMIT)
        assertTrue(entries(withEmbedded).all { it is SubtitleEntry.Track })
        assertTrue(entries(emptyList()).isEmpty())
    }

    @Test fun longListsGroupSourceAndAddonSubtitlesByLanguageAfterEmbeddedTracks() {
        val spanishSource = source(0, "Spanish · Source", "spa")
        val spanishAddon = addon("es", "Spanish · Addon", "spa")
        val tracks = listOf(embedded("3:0", "French · PGS", "fra"), spanishSource, spanishAddon) +
            (1..6).map { addon("en$it", "English · Addon ($it)", "eng") } + addon("el", "Greek · Addon", "ell")
        val result = entries(tracks)
        assertEquals(listOf("French · PGS", "English · 6 subtitles", "Greek · Addon", "Spanish · 2 subtitles"), names(result))
        assertEquals(listOf(spanishSource, spanishAddon), (result[3] as SubtitleEntry.Language).tracks)
        assertEquals((1..6).map { "English · Addon ($it)" }, (result[1] as SubtitleEntry.Language).tracks.map { it.label })
        assertTrue(result[2] is SubtitleEntry.Track) // a one-file language needs no extra click
    }

    @Test fun rememberedLanguageThenDeviceLanguagesThenAlphabeticalThenUnknown() {
        val tracks = pairs("Spanish" to "spa", "Unknown language" to null, "English" to "eng", "Greek" to "ell",
            "German" to "deu", "French" to "fra")
        val result = entries(tracks, preferred = "fr", device = listOf("de-AT", "en-US"))
        assertEquals(listOf("French", "German", "English", "Greek", "Spanish", "Unknown language"), languages(result))
        // Without a remembered or device language, plain alphabetical order with untagged groups last.
        assertEquals(listOf("English", "French", "German", "Greek", "Spanish", "Unknown language"), languages(entries(tracks)))
    }

    @Test fun exactRememberedTagComesBeforeTheSameBaseLanguage() {
        val tracks = (1..5).map { addon("pt$it", "Portuguese · Addon ($it)", "por") } +
            (1..5).map { addon("pb$it", "Portuguese (Brazil) · Addon ($it)", "pob") }
        assertEquals(listOf("Portuguese (Brazil)", "Portuguese"), languages(entries(tracks, preferred = "pob")))
        assertEquals(listOf("Portuguese", "Portuguese (Brazil)"), languages(entries(tracks, preferred = "por")))
        // An invalid stored preference is ignored rather than matched.
        assertEquals(listOf("Portuguese", "Portuguese (Brazil)"), languages(entries(tracks, preferred = "Portuguese!")))
    }

    @Test fun rememberedVariantComesFirstWhateverItsSpelling() {
        val portuguese = (1..5).map { addon("pb$it", "Portuguese (Brazil) · Addon ($it)", "pt-br") } +
            (1..5).map { addon("pt$it", "Portuguese · Addon ($it)", "por") }
        assertEquals(listOf("Portuguese (Brazil)", "Portuguese"), languages(entries(portuguese, preferred = "pob")))
        assertEquals(listOf("Portuguese", "Portuguese (Brazil)"), languages(entries(portuguese, preferred = "pt")))
        val chinese = (1..5).map { addon("hs$it", "Chinese (Simplified) · Addon ($it)", "zh-hans") } +
            (1..5).map { addon("tw$it", "Chinese (Traditional) · Addon ($it)", "zh-tw") }
        assertEquals(listOf("Chinese (Traditional)", "Chinese (Simplified)"), languages(entries(chinese, preferred = "zh-hant")))
        assertEquals(listOf("Chinese (Simplified)", "Chinese (Traditional)"), languages(entries(chinese, preferred = "zh-hans")))
    }

    @Test fun untaggedSubtitleJoinsTheLanguageItsLabelNames() {
        val tracks = (1..8).map { addon("en$it", "English · Addon ($it)", "eng") } + addon("raw", "English · Addon (9)", null)
        val result = entries(tracks)
        assertEquals(1, result.size)
        val english = result.single() as SubtitleEntry.Language
        assertEquals("English", english.name)
        assertEquals(9, english.tracks.size)
        assertEquals("English · Addon (9)", english.tracks.last().label)
    }

    @Test fun deviceRegionTagsMatchThreeLetterTrackLanguages() {
        val tracks = pairs("Arabic" to "ara", "English" to "eng", "French" to "fra", "Zulu" to "zul") + addon("x", "Danish · Addon", "dan")
        assertEquals(listOf("English", "Arabic", "Danish", "French", "Zulu"), languages(entries(tracks, device = listOf("en-GB"))))
        assertEquals(listOf("Zulu", "English", "Arabic", "Danish", "French"), languages(entries(tracks, device = listOf("zu-ZA", "en-GB"))))
    }

    @Test fun languageGroupReportsTheCurrentChoice() {
        val englishEmbedded = embedded("2:0", "English · Forced", "eng")
        val english = (1..9).map { addon("en$it", "English · Addon ($it)", "eng", selected = it == 3) }
        val tracks = listOf(englishEmbedded) + english + addon("el", "Greek · Addon", "ell")
        val result = entries(tracks)
        val group = result.filterIsInstance<SubtitleEntry.Language>().single()
        assertTrue(group.selected)
        assertEquals("English · 9 subtitles", group.summary)
        assertFalse(SubtitleEntry.Language("Greek", listOf(tracks.last())).selected)
        assertEquals(english, subtitleVariants(tracks, "English"))
        assertEquals(english.take(2), subtitleVariants(listOf(englishEmbedded) + english.take(2), "English")) // a short list works too
        assertTrue(subtitleVariants(tracks, null).isEmpty())
        assertTrue(subtitleVariants(tracks, "Klingon").isEmpty())
        assertTrue(subtitleVariants(emptyList(), "English").isEmpty())
    }

    @Test fun keysAreStableAndDistinct() {
        val tracks = listOf(embedded("2:0", "English · Forced", "eng")) +
            pairs("English" to "eng", "Spanish" to "spa", "Unknown language" to null) + addon("el", "Greek · Addon", "ell") +
            (1..3).map { addon("de$it", "German · Addon ($it)", "deu") }
        val result = entries(tracks)
        assertEquals(result.size, result.map { it.key }.toSet().size)
        result.forEach { entry ->
            when (entry) {
                is SubtitleEntry.Track -> assertEquals(entry.track.id, entry.key)
                is SubtitleEntry.Language -> assertEquals("language:${entry.name}", entry.key)
            }
        }
        // Arriving addon results keep every existing key.
        val more = entries(tracks + addon("es9", "Spanish · Addon (9)", "spa"))
        assertTrue(more.map { it.key }.containsAll(result.map { it.key }))
    }

    @Test fun focusFollowsAFileAbsorbedIntoItsLanguage() {
        // 8 flat rows become grouped when the ninth arrives: the focused file is now inside "English · N subtitles".
        val torrent = source(0, "English · Torrent", "eng")
        val flat = listOf(torrent) + (1..7).map { addon("en$it", "English · Addon ($it)", "eng") }
        val focused = entries(flat).first { it.key == torrent.id }
        val grouped = entries(flat + addon("el", "Greek · Addon", "ell"))
        assertEquals("language:English", subtitleFocusSuccessor(focused, grouped)?.key)
        // Already grouped: a one-file language row becomes a group when a second file of it arrives.
        val greek = grouped.first { it.key == "external:addon:k:el" }
        assertTrue(greek is SubtitleEntry.Track)
        val later = entries(flat + addon("el", "Greek · Addon", "ell") + addon("el2", "Greek · Addon (2)", "ell"))
        assertEquals("language:Greek", subtitleFocusSuccessor(greek, later)?.key)
        assertEquals(2, (subtitleFocusSuccessor(greek, later) as SubtitleEntry.Language).tracks.size)
    }

    @Test fun focusStaysPutWhileItsRowIsListedAndIsNotInventedForRemovedRows() {
        val tracks = (1..9).map { addon("en$it", "English · Addon ($it)", "eng") } + addon("el", "Greek · Addon", "ell")
        val result = entries(tracks)
        // Rows that survive keep Compose's focus, whatever moved around them.
        result.forEach { assertNull(subtitleFocusSuccessor(it, entries(tracks + addon("es", "Spanish · Addon", "spa")))) }
        val greek = result.first { it.key == "external:addon:k:el" }
        assertNull(subtitleFocusSuccessor(greek, entries(tracks.dropLast(1)))) // its subtitles are gone
        assertNull(subtitleFocusSuccessor(greek, emptyList()))
        val embeddedRow = SubtitleEntry.Track(embedded("2:0", "English · Forced", "eng"))
        assertNull(subtitleFocusSuccessor(embeddedRow, result)) // embedded tracks are never grouped
    }

    @Test fun focusOnASplitLanguageMovesToItsFirstFile() {
        val english = (1..9).map { addon("en$it", "English · Addon ($it)", "eng") }
        val group = entries(english).single()
        val forced = embedded("2:0", "English · Forced", "eng")
        // The list shrank below the limit (results replaced): flat rows again, after the embedded track of the same language.
        val flat = entries(listOf(forced) + english.drop(2))
        assertEquals(english[2].id, subtitleFocusSuccessor(group, flat)?.key)
        assertNull(subtitleFocusSuccessor(group, entries(listOf(forced)))) // no file of that language is left
    }

    @Test fun aRegroupedRowStaysTheAnchorUntilFocusReachesItsSuccessor() {
        val torrent = source(0, "English · Torrent", "eng")
        val flat = listOf(embedded("2:0", "English · Forced", "eng"), torrent) + (1..7).map { addon("en$it", "English · Addon ($it)", "eng") }
        val lost = entries(flat).first { it.key == torrent.id }
        val grouped = entries(flat + addon("el", "Greek · Addon", "ell"))
        val forced = grouped.first { it.key == "2:0" }
        // Compose hands the lost focus to the row nearest the dialog's top: that must not erase where it belongs.
        assertSame(lost, subtitleFocusAnchor(lost, forced, grouped))
        // Reaching the language that now holds the file hands the anchor on.
        val english = grouped.first { it.key == "language:English" }
        assertSame(english, subtitleFocusAnchor(lost, english, grouped))
        // Ordinary moves, a first focus, and a removed row with nothing to follow take the newly focused row.
        assertSame(english, subtitleFocusAnchor(forced, english, grouped))
        assertSame(forced, subtitleFocusAnchor(null, forced, grouped))
        assertSame(forced, subtitleFocusAnchor(lost, forced, entries(listOf(embedded("2:0", "English · Forced", "eng")))))
    }

    @Test fun languageNamesComeFromTheLabelPrefix() {
        assertEquals("English", subtitleLanguageName(addon("a", "English · Addon (2)", "eng")))
        assertEquals("Portuguese (Brazil)", subtitleLanguageName(addon("b", "Portuguese (Brazil) · Source", "pob")))
        assertEquals("Klingon", subtitleLanguageName(addon("c", "Klingon", null)))
        assertEquals("Unknown language", subtitleLanguageName(addon("d", " · Addon", null)))
    }
}
