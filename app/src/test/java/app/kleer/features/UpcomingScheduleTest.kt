package app.kleer.features

import app.kleer.core.LibraryEntry
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

/** The pure rules of Upcoming episodes: who is followed, the schedule, the refresh budget, what is new. */
class UpcomingScheduleTest {
    private val zone: ZoneId = ZoneId.of("Europe/London")
    private val now = ZonedDateTime.of(2026, 12, 10, 12, 0, 0, 0, zone).toInstant().toEpochMilli()
    private val day = UpcomingSchedule.DAY_MS

    private fun entry(id: String, inLibrary: Boolean = false, videoId: String? = null, watched: Boolean = false,
        modifiedAt: Long = now - day, type: String = "series") =
        LibraryEntry(id, type, "N $id", null, inLibrary, watched, videoId, 0, 0, modifiedAt)

    /** Metadata like Cinemeta's: dates as midnight New York (05:00Z), as the recorded answer has them. */
    private fun meta(id: String, vararg episodes: Triple<Int, Int, String?>, status: String = "Continuing"): JsonObject = buildJsonObject {
        put("id", id); put("type", "series"); put("name", "Show $id"); put("poster", "https://p/$id.jpg"); put("status", status)
        put("videos", buildJsonArray {
            episodes.forEach { (s, e, date) -> add(buildJsonObject {
                put("id", "$id:$s:$e"); put("name", "Ep $s.$e"); put("season", s); put("number", e); put("episode", e)
                date?.let { put("released", it + "T05:00:00.000Z") }
            }) }
        })
    }

    @Test fun followedIsTheLibraryAndRecentWatchingBoundedNewestFirst() {
        val library = listOf(
            entry("tt0000001", inLibrary = true, modifiedAt = now - 800 * day),        // saved long ago: followed
            entry("tt0000002", videoId = "tt0000002:1:3", modifiedAt = now - 10 * day), // watching: followed
            entry("tt0000003", videoId = "tt0000003:1:3", modifiedAt = now - 400 * day), // over a year: not
            entry("tt0000004", modifiedAt = now - day),                                 // only seen in history, never watched: not
            entry("tt0000005", watched = true, modifiedAt = now - 2 * day),             // finished recently: followed
            entry("tt0000006", inLibrary = true, type = "movie"),                       // a film: not
            entry("kitsu:1", inLibrary = true))                                         // no IMDb id: not
        assertEquals(listOf("tt0000005", "tt0000002", "tt0000001"), UpcomingSchedule.followed(library, now).map { it.id })
        val many = (1..60).map { entry("tt10000%02d".format(it), inLibrary = true, modifiedAt = now - it * 1000L) }
        val followed = UpcomingSchedule.followed(many, now)
        assertEquals(40, followed.size); assertEquals("tt1000001", followed.first().id)
    }

    @Test fun theScheduleKeepsRecentAndNextEpisodesAndLeavesOutSpecialsAndUndated() {
        val s = UpcomingSchedule.build(meta("tt0000001", Triple(0, 1, "2026-12-08"), Triple(1, 1, "2026-10-01"), Triple(1, 2, "2026-12-03"),
            Triple(1, 3, "2026-12-09"), Triple(1, 4, "2026-12-16"), Triple(1, 5, "2026-12-23"), Triple(1, 6, null),
            Triple(2, 1, "2027-03-01")), now, zone)!!
        // Specials and undated episodes out; Oct is older than 14 days; Mar 2027 is past 30 days but is not the next one.
        assertEquals(listOf("S1 E2", "S1 E3", "S1 E4", "S1 E5"), s.episodes.map { it.label })
        assertFalse(s.ended)
        // Only far-off episodes left: the next unaired one is still kept.
        val far = UpcomingSchedule.build(meta("tt0000002", Triple(1, 1, "2025-01-01"), Triple(2, 1, "2027-05-01"), Triple(2, 2, "2027-05-08")), now, zone)!!
        assertEquals(listOf("S2 E1"), far.episodes.map { it.label })
    }

