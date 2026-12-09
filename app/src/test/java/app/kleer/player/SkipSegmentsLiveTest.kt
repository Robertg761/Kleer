package app.kleer.player

import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Asks the real databases about a handful of well-known episodes and prints what Kleer would offer. Network only, so
 * it runs only when asked: `-Dkleer.liveSkips=true` (the build passes it through like kleer.shots).
 */
class SkipSegmentsLiveTest {
    @Test fun lookUpWellKnownEpisodes() {
        assumeTrue(System.getProperty("kleer.liveSkips") == "true")
        val episodes = listOf(Triple("tt0903747", 1, 5) to 2_890_000L, Triple("tt7660850", 2, 3) to 3_577_000L,
            Triple("tt1586680", 3, 2) to null, Triple("tt0386676", 2, 1) to 1_300_000L, Triple("tt2560140", 1, 1) to 1_440_000L)
        for ((id, duration) in episodes) {
            val (imdb, season, episode) = id
            val started = System.nanoTime()
            val result = runBlocking { SkipSegmentRepository.lookup(SkipLookup(imdb, season, episode), duration) }
            println("LIVE $imdb S${season}E$episode (${(System.nanoTime() - started) / 1_000_000} ms): $result")
        }
        // Anime through Kitsu's mapping to MyAnimeList and AniSkip: Cowboy Bebop episode 1.
        val anime = runBlocking { SkipSegmentRepository.lookup(SkipLookup(null, 1, 1, kitsuId = "1"), 1_491_000L) }
        println("LIVE kitsu:1 E1: ${anime.segments} credits ${anime.creditsStartMs}")
    }
}
