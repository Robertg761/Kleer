package app.kleer.features

import app.kleer.core.LibraryEntry
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

/** "Surprise me": what can be picked, and that the picks move on. */
class SurprisePickerTest {
    private fun entry(id: String, type: String = "movie", watched: Boolean = false, position: Long = 0, inLibrary: Boolean = true) =
        LibraryEntry(id, type, "Title $id", null, inLibrary, watched, null, position, 50 * 60_000L)

    @Test fun finishedAndUnsavedTitlesAreNeverPicked() {
        val library = listOf(entry("done", watched = true), entry("history", inLibrary = false), entry("fresh"))
        repeat(20) { seed -> assertEquals("fresh", SurprisePicker.pick(library, null, emptyList(), Random(seed))?.id) }
        assertEquals(listOf("fresh"), SurprisePicker.eligible(library, null).map { it.id })
    }

    @Test fun titlesNotStartedArePreferredAndInProgressOnesAreTheFallback() {
        val library = listOf(entry("going", position = 60_000), entry("new"))
        repeat(20) { seed -> assertEquals("new", SurprisePicker.pick(library, null, emptyList(), Random(seed))?.id) }
        val onlyGoing = listOf(entry("going", position = 60_000), entry("parked", "series", watched = true, position = 1))
        val picked = (0 until 40).map { SurprisePicker.pick(onlyGoing, null, emptyList(), Random(it))?.id }.toSet()
        assertEquals(setOf("going", "parked"), picked)
    }

    @Test fun theMoviesChipWithNoUnwatchedFilmPicksNothingAndSaysSo() {
        val library = listOf(entry("seen", watched = true), entry("show", "series"))
        assertNull(SurprisePicker.pick(library, SurprisePicker.typeOf("Movies"), emptyList(), Random(1)))
        assertEquals("show", SurprisePicker.pick(library, SurprisePicker.typeOf("Series"), emptyList(), Random(1))?.id)
        assertEquals("Nothing unwatched in your Library", NothingUnwatched)
    }

    @Test fun theLastPicksAreNotRepeated() {
        val library = (1..5).map { entry("t$it") }
        var recent = emptyList<String>()
        val random = Random(7)
        val picks = (1..30).map {
            val picked = SurprisePicker.pick(library, null, recent, random)!!
            assertFalse("${picked.id} was among $recent", SurprisePicker.key(picked) in recent)
            recent = SurprisePicker.remember(recent, picked)
            picked.id
        }
        assertTrue(recent.size <= SurprisePicker.RECENT)
        assertEquals(5, picks.toSet().size)
    }

    @Test fun withTwoTitlesThePickAlternatesAndWithOneItStays() {
        val two = listOf(entry("a"), entry("b"))
        var recent = emptyList<String>()
        val picks = (1..6).map { SurprisePicker.pick(two, null, recent, Random(it))!!.also { p -> recent = SurprisePicker.remember(recent, p) }.id }
        picks.zipWithNext().forEach { (x, y) -> assertNotEquals(x, y) }
        val one = listOf(entry("a"))
        assertEquals("a", SurprisePicker.pick(one, null, listOf("movie:a"), Random(1))?.id)
    }

    @Test fun theLibrarysTypeChipIsRespected() {
        val library = listOf(entry("m"), entry("s", "series"))
        repeat(10) { seed ->
            assertEquals("s", SurprisePicker.pick(library, SurprisePicker.typeOf("Series"), emptyList(), Random(seed))?.id)
            assertEquals("m", SurprisePicker.pick(library, SurprisePicker.typeOf("Movies"), emptyList(), Random(seed))?.id)
        }
        assertNull(SurprisePicker.typeOf("All"))
        assertNull(SurprisePicker.typeOf("In progress"))
        assertNull(SurprisePicker.pick(listOf(entry("m")), "series", emptyList(), Random(1)))
    }

    @Test fun nothingUnwatchedPicksNothing() {
        assertNull(SurprisePicker.pick(emptyList(), null, emptyList(), Random(1)))
        assertNull(SurprisePicker.pick(listOf(entry("a", watched = true), entry("s", "series", watched = true)), null, emptyList(), Random(1)))
    }
}
