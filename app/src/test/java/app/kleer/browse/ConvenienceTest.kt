package app.kleer.browse

import app.kleer.core.LibraryEntry
import org.junit.Assert.*
import org.junit.Test

class ConvenienceTest {
    @Test fun matchingIgnoresCasePunctuationAndAccents() {
        assertTrue(similarTitle("amelie", "Amélie"))
        assertTrue(similarTitle("wall-e", "WALL·E"))
        assertFalse(similarTitle("", "WALL·E"))
    }
    @Test fun suggestionsHandleTyposAndRejectUnrelatedTitles() {
        assertTrue(similarTitle("matrx", "Matrix"))
        assertTrue(similarTitle("Inceptoin", "Inception"))
        assertFalse(similarTitle("Dune", "Dawn"))
    }
    @Test fun staleProgressCanBeHiddenWithoutDroppingUnknownDatesOrUnstartedNextEpisodes() {
        val now = 200L * 86_400_000
        fun entry(id: String, at: Long) = LibraryEntry(id, "series", id, null, true, false, id, 1, 120000, at)
        val library = listOf(entry("unknown", 0), entry("old", 1), entry("today", now), entry("done", now).copy(positionMs = 0))
        assertEquals(listOf("today","unknown"), recentProgress(library, true, now).map { it.id })
        assertEquals(listOf("today","old","unknown"), recentProgress(library, false, now).map { it.id })
    }
}
