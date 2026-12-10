package app.kleer.features

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewingLogTest {
    private val dir: File = Files.createTempDirectory("viewing-log").toFile()
    @After fun clean() { dir.deleteRecursively() }

    @Test fun linesAreCoalescedPerTitlePerDay() {
        val log = ViewingLog(dir)
        log.add("p1", 100, "movie", "tt1", 30_000)
        log.add("p1", 100, "movie", "tt1", 30_000)
        log.add("p1", 101, "movie", "tt1", 10_000)
        log.add("p1", 100, "series", "tt2", 5_000)
        val lines = log.entries("p1").sortedWith(compareBy({ it.day }, { it.id }))
        assertEquals(listOf(ViewingLogEntry(100, "movie", "tt1", 60_000), ViewingLogEntry(100, "series", "tt2", 5_000),
            ViewingLogEntry(101, "movie", "tt1", 10_000)), lines)
    }

    @Test fun eachProfileHasItsOwnLogAndItSurvivesARestart() {
        val log = ViewingLog(dir)
        log.add("p1", 100, "movie", "tt1", 60_000)
        log.add("guest", 100, "series", "tt2", 1_000)
        log.flush()
        val again = ViewingLog(dir)
        assertEquals(listOf(ViewingLogEntry(100, "movie", "tt1", 60_000)), again.entries("p1"))
        assertEquals(listOf(ViewingLogEntry(100, "series", "tt2", 1_000)), again.entries("guest"))
        assertTrue(again.entries("p2").isEmpty())
        // No profile id in a file name.
        assertFalse(dir.list()!!.any { "p1" in it || "guest" in it })
    }

    @Test fun nothingIsWrittenUntilFlushAndUnchangedProfilesAreNotRewritten() {
        val log = ViewingLog(dir)
        log.add("p1", 100, "movie", "tt1", 60_000)
        assertTrue(ViewingLog(dir).entries("p1").isEmpty())
        log.flush()
        val file = dir.listFiles { f -> f.name.endsWith(".tsv") }!!.single()
        file.setLastModified(1_000)
        log.flush()
        assertEquals(1_000, file.lastModified())
    }

    @Test fun oldDaysAndTooManyLinesAreDropped() {
        val log = ViewingLog(dir, keepDays = 10, maxEntries = 5)
        log.add("p1", 1, "movie", "old", 1_000)
        log.add("p1", 20, "movie", "new", 1_000)
        assertEquals(listOf("new"), log.entries("p1").map { it.id })
        for (day in 21..30) log.add("p1", day, "movie", "t$day", 1_000)
        val days = log.entries("p1").map { it.day }.sorted()
        assertEquals(listOf(26, 27, 28, 29, 30), days)
    }

    @Test fun badIdsAndNothingWatchedAreIgnored() {
        val log = ViewingLog(dir)
        log.add("p1", 1, "movie", "a\tb", 1_000)
        log.add("p1", 1, "movie", "", 1_000)
        log.add("p1", 1, "movie", "tt1", 0)
        assertTrue(log.entries("p1").isEmpty())
    }

    @Test fun staleAndForgottenProfilesAreDeleted() {
        val log = ViewingLog(dir, orphanDays = 30, maxProfiles = 2)
        listOf("a", "b", "c", "d").forEach { log.add(it, 1, "movie", "tt1", 1_000) }
        log.flush()
        val day = 86_400_000L
        val now = 100 * day
        val files = dir.listFiles { f -> f.name.endsWith(".tsv") }!!.toList()
        // "a" untouched for 60 days, the others recent but one too many.
        files.forEachIndexed { i, f -> f.setLastModified(now - (i + 1) * 1_000L) }
        val fresh = ViewingLog(dir, orphanDays = 30, maxProfiles = 2)
        val all = listOf("a", "b", "c", "d").associateWith { fresh.entries(it).isNotEmpty() }
        assertTrue(all.values.all { it })
        files.first().setLastModified(now - 60 * day)
        fresh.prune(now, current = "d")
        assertEquals(2, dir.listFiles { f -> f.name.endsWith(".tsv") }!!.size)
        // The current profile is always kept.
        assertTrue(ViewingLog(dir).entries("d").isNotEmpty())
        fresh.forget("d")
        assertTrue(ViewingLog(dir).entries("d").isEmpty())
    }

    @Test fun sinceIsTheFirstDayAsked() {
        assertEquals(100, ViewingLog(dir).since(100))
        assertEquals(100, ViewingLog(dir).since(200))
    }
}
