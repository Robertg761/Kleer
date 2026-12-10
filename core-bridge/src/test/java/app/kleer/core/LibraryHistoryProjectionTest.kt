package app.kleer.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The library is projected again on every progress push: its viewing history is copied, never decoded there. */
class LibraryHistoryProjectionTest {
    private fun library(count: Int) = Json.parseToJsonElement(buildString {
        append("""{"library":{"items":{""")
        (0 until count).joinTo(this, ",") { i ->
            """"tt$i":{"_id":"tt$i","type":"series","name":"S$i","removed":false,"_mtime":"2026-11-0${1 + i % 9}T10:00:00Z",
              "state":{"timeOffset":1000,"duration":5000,"timesWatched":3,"lastWatched":"2026-11-12T05:00:00Z",
                "overallTimeWatched":7200000,"timeWatched":3000000,"watched":"tt$i:1:4:4:eJzjBgAADAAM"}}"""
        }
        append("}}}")
    }).jsonObject

    @Test fun projectingALibraryInflatesNoBitfieldAndParsesNoHistoryDate() {
        val before = WatchedVideos.inflations
        val snapshot = CoreProjection.project(library(50))
        assertEquals("no Watched-marks field may be inflated per projection", before, WatchedVideos.inflations)
        val item = snapshot.library.first { it.id == "tt3" }
        // Raw copies: the date stays the core's text, the bitfield the core's string.
        assertEquals("2026-11-12T05:00:00Z", item.lastWatched)
        assertEquals("tt3:1:4:4:eJzjBgAADAAM", item.watchedField)
        assertEquals(7_200_000L, item.overallWatchedMs)
        assertEquals(3_000_000L, item.timeWatchedMs)
        assertEquals(3, item.timesWatched)
        // Counted only when asked (the stats page, off the main thread): bits 1,1,0,1.
        assertEquals(3, watchedVideoCount(item.watchedField))
        assertEquals(0, watchedVideoCount(null))
        assertNull(CoreProjection.project(Json.parseToJsonElement("""{"library":{"items":{"x":{"_id":"x","type":"movie","name":"x",
            "removed":false,"state":{}}}}}""").jsonObject).library.single().lastWatched)
    }
}
