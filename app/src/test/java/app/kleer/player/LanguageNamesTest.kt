package app.kleer.player

import app.kleer.playback.PlaybackTrack
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LanguageNamesTest {
    private val en = Locale.ENGLISH

    @Test fun threeLetterAndBibliographicCodesBecomeNames() {
        assertEquals("German", LanguageNames.languageName("ger", en))
        assertEquals("German", LanguageNames.languageName("deu", en))
        assertEquals("English", LanguageNames.languageName("eng", en))
        assertEquals("French", LanguageNames.languageName("fre", en))
        assertEquals("Chinese", LanguageNames.languageName("chi", en))
        assertEquals("Spanish", LanguageNames.languageName("es", en))
    }

    @Test fun regionalTagsAndProviderAliasesKeepTheirRegion() {
        assertEquals("Portuguese (Brazil)", LanguageNames.languageName("pt-BR", en))
        assertEquals("Portuguese (Brazil)", LanguageNames.languageName("pt_br", en))
        assertEquals("Portuguese (Brazil)", LanguageNames.languageName("pob", en))
        assertEquals("Portuguese", LanguageNames.languageName("por", en))
    }

    @Test fun nonLanguagesAreRejected() {
        assertNull(LanguageNames.languageName(null, en))
        assertNull(LanguageNames.languageName("", en))
        assertNull(LanguageNames.languageName("English", en))
        assertNull(LanguageNames.languageName("zzz", en))
        assertNull(LanguageNames.languageName("x".repeat(40), en))
    }

    @Test fun rowsUseLanguageFieldThenLabelThenPlainLabels() {
        val rows = LanguageNames.rows(listOf(
            PlaybackTrack("a", "ger", language = "ger"),
            PlaybackTrack("b", "pob"),
            PlaybackTrack("c", "English"),
            PlaybackTrack("d", "", language = null),
        ), en)
        assertEquals(listOf("German", "Portuguese (Brazil)", "English", "Track 4"), rows.map { it.title })
    }

    @Test fun forcedAndFullTracksOfOneLanguageKeepTheirRoles() {
        val rows = LanguageNames.rows(listOf(
            PlaybackTrack("1", "French · Forced", language = "fr"),
            PlaybackTrack("2", "French · French Full", language = "fr"),
            PlaybackTrack("3", "English · English Full", language = "en")), en)
        assertEquals(listOf("French · Forced", "French · Full", "English · Full"), rows.map { it.title })
    }

    @Test fun numberedAddonSubtitlesKeepBothBrackets() {
        val rows = LanguageNames.rows(listOf(
            PlaybackTrack("external:1", "English · Addon (1)", language = "en"),
            PlaybackTrack("external:2", "English · Addon (2)", language = "en")), en)
        assertEquals(listOf("English · Addon (1)", "English · Addon (2)"), rows.map { it.title })
    }

    @Test fun identicalNamesAreNumbered() {
        val rows = LanguageNames.rows(listOf(
            PlaybackTrack("a", "ger"), PlaybackTrack("b", "ger"), PlaybackTrack("c", "ger")), en)
        assertEquals(listOf("German", "German 2", "German 3"), rows.map { it.title })
    }

    @Test fun labelDetailDisambiguatesDuplicateNames() {
        val rows = LanguageNames.rows(listOf(
            PlaybackTrack("a", "German AC3 5.1", language = "de"),
            PlaybackTrack("b", "German AAC 2.0", language = "de")), en)
        assertEquals(listOf("German · AC3 5.1", "German · AAC 2.0"), rows.map { it.title })
    }

    @Test fun duplicateDetailThatDoesNotDifferFallsBackToNumbers() {
        val rows = LanguageNames.rows(listOf(
            PlaybackTrack("a", "German 5.1", language = "de"),
            PlaybackTrack("b", "German 5.1", language = "de")), en)
        assertEquals(listOf("German", "German 2"), rows.map { it.title })
    }

    @Test fun undeterminedLanguagesBecomeNumberedUnknownTracks() {
        val rows = LanguageNames.rows(listOf(
            PlaybackTrack("a", "und", language = "und"),
            PlaybackTrack("b", "English", language = "en"),
            PlaybackTrack("c", "", language = "und"),
            PlaybackTrack("d", "unk")), en)
        assertEquals(listOf("Unknown language · Track 1", "English", "Unknown language · Track 3", "Unknown language · Track 4"),
            rows.map { it.title })
    }

    @Test fun labelDetailIsShownEvenWhenNamesAreUnique() {
        val rows = LanguageNames.rows(listOf(
            PlaybackTrack("a", "English 5.1", language = "en"),
            PlaybackTrack("b", "Track 2", language = "fr"),
            PlaybackTrack("c", "German", language = "de")), en)
        assertEquals(listOf("English · 5.1", "French", "German"), rows.map { it.title })
    }

    /** Issue #52: the second English track is the SDH one, and says so. */
    @Test fun aPlainTrackAndItsSdhTwinAreToldApartByTheMark() {
        val rows = LanguageNames.rows(listOf(
            PlaybackTrack("s1", "English", language = "en"),
            PlaybackTrack("s2", "English · SDH", language = "en")), en)
        assertEquals(listOf("English", "English · SDH"), rows.map { it.title })
    }
}
