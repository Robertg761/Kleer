package app.kleer.core

import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

/** Feature 10: the core's `trailerStreams` (Cinemeta's trailers, as the core re-serializes them) projected as YouTube ids. */
class MediaItemTrailersTest {
    @Test fun trailerStreamsBecomeWellFormedYouTubeIds() {
        val item = MediaItem("tt0073195", "movie", "Jaws", payload = buildJsonObject {
            put("trailerStreams", buildJsonArray {
                addJsonObject { put("ytId", "U1fu_sA7XhE"); put("title", "Trailer") }
                addJsonObject { put("ytId", "U1fu_sA7XhE"); put("title", "Trailer") }          // repeated
                addJsonObject { put("ytId", "bad id"); put("title", "Trailer") }               // not an id
                addJsonObject { put("url", "https://example.test/x.mp4") }                       // not YouTube
                addJsonObject { put("ytId", "dQw4w9WgXcQ") }
            })
        })
        assertEquals(listOf(TrailerInfo("U1fu_sA7XhE", "Trailer"), TrailerInfo("dQw4w9WgXcQ", null)), item.trailers)
    }

    @Test fun noTrailersIsEmpty() {
        assertEquals(emptyList<TrailerInfo>(), MediaItem("x", "movie", "X", payload = buildJsonObject { }).trailers)
        assertEquals(emptyList<TrailerInfo>(), MediaItem("x", "movie", "X", payload = buildJsonObject {
            put("trailerStreams", buildJsonArray { add("nope") }) }).trailers)
    }
}
