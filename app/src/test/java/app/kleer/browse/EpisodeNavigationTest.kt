package app.kleer.browse

import app.kleer.core.*
import java.time.Instant
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Test

class EpisodeNavigationTest {
    private fun v(id: String, s: Int?, e: Int?, date: String? = null) = VideoInfo(id, "A story", s, e, date)
    private fun media(vararg videos: VideoInfo) = MediaItem("show", "series", "Show", videos = videos.toList(), payload = buildJsonObject {})

    @Test fun repeatedEpisodeIdsProduceOneFocusableRowPerVideo() {
        val first = v("show:1:1", 1, 1)
        val second = v("show:1:2", 1, 2)
        val show = media(first, second, first)
        for (season in listOf(null, 1)) {
            val rows = detailRows(show, season)
            assertEquals(listOf(first, second), rows.filterIsInstance<DetailRow.Episode>().map { it.video })
            assertEquals(rows.size, rows.distinctBy { it.key }.size)
        }
    }

    @Test fun unwatchedEpisodeFilterRespectsSeasonAndKeepsTheShowAllHeader() {
        val show = media(v("a", 1, 1).copy(watched = true), v("b", 1, 2), v("c", 2, 1).copy(watched = true))
        val one = detailRows(show, 1, hideWatched = true)
        assertEquals(listOf("b"), one.filterIsInstance<DetailRow.Episode>().map { it.video.id })
        val two = detailRows(show, 2, hideWatched = true)
        assertTrue(DetailRow.EpisodesHeader in two)
        assertTrue(two.none { it is DetailRow.Episode })
        assertEquals(3, detailRows(show, null).count { it is DetailRow.Episode })
    }

    @Test fun labelsIncludeSeasonAndEpisodeWithoutGuessingMissingNumbers() {
        assertEquals("S2 · E3 · A story", episodeLabel(v("a", 2, 3)))
        assertEquals("A story", episodeLabel(v("b", null, null)))
    }
    @Test fun episodeOrderUsesNumbersAndCrossesRegularSeasons() {
        val next = v("b", 2, 1)
        assertEquals(next, nextEpisode(media(next, v("a", 1, 10)), "a"))
    }
    @Test fun futureEpisodesAndUnknownCurrentIdentityDoNotOfferNext() {
        val m = media(v("a", 1, 1), v("b", 1, 2, "2030-01-01T00:00:00Z"))
        assertNull(nextEpisode(m, "a", Instant.parse("2026-10-10T00:00:00Z")))
        assertNull(nextEpisode(m, "missing"))
    }
    @Test fun specialsDoNotJumpToRegularSeasonsAndFinalEpisodeStops() {
        val m = media(v("special", 0, 1), v("a", 1, 1))
        assertNull(nextEpisode(m, "special")); assertNull(nextEpisode(m, "a"))
    }

    @Test fun previousEpisodeCrossesSeasonsAndStopsAtTheFirst() {
        val media = media(v("s2e1", 2, 1), v("s1e2", 1, 2), v("s1e1", 1, 1), v("sp", 0, 1))
        assertEquals("s1e2", previousEpisode(media, "s2e1")?.id)
        assertEquals("s1e1", previousEpisode(media, "s1e2")?.id)
        assertNull(previousEpisode(media, "s1e1"))
        assertNull(previousEpisode(media, "sp"))
        assertNull(previousEpisode(MediaItem("film", "movie", "Film", payload = buildJsonObject {}), "film"))
    }

    @Test fun seasonEpisodesListThePlayingSeasonInOrder() {
        val now = java.time.Instant.parse("2026-01-01T00:00:00Z")
        val media = media(v("s1e3", 1, 3, "2027-01-01T00:00:00Z"), v("s1e1", 1, 1).copy(watched = true), v("s2e1", 2, 1), v("s1e2", 1, 2))
        val rows = seasonEpisodes(media, "s1e2", now)
        assertEquals(listOf("s1e1", "s1e2", "s1e3"), rows.map { it.id })
        assertEquals(listOf(false, true, false), rows.map { it.current })
        assertEquals(listOf(true, false, false), rows.map { it.watched })
        assertEquals(listOf(false, false, true), rows.map { it.upcoming })
        assertTrue(rows[0].label.startsWith("E1"))
        assertTrue(seasonEpisodes(media, "s2e1", now).isEmpty())
        assertTrue(seasonEpisodes(media, "unknown", now).isEmpty())
    }

    @Test fun playerSeasonsListEverySeasonInTitlePageOrderWithTheirEpisodes() {
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val media = media(v("sp", 0, 1), v("s2e2", 2, 2, "2027-03-02T00:00:00Z"), v("s1e2", 1, 2), v("s2e1", 2, 1, "2025-03-02"),
            v("s1e1", 1, 1).copy(watched = true, thumbnail = "still", overview = " A start. "))
        val seasons = playerSeasons(media, "s2e1", now, java.util.Locale.US)
        assertEquals(listOf("Season 1", "Season 2", "Specials"), seasons.map { it.label })
        assertEquals(listOf(false, true, false), seasons.map { it.current })
        assertEquals(listOf("s1e1", "s1e2"), seasons[0].episodes.map { it.id })
        val first = seasons[0].episodes[0]
        assertTrue(first.watched); assertEquals("still", first.thumbnail); assertEquals("A start.", first.overview)
        assertEquals("1. A story", first.heading())
        val (playing, upcoming) = seasons[1].episodes
        assertTrue(playing.current); assertEquals("Mar 2, 2025", playing.airDate)
        assertTrue(upcoming.upcoming); assertEquals("Premieres Mar 2, 2027", upcoming.airDate)
    }

    @Test fun playerSeasonsAreOnlyOfferedWhenThereIsAnotherEpisodeToSwitchTo() {
        assertTrue(playerSeasons(media(v("only", 1, 1)), "only").isEmpty())
        assertTrue(playerSeasons(media(v("a", 1, 1), v("b", 1, 2)), "unknown").isEmpty())
        assertTrue(playerSeasons(MediaItem("film", "movie", "Film", payload = buildJsonObject {}), "film").isEmpty())
        // A series without season numbers is one unnamed list; an episode with no title of its own is "Episode 2".
        val plain = playerSeasons(media(VideoInfo("a", "Pilot", null, 1, null), VideoInfo("b", "", null, 2, null)), "a")
        assertEquals(listOf("Episodes"), plain.map { it.label })
        assertEquals(listOf("1. Pilot", "Episode 2"), plain.single().episodes.map { it.heading() })
        assertEquals("A special", PlayerEpisode("x", "A special", false, false, false, title = "A special").heading())
    }
}
