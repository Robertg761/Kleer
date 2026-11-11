package app.kleer.browse

import app.kleer.core.LibraryEntry
import app.kleer.home.StoredWatchNext
import app.kleer.home.WatchNext
import org.junit.Assert.*
import org.junit.Test

class WatchNextTest {
    private fun entry(id: String, type: String = "movie", position: Long = 60_000, duration: Long = 600_000, at: Long = 1, video: String? = null,
        poster: String? = "https://art.test/$id.jpg") = LibraryEntry(id, type, "Title $id", poster, true, false, video, position, duration, at, at)

    @Test fun rowsAreTitlesInProgressWithAKnownLengthNewestFirst() {
        val rows = WatchNext.rows(listOf(entry("old", at = 10), entry("new", at = 30), entry("done", position = 600_000),
            entry("unstarted", position = 0), entry("unknown-length", duration = 0), entry("kleer-import:x", type = "other"),
            entry("show", type = "series", at = 20, video = "tt9:2:7", poster = "http://plain.test/p.jpg")))
        assertEquals(listOf("movie:new", "series:show", "movie:old"), rows.map { it.key })
        assertEquals(2, rows[1].season); assertEquals(7, rows[1].episode); assertNull(rows[1].poster)
        assertNull(rows[0].season); assertEquals("https://art.test/new.jpg", rows[0].poster)
        assertEquals(8, WatchNext.rows((1..20).map { entry("m$it", at = it.toLong()) }).size)
    }

    @Test fun aSeriesWaitingOnItsNextEpisodeIsANextCardAndOneInProgressIsNot() {
        val rows = WatchNext.rows(listOf(entry("waiting", type = "series", position = 1, at = 3, video = "tt1:1:4"),
            entry("midway", type = "series", position = 60_000, at = 2, video = "tt2:1:4"), entry("film", position = 1, at = 1)))
        assertEquals(listOf(true, false, false), rows.map { it.nextEpisode })
    }

    @Test fun planInsertsUpdatesAndRemovesOnlyWhatChanged() {
        val wanted = WatchNext.rows(listOf(entry("same", at = 5), entry("moved", position = 120_000, at = 9), entry("fresh", at = 3)))
        val stored = listOf(StoredWatchNext(1, "movie:same", 60_000, 5, true), StoredWatchNext(2, "movie:moved", 60_000, 4, true),
            StoredWatchNext(3, "movie:finished", 60_000, 2, true), StoredWatchNext(4, "movie:same", 60_000, 5, true))
        val plan = WatchNext.plan(stored, wanted)
        assertEquals(listOf("movie:fresh"), plan.inserts.map { it.key })
        assertEquals(listOf(2L to "movie:moved"), plan.updates.map { it.first to it.second.key })
        assertEquals(setOf(3L, 4L), plan.deletes.toSet())
    }

    @Test fun aCardTheViewerRemovedStaysAwayUntilTheyWatchMore() {
        val dismissed = listOf(StoredWatchNext(7, "movie:a", 60_000, 5, false))
        val untouched = WatchNext.plan(dismissed, WatchNext.rows(listOf(entry("a", at = 5))))
        assertTrue(untouched.inserts.isEmpty() && untouched.updates.isEmpty() && untouched.deletes.isEmpty())
        val watchedMore = WatchNext.plan(dismissed, WatchNext.rows(listOf(entry("a", position = 90_000, at = 8))))
        assertEquals(listOf(7L), watchedMore.deletes); assertEquals(listOf("movie:a"), watchedMore.inserts.map { it.key })
    }
}
