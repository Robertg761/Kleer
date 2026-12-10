package app.kleer.features

import app.kleer.core.LibraryEntry
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewingStatsMathTest {
    private val zone = ZoneOffset.UTC
    private val today = LocalDate.of(2026, 12, 10)
    private val h = 3_600_000L
    private fun day(date: LocalDate) = date.toEpochDay().toInt()
    private fun at(date: LocalDate) = date.atStartOfDay(zone).toInstant().toEpochMilli() + 12 * h
    private fun entry(id: String, type: String, ms: Long, last: LocalDate?, times: Int = 0, videos: Int = 0, name: String = id) =
        LibraryEntry(id, type, name, "https://img.test/$id.jpg", true, times > 0, null, 0, 0,
            lastWatchedAt = last?.let(::at) ?: 0, overallWatchedMs = ms, timesWatched = times, watchedVideos = videos)

    private val library = listOf(
        entry("tt1", "movie", 2 * h, LocalDate.of(2026, 12, 9), times = 1, name = "Film A"),
        entry("tt2", "movie", h / 2, LocalDate.of(2026, 3, 1), times = 0, name = "Film B"),
        entry("tt3", "series", 10 * h, LocalDate.of(2026, 12, 10), times = 12, videos = 9, name = "Show C"),
        entry("tt4", "series", 3 * h, LocalDate.of(2025, 6, 1), times = 4, videos = 0, name = "Show D"),
        entry("saved", "movie", 0, null),
    )

    @Test fun totalsFromTheSyncedHistory() {
        val t = ViewingStatsMath.totals(library, emptyList(), day(today), today, zone)
        assertEquals(15 * h + h / 2, t.allTime)
        assertEquals(1, t.filmsFinished)
        // Watched marks first; a series without readable marks falls back to its finished count.
        assertEquals(9 + 4, t.episodesFinished)
        assertEquals(2 * h + h / 2, t.filmMs)
        assertEquals(13 * h, t.seriesMs)
        assertEquals(listOf("tt3", "tt4", "tt1", "tt2"), t.topTitles.map { it.id })
    }

    @Test fun beforeTheLogDatedTotalsAreEstimatedAndSaySo() {
        // The log began today: this year is estimated from "last watched" dates.
        val t = ViewingStatsMath.totals(library, emptyList(), day(today), today, zone)
        assertTrue(t.thisYear.estimated)
        // tt1 (9 Dec) and tt2 (1 Mar) were last watched this year before the log; tt3 today is not before it.
        assertEquals(2 * h + h / 2, t.thisYear.ms)
        assertTrue(t.thisMonth.estimated)
        assertEquals(2 * h, t.thisMonth.ms)
        assertTrue(note(t).contains("Counted on this device since 10 Dec 2026; earlier viewing is estimated."))
        assertTrue(ViewingStatsMath.words(t.thisYear.ms, true).startsWith("About"))
    }

    @Test fun withAFullLogDatedTotalsAreExact() {
        val since = LocalDate.of(2025, 12, 1)
        val log = listOf(
            ViewingLogEntry(day(LocalDate.of(2026, 1, 3)), "movie", "tt2", h / 2),
            ViewingLogEntry(day(LocalDate.of(2026, 12, 2)), "series", "tt3", 3 * h),
            ViewingLogEntry(day(LocalDate.of(2026, 12, 9)), "movie", "tt1", 2 * h),
            ViewingLogEntry(day(LocalDate.of(2025, 12, 20)), "series", "tt3", h),
        )
        val t = ViewingStatsMath.totals(library, log, day(since), today, zone)
        assertFalse(t.thisYear.estimated); assertFalse(t.thisMonth.estimated)
        assertEquals(5 * h + h / 2, t.thisYear.ms)
        assertEquals(5 * h, t.thisMonth.ms)
        val r = t.review
        assertEquals(12 to 5 * h, r.busiestMonth)
        assertEquals(LocalDate.of(2026, 12, 2) to 3 * h, r.longestDay)
        assertEquals("Show C", r.topSeries!!.name)
        assertEquals(LocalDate.of(2026, 1, 3), r.firstTitle!!.first)
        assertEquals("Film B", r.firstTitle!!.second.name)
        assertFalse(r.partial)
        assertTrue(note(t).startsWith("Dates are counted on this device since 1 Dec 2025."))
    }

    @Test fun aYearTheLogDidNotCoverHidesItsFirstTitleAndEmptyPartsHide() {
        val log = listOf(ViewingLogEntry(day(today), "movie", "tt1", h))
        val t = ViewingStatsMath.totals(library, log, day(LocalDate.of(2026, 11, 1)), today, zone)
        assertNull(t.review.firstTitle)
        assertNull(t.review.topSeries)
        assertTrue(t.review.partial)
        val empty = ViewingStatsMath.totals(library, emptyList(), day(today), today, zone).review
        assertTrue(empty.empty)
    }

    @Test fun topGenresAreWeightedByTimeWatched() {
        val top = ViewingStatsMath.totals(library, emptyList(), day(today), today, zone).topTitles
        val genres = ViewingStatsMath.genres(top, mapOf("tt3" to listOf("Drama", "Crime"), "tt1" to listOf("Comedy", "Drama"),
            "tt2" to emptyList()))
        assertEquals(listOf("Drama", "Crime", "Comedy"), genres.map { it.name })
        assertEquals(12 * h, genres[0].ms)
        assertEquals(1f, genres[0].share)
        assertTrue(ViewingStatsMath.genres(top, emptyMap()).isEmpty())
        val many = ViewingStatsMath.genres(top, mapOf("tt3" to listOf("a", "b", "c", "d", "e", "f", "g")))
        assertEquals(5, many.size)
    }

    @Test fun timeInWords() {
        assertEquals("Under a minute", ViewingStatsMath.words(30_000))
        assertEquals("None yet", ViewingStatsMath.words(0, estimated = true))
        assertEquals("45 min", ViewingStatsMath.words(45 * 60_000L))
        assertEquals("2 h", ViewingStatsMath.words(2 * h))
        assertEquals("12 h 5 min", ViewingStatsMath.words(12 * h + 5 * 60_000L))
        assertEquals("About 12 h", ViewingStatsMath.words(12 * h + 5 * 60_000L, estimated = true))
    }
}
