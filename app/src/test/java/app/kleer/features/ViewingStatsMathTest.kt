package app.kleer.features

import app.kleer.core.LibraryEntry
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewingStatsMathTest {
    private val today = LocalDate.of(2026, 12, 10)
    private val h = 3_600_000L
    private fun day(date: LocalDate) = date.toEpochDay().toInt()
    private fun entry(id: String, type: String, overall: Long, current: Long = 0, times: Int = 0, field: String? = null, name: String = id) =
        LibraryEntry(id, type, name, "https://img.test/$id.jpg", true, times > 0, null, 0, 0,
            lastWatched = "2026-12-09T12:00:00Z", overallWatchedMs = overall, timeWatchedMs = current, timesWatched = times, watchedField = field)

    // Show C: 10 episodes of 1 h watched through; the core's overall counts all but the last twice (19 h).
    private val library = listOf(
        entry("tt1", "movie", 2 * h, times = 1, name = "Film A"),
        entry("tt2", "movie", 3 * h, times = 2, name = "Film B"),
        entry("tt3", "series", 19 * h, current = h, times = 10, field = "c9", name = "Show C"),
        entry("tt4", "series", 7 * h, current = h, times = 4, name = "Show D"),
        entry("saved", "movie", 0),
    )
    private val counts = mapOf("c9" to 9)
    private fun totals(log: List<ViewingLogEntry> = emptyList(), since: LocalDate = today) =
        ViewingStatsMath.totals(library, log, day(since), today, count = { counts[it] ?: 0 })

    @Test fun hoursComeOnlyFromTheLogAndCountsFromTheHistory() {
        val t = totals()
        // Nothing logged yet: no hour is taken from the synced history.
        assertEquals(0L, t.logged); assertEquals(0L, t.thisMonth); assertEquals(0L, t.thisYear)
        assertEquals("None yet", ViewingStatsMath.words(t.logged))
        assertEquals(2, t.filmsFinished)
        // Watched marks first; a series without readable marks falls back to its finished count.
        assertEquals(9 + 4, t.episodesFinished)
        assertFalse(t.empty)
    }

    @Test fun mostWatchedUsesTheCorrectedEstimateAndShowsCountsNotHours() {
        val t = totals()
        // Show C: (19 + 1) / 2 = 10 h, Show D: (7 + 1) / 2 = 4 h, Film B 3 h, Film A 2 h. Uncorrected, D (7) would lead B.
        assertEquals(listOf("tt3", "tt4", "tt2", "tt1"), t.topTitles.map { it.id })
        assertEquals(10 * h, t.topTitles[0].weight)
        assertEquals(listOf("9 episodes", "4 episodes", "Watched 2 times", "Watched"), t.topTitles.map { it.caption })
        assertTrue(t.topTitles.none { it.caption.orEmpty().contains(" h") })
    }

    @Test fun periodsComeFromTheLogAndSayWhereTheLogBegan() {
        val since = LocalDate.of(2026, 11, 20)
        val log = listOf(
            ViewingLogEntry(day(LocalDate.of(2026, 11, 22)), "movie", "tt2", h / 2),
            ViewingLogEntry(day(LocalDate.of(2026, 12, 2)), "series", "tt3", 3 * h),
            ViewingLogEntry(day(LocalDate.of(2026, 12, 9)), "movie", "tt1", 2 * h),
        )
        val t = totals(log, since)
        assertEquals(5 * h + h / 2, t.logged)
        assertEquals(5 * h, t.thisMonth)
        assertEquals(5 * h + h / 2, t.thisYear)
        assertEquals(2 * h + h / 2, t.filmMs); assertEquals(3 * h, t.seriesMs)
        assertEquals("Since 20 Nov 2026", ViewingStatsMath.loggedLabel(t))
        assertEquals("This month", ViewingStatsMath.monthLabel(t))
        assertEquals("This year, since 20 Nov", ViewingStatsMath.yearLabel(t))
        val fresh = totals(emptyList(), today)
        assertEquals("This month, since 10 Dec", ViewingStatsMath.monthLabel(fresh))
        assertEquals("This year, since 10 Dec", ViewingStatsMath.yearLabel(fresh))
        assertTrue(ViewingStatsMath.note(t).startsWith("Hours are real playing time on this device since 20 Nov 2026."))
    }

    @Test fun withAFullLogTheYearIsComplete() {
        val log = listOf(
            // Final review: a Real-Debrid file (no catalog title) watched first counts in the hours, but is never named.
            ViewingLogEntry(day(LocalDate.of(2026, 1, 2)), "movie", app.kleer.playback.DIRECT_ID_PREFIX + "rd:1", h / 2),
            ViewingLogEntry(day(LocalDate.of(2026, 1, 3)), "movie", "tt2", h / 2),
            ViewingLogEntry(day(LocalDate.of(2026, 12, 2)), "series", "tt3", 3 * h),
            ViewingLogEntry(day(LocalDate.of(2026, 12, 9)), "movie", "tt1", 2 * h),
            ViewingLogEntry(day(LocalDate.of(2025, 12, 20)), "series", "tt3", h),
        )
        val t = totals(log, LocalDate.of(2025, 12, 1))
        assertEquals("This year", ViewingStatsMath.yearLabel(t))
        assertEquals(6 * h, t.thisYear)
        val r = t.review
        assertEquals(12 to 5 * h, r.busiestMonth)
        assertEquals(LocalDate.of(2026, 12, 2) to 3 * h, r.longestDay)
        assertEquals("Show C", r.topSeries!!.name)
        assertEquals(LocalDate.of(2026, 1, 3), r.firstTitle!!.first)
        assertEquals("Film B", r.firstTitle!!.second.name)
        assertFalse(r.partial)
    }

    @Test fun aYearTheLogDidNotCoverIsPartialNotHidden() {
        val log = listOf(ViewingLogEntry(day(today), "movie", "tt1", h))
        val r = totals(log, LocalDate.of(2026, 11, 1)).review
        assertNull(r.firstTitle)
        assertNull(r.topSeries)
        assertTrue(r.partial)
        val fresh = totals().review
        assertTrue(fresh.empty); assertTrue(fresh.partial)
    }

    @Test fun genresFollowTheEstimateUntilTheLogHasAMonthThenTheLog() {
        val known = mapOf("tt3" to listOf("Drama", "Crime"), "tt1" to listOf("Comedy", "Drama"), "tt2" to listOf("Comedy"))
        val early = totals(listOf(ViewingLogEntry(day(today), "movie", "tt1", 9 * h)), today.minusDays(5))
        assertFalse(early.genresFromLog)
        // Estimates: Drama 10 + 2, Crime 10, Comedy 2 + 3.
        assertEquals(listOf("Drama", "Crime", "Comedy"), ViewingStatsMath.genres(early.genreTitles, known).map { it.name })
        val later = totals(listOf(ViewingLogEntry(day(today), "movie", "tt1", 9 * h), ViewingLogEntry(day(today), "series", "tt3", h)),
            today.minusDays(ViewingStatsMath.GENRES_FROM_LOG_DAYS.toLong()))
        assertTrue(later.genresFromLog)
        // The log: Comedy 9, Drama 9 + 1, Crime 1.
        assertEquals(listOf("Drama", "Comedy", "Crime"), ViewingStatsMath.genres(later.genreTitles, known).map { it.name })
        assertTrue(ViewingStatsMath.note(later).endsWith("top genres from your hours here."))
        assertEquals(5, ViewingStatsMath.genres(early.genreTitles, mapOf("tt3" to listOf("a", "b", "c", "d", "e", "f", "g"))).size)
    }

    @Test fun watchedMarksAreCountedOncePerField() {
        val before = WatchedCounts.counted
        WatchedCounts.of("tt1:1:4:4:eJzjBgAADAAM"); WatchedCounts.of("tt1:1:4:4:eJzjBgAADAAM")
        assertEquals(3, WatchedCounts.of("tt1:1:4:4:eJzjBgAADAAM"))
        assertEquals(before + 1, WatchedCounts.counted)
    }

    @Test fun timeInWords() {
        assertEquals("None yet", ViewingStatsMath.words(0))
        assertEquals("Under a minute", ViewingStatsMath.words(30_000))
        assertEquals("45 min", ViewingStatsMath.words(45 * 60_000L))
        assertEquals("2 h", ViewingStatsMath.words(2 * h))
        assertEquals("12 h 5 min", ViewingStatsMath.words(12 * h + 5 * 60_000L))
    }
}
