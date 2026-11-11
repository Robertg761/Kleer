package app.kleer.browse

import app.kleer.core.*
import java.time.Instant
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Test

class EpisodeNavigationTest {
    private fun v(id: String, s: Int?, e: Int?, date: String? = null) = VideoInfo(id, "A story", s, e, date)
    private fun media(vararg videos: VideoInfo) = MediaItem("show", "series", "Show", videos = videos.toList(), payload = buildJsonObject {})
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
}
