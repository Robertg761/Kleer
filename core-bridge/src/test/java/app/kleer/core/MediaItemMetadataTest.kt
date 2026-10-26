package app.kleer.core

import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaItemMetadataTest {
    private fun link(name: String, category: String) = buildJsonObject {
        put("name", name); put("category", category); put("url", "stremio:///x")
    }

    @Test fun coreSerializedLinksProvideGenresCastDirectorsAndRating() {
        val item = MediaItem("tt1", "movie", "Film", payload = buildJsonObject {
            put("links", buildJsonArray {
                add(link("8.8", "imdb")); add(link("Sci-Fi", "Genres")); add(link("Thriller", "Genres"))
                add(link("Leonardo DiCaprio", "Cast")); add(link("Christopher Nolan", "Directors"))
                add(link("Christopher Nolan", "Writers")); add(link("Film", "share"))
            })
            put("released", "2010-07-16T00:00:00.000Z")
        })
        assertEquals(listOf("Sci-Fi", "Thriller"), item.genres)
        assertEquals(listOf("Leonardo DiCaprio"), item.cast)
        assertEquals(listOf("Christopher Nolan"), item.directors)
        assertEquals(listOf("Christopher Nolan"), item.writers)
        assertEquals(8.8f, item.rating)
        assertEquals("2010-07-16T00:00:00.000Z", item.released)
    }

    @Test fun legacyTopLevelFieldsStillWorkWithoutLinks() {
        val item = MediaItem("tt1", "movie", "Film", payload = buildJsonObject {
            put("genres", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("Drama")) })
            put("cast", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("A Actor")) })
            put("director", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("D Director")) })
            put("imdbRating", "7.5"); put("country", "United States")
        })
        assertEquals(listOf("Drama"), item.genres)
        assertEquals(listOf("A Actor"), item.cast)
        assertEquals(listOf("D Director"), item.directors)
        assertEquals(7.5f, item.rating)
        assertEquals("United States", item.country)
    }

    @Test fun missingMetadataIsEmptyNotNull() {
        val item = MediaItem("x", "movie", "X", payload = buildJsonObject {})
        assertEquals(emptyList<String>(), item.genres)
        assertNull(item.rating)
        assertNull(item.released)
    }
}
