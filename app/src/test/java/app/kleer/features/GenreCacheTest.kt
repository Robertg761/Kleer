package app.kleer.features

import app.kleer.features.GenreCache.GenreAnswer
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GenreCacheTest {
    private val dir: File = Files.createTempDirectory("genres").toFile()
    @After fun clean() { dir.deleteRecursively() }

    @Test fun cinemetasAnswerIsRead() {
        val body = javaClass.getResource("/viewingstats/cinemeta-movie.json")!!.readText()
        assertEquals(listOf("Drama"), (GenreCache.parse(body) as GenreAnswer.Found).genres)
        assertEquals(GenreAnswer.Unknown, GenreCache.parse("{\"meta\":null}"))
        assertEquals(GenreAnswer.Unknown, GenreCache.parse("<html>"))
        assertEquals(listOf("Comedy"), (GenreCache.parse("{\"meta\":{\"genre\":[\"Comedy\"]}}") as GenreAnswer.Found).genres)
    }

    @Test fun mostWatchedFirstAFewPerVisitAndRemembered() = runBlocking {
        val asked = mutableListOf<String>()
        val file = File(dir, "genres.tsv")
        val cache = GenreCache(file, { _, id -> asked += id; GenreAnswer.Found(listOf("G-$id")) }, perVisit = 2)
        val titles = listOf("movie" to "tt1", "series" to "tt2", "movie" to "tt3", "movie" to "kitsu:1")
        val settled = mutableListOf<Int>()
        cache.resolve(titles) { settled += it.size }
        assertEquals(listOf("tt1", "tt2"), asked)
        assertEquals(listOf(1, 2), settled)
        // The next visit goes on where this one stopped; ids Cinemeta cannot know are never asked.
        val again = GenreCache(file, { _, id -> asked += id; GenreAnswer.Found(listOf("G-$id")) }, perVisit = 2)
        assertEquals(setOf("tt1", "tt2"), again.known().keys)
        again.resolve(titles) { }
        assertEquals(listOf("tt1", "tt2", "tt3"), asked)
        assertEquals(listOf("G-tt3"), again.known()["tt3"])
    }

    @Test fun aFailedLookupIsTriedAgainAnUnknownTitleIsNot() = runBlocking {
        var answer: GenreAnswer = GenreAnswer.Failed
        var calls = 0
        val cache = GenreCache(File(dir, "g.tsv"), { _, _ -> calls++; answer })
        cache.resolve(listOf("movie" to "tt1")) { }
        assertTrue(cache.known().isEmpty())
        answer = GenreAnswer.Unknown
        cache.resolve(listOf("movie" to "tt1")) { }
        assertEquals(emptyList<String>(), cache.known()["tt1"])
        cache.resolve(listOf("movie" to "tt1")) { }
        assertEquals(2, calls)
    }

    @Test fun lookupsStopWhenPlaybackStartsOrThePageCloses() = runBlocking {
        val asked = mutableListOf<String>()
        var idle = true
        val cache = GenreCache(null, { _, id -> asked += id; if (id == "tt2") idle = false; GenreAnswer.Found(listOf("Drama")) })
        cache.resolve(listOf("movie" to "tt1", "movie" to "tt2", "movie" to "tt3"), { idle }) { }
        // tt2's answer arrived as a film started: tt3 is not looked up.
        assertEquals(listOf("tt1", "tt2"), asked)
        // A closed page: the coroutine is cancelled between lookups.
        val job = launch {
            cache.resolve(listOf("movie" to "tt4", "movie" to "tt5"), { true }) { }
        }
        job.cancel(); job.join()
        assertTrue(asked.size <= 3)
    }
}
