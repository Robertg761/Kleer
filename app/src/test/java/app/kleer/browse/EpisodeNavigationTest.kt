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
}