    @Test fun theRecordedCinemetaAnswerReadsAndIsEnded() {
        val text = javaClass.classLoader!!.getResource("upcoming/cinemeta-series-ended.json")!!.readText()
        val meta = (Json.parseToJsonElement(text) as JsonObject)["meta"] as JsonObject
        val at = ZonedDateTime.of(2013, 9, 20, 12, 0, 0, 0, zone).toInstant().toEpochMilli()
        val s = UpcomingSchedule.build(meta, at, zone)!!
        assertTrue(s.ended); assertEquals("Breaking Bad", s.name)
        assertEquals(listOf("S5 E14", "S5 E15", "S5 E16"), s.episodes.map { it.label })   // the special is left out
        assertEquals(LocalDate.of(2013, 9, 16), s.episodes.first().day(zone))
    }

    @Test fun datesAroundMidnightStayOnTheirDayAndRealTimesFollowTheDevice() {
        val la = ZoneId.of("America/Los_Angeles"); val tokyo = ZoneId.of("Asia/Tokyo")
        // A bare air date (midnight New York, or midnight UTC, or a plain date) is that day everywhere.
        listOf("2026-12-10T05:00:00.000Z", "2026-07-10T04:00:00.000Z".replace("07", "12").replace("04", "05"),
            "2026-12-10T00:00:00.000Z", "2026-12-10").forEach { text ->
            assertEquals(text, LocalDate.of(2026, 12, 10), UpcomingSchedule.day(text, la))
            assertEquals(text, LocalDate.of(2026, 12, 10), UpcomingSchedule.day(text, tokyo))
        }
        assertEquals(LocalDate.of(2026, 7, 10), UpcomingSchedule.day("2026-07-10T04:00:00.000Z", la))   // summer time in New York
        // A real moment: 02:00 UTC is the evening before in Los Angeles, the same day in Tokyo.
        assertEquals(LocalDate.of(2026, 12, 9), UpcomingSchedule.day("2026-12-10T02:00:00.000Z", la))
        assertEquals(LocalDate.of(2026, 12, 10), UpcomingSchedule.day("2026-12-10T02:00:00.000Z", tokyo))
        assertNull(UpcomingSchedule.day("soon", la))
    }

    @Test fun theRefreshBudgetTakesTenDueSeriesAndRespectsStaleness() {
        val followed = (1..25).map { entry("tt20000%02d".format(it), inLibrary = true, modifiedAt = now - it * 1000L) }
        val fresh = SeriesSchedule("x", "x", null, now - 2 * 60 * 60 * 1000L, false, emptyList())
        val cache = ScheduleCache(mapOf(
            followed[0].id to fresh.copy(id = followed[0].id),                                     // checked 2 h ago: not due
            followed[1].id to fresh.copy(id = followed[1].id, checkedAt = now - 13 * 60 * 60 * 1000L), // 13 h: due
            followed[2].id to fresh.copy(id = followed[2].id, ended = true, checkedAt = now - 3 * day), // ended, 3 days: not due
            followed[3].id to fresh.copy(id = followed[3].id, ended = true, checkedAt = now - 8 * day), // ended, 8 days: due
            followed[4].id to fresh.copy(id = followed[4].id, checkedAt = now + day)))                 // clock went back: due
        val due = UpcomingSchedule.due(followed, cache, now)
        assertEquals(UpcomingSchedule.PER_RUN, due.size)
        assertEquals(listOf(followed[1], followed[3], followed[4]) + followed.subList(5, 12), due)
        // The next run (all of those checked) moves on to the rest.
        val after = ScheduleCache(cache.series + due.associate { it.id to fresh.copy(id = it.id, checkedAt = now) })
        assertEquals(followed.subList(12, 22), UpcomingSchedule.due(followed, after, now))
    }

    @Test fun newMeansReleasedInTheLastFourteenDaysAndNotWatched() {
        val s = UpcomingSchedule.build(meta("tt0000001", Triple(1, 1, "2026-11-01"), Triple(1, 2, "2026-12-01"), Triple(1, 3, "2026-12-09"),
            Triple(1, 4, "2026-12-16")), now, zone)!!
        // On S1 E3, parked at its start: E3 is new (aired yesterday).
        val onE3 = entry("tt0000001", videoId = "tt0000001:1:3")
        val n = UpcomingSchedule.newEpisode(s, onE3, now, zone)!!
        assertEquals("S1 E3", n.episode.label)
        assertEquals("Yesterday", UpcomingSchedule.ago(n.day, LocalDate.of(2026, 12, 10)))
        // Finished E3 (the core moved on to E4): nothing new.
        assertNull(UpcomingSchedule.newEpisode(s, entry("tt0000001", videoId = "tt0000001:1:4"), now, zone))
        // Still on E2 (aired 9 days ago): the newest unwatched released one, E3, is shown.
        assertEquals("S1 E3", UpcomingSchedule.newEpisode(s, entry("tt0000001", videoId = "tt0000001:1:2"), now, zone)!!.episode.label)
        // Fifteen days later E3 is no longer new; E4 (aired since) is.
        assertEquals("S1 E4", UpcomingSchedule.newEpisode(s, onE3, now + 15 * day, zone)!!.episode.label)
        assertNull(UpcomingSchedule.newEpisode(s, entry("tt0000001", videoId = "tt0000001:1:5"), now + 15 * day, zone))
        // Marked watched with no current episode: episodes aired before the mark are watched, later ones are new.
        assertNull(UpcomingSchedule.newEpisode(s, entry("tt0000001", watched = true, modifiedAt = now), now, zone))
        assertEquals("S1 E3", UpcomingSchedule.newEpisode(s, entry("tt0000001", watched = true, modifiedAt = now - 5 * day), now, zone)!!.episode.label)
        // Saved but never played: new.
        assertNotNull(UpcomingSchedule.newEpisode(s, entry("tt0000001", inLibrary = true), now, zone))
        assertEquals("3 days ago", UpcomingSchedule.ago(LocalDate.of(2026, 12, 7), LocalDate.of(2026, 12, 10)))
        assertEquals("Today", UpcomingSchedule.ago(LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 10)))
    }

    @Test fun theCalendarListsTheNextThirtyDaysAndTheLastWeekByDay() {
        val a = UpcomingSchedule.build(meta("tt0000001", Triple(1, 1, "2026-12-01"), Triple(1, 2, "2026-12-05"), Triple(1, 3, "2026-12-11"),
            Triple(1, 4, "2027-01-20")), now, zone)!!
        val b = UpcomingSchedule.build(meta("tt0000002", Triple(3, 1, "2026-12-11")), now, zone)!!
        val cache = ScheduleCache(mapOf("tt0000001" to a, "tt0000002" to b, "tt0000009" to b.copy(id = "tt0000009")))
        val library = listOf(entry("tt0000001", inLibrary = true), entry("tt0000002", videoId = "tt0000002:2:9"))   // tt0000009 no longer followed
        val c = UpcomingSchedule.calendar(cache, library, now, zone)
        assertEquals(listOf("tt0000001 S1 E2", "tt0000001 S1 E3", "tt0000002 S3 E1"), c.map { it.seriesId + " " + it.episode.label })
        val today = LocalDate.of(2026, 12, 10)
        assertEquals("Tomorrow", UpcomingSchedule.heading(LocalDate.of(2026, 12, 11), today, Locale.UK))
        assertEquals("Today", UpcomingSchedule.heading(today, today, Locale.UK))
        assertEquals("Sat 12 Dec", UpcomingSchedule.heading(LocalDate.of(2026, 12, 12), today, Locale.UK))
    }

    @Test fun theCacheRoundTripsAndTheQueryAnswersForTheCurrentProfile() {
        val s = UpcomingSchedule.build(meta("tt0000001", Triple(1, 1, "2026-12-08"), Triple(1, 2, "2026-12-20")), now, zone)!!
        val cache = ScheduleCache(mapOf("tt0000001" to s))
        assertEquals(cache, ScheduleCache.decode(cache.encode()))
        assertNull(ScheduleCache.decode("not json"))
        var library = listOf(entry("tt0000001", watched = true, videoId = "tt0000001:1:1"))
        UpcomingEpisodes.state.value = UpcomingEpisodes.Snapshot("p1", cache, { library }, { now }, { zone })
        try {
            assertTrue(UpcomingEpisodes.hasUnwatchedRelease("tt0000001"))
            assertEquals(LocalDate.of(2026, 12, 8).atStartOfDay(zone).toInstant().toEpochMilli(), UpcomingEpisodes.latestReleased("tt0000001"))
            library = listOf(entry("tt0000001", watched = true, videoId = "tt0000001:1:2"))
            assertFalse(UpcomingEpisodes.hasUnwatchedRelease("tt0000001"))
            assertFalse(UpcomingEpisodes.hasUnwatchedRelease("tt404")); assertNull(UpcomingEpisodes.latestReleased("tt404"))
        } finally { UpcomingEpisodes.state.value = null }
        assertFalse(UpcomingEpisodes.hasUnwatchedRelease("tt0000001"))
    }
}
