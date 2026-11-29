package app.kleer.browse

import app.kleer.core.AddonCatalog
import app.kleer.core.AddonExtra
import app.kleer.core.AddonInfo
import app.kleer.core.CatalogRow
import app.kleer.core.LibraryEntry
import app.kleer.core.MediaItem
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SearchLibraryLogicTest {
    private fun entry(id: String, name: String, type: String = "movie", position: Long = 0, duration: Long = 0) =
        LibraryEntry(id, type, name, null, true, false, null, position, duration)

    @Test fun catalogChipsUseFriendlyNamesWithoutRepeatingTheType() {
        assertEquals("Popular Movies", catalogChipLabel("Popular", "movie"))
        assertEquals("Top Series", catalogChipLabel("Top Series", "series"))
        assertEquals("Featured Channel", catalogChipLabel("Featured", "channel").replace("Channels", "Channel"))
        assertEquals("Catalog Movies", catalogChipLabel("  ", "movie"))
    }

    @Test fun genreTilesComeFromTheFirstEnabledCatalogWithGenreOptions() {
        val plain = AddonCatalog("plain", "movie", "Plain")
        val genre = AddonCatalog("top", "movie", "Top", listOf("genre"), extra = listOf(AddonExtra("genre", options = listOf("Drama", "Comedy", "Drama"))))
        val disabled = AddonInfo("off", "off", "Off", listOf("movie"), listOf(genre), enabled = false)
        val enabled = AddonInfo("on", "on", "On", listOf("movie"), listOf(plain, genre))
        val source = genreSource(listOf(disabled, enabled))!!
        assertEquals("on", source.addonKey)
        assertEquals("top", source.catalogId)
        assertEquals(listOf("Drama", "Comedy"), source.genres)
        assertNull(genreSource(listOf(AddonInfo("p", "p", "P", listOf("movie"), listOf(plain)))))
    }

    @Test fun libraryFiltersAndSortsClientSide() {
        val a = entry("a", "Zulu", "movie")
        val b = entry("b", "alpha", "series", position = 30_000, duration = 120_000)
        val c = entry("c", "Mike", "series")
        val all = listOf(a, b, c)
        assertEquals(all, libraryView(all, "All", "Recently added"))
        assertEquals(listOf(b, c), libraryView(all, "Series", "Recently added"))
        assertEquals(listOf(b), libraryView(all, "In progress", "A–Z"))
        assertEquals(listOf(b, c, a), libraryView(all, "All", "A–Z"))
        assertEquals(listOf(b, a, c), libraryView(all, "All", "In progress first"))
    }

    private fun media(id: String, name: String, type: String = "movie", genres: List<String> = emptyList(), background: String? = null) =
        MediaItem(id, type, name, poster = "poster-$id", payload = buildJsonObject {
            if (genres.isNotEmpty()) putJsonArray("genres") { genres.forEach { add(JsonPrimitive(it)) } }
            if (background != null) put("background", background)
        })

    @Test fun searchRanksExactThenPrefixThenWordMatchesAndKeepsOrderOtherwise() {
        val items = listOf(media("1", "Breaking Bad: El Camino"), media("2", "The Breaking Point"), media("3", "Breaking Bad", "series"),
            media("4", "Better Call Saul"), media("5", "Breaking Bad Movie"))
        val ranked = rankSearchResults(items, "breaking bad").map { it.id }
        assertEquals(listOf("3", "1", "5", "2", "4"), ranked)
        assertEquals(items.map { it.id }, rankSearchResults(items, " ").map { it.id })
        assertEquals(0, searchMatchRank("The Matrix", "matrix"))
    }

    @Test fun genreArtworkPrefersBackdropsAndNeverRepeats() {
        val rows = listOf(CatalogRow("k", "a", "movie", "top", "Top", listOf(
            media("1", "One", genres = listOf("Action", "Drama"), background = "bg-1"),
            media("2", "Two", genres = listOf("Drama")), media("3", "Three", genres = listOf("Comedy"))), false))
        val art = genreArtwork(rows, listOf("Action", "Drama", "Comedy", "Horror"))
        assertEquals("bg-1", art["Action"])
        assertEquals("poster-2", art["Drama"])
        assertEquals("poster-3", art["Comedy"])
        assertNull(art["Horror"])
    }

    @Test fun catalogTypeSwitchPrefersTheSameAddonIdAndName() {
        val movie = AddonCatalog("top", "movie", "Popular")
        val series = AddonCatalog("top", "series", "Popular")
        val other = AddonCatalog("x", "series", "Zzz")
        val needsInput = AddonCatalog("top", "channel", "Popular", listOf("genre"), listOf("genre"))
        val cinemeta = AddonInfo("a", "a", "A", listOf("movie", "series"), listOf(movie, series))
        val extra = AddonInfo("b", "b", "B", listOf("series", "channel"), listOf(other, needsInput))
        val current = CatalogRef("a", movie)
        assertEquals(series, catalogForType(listOf(extra, cinemeta), current, "series")!!.catalog)
        assertNull(catalogForType(listOf(extra, cinemeta), current, "channel"))
        assertEquals(listOf("movie", "series"), discoverTypes(listOf(extra, cinemeta), current))
        assertEquals("Sort", extraPickerLabel("sortBy"))
        assertEquals("Genre", extraPickerLabel("genre"))
    }

    @Test fun switchingMoviesToSeriesKeepsTheGenre() {
        val genreMovies = AddonExtra("genre", options = listOf("Action", "Comedy", "Drama"))
        val genreSeries = AddonExtra("genre", options = listOf("action", "Comedy", "Reality-TV"))
        val movie = AddonCatalog("top", "movie", "Popular", extra = listOf(genreMovies, AddonExtra("skip")))
        val series = AddonCatalog("top", "series", "Popular", extra = listOf(genreSeries))
        // Comedy is kept, written the way the series catalog lists it; a genre it lacks is dropped.
        assertEquals(mapOf("genre" to listOf("Comedy")), carriedSelections(mapOf("genre" to listOf("Comedy")), series))
        assertEquals(mapOf("genre" to listOf("action")), carriedSelections(mapOf("genre" to listOf("Action")), series))
        assertEquals(emptyMap<String, List<String>>(), carriedSelections(mapOf("genre" to listOf("Drama")), series))
        // An extra the target does not declare at all goes too, and so does a paging value.
        assertEquals(emptyMap<String, List<String>>(), carriedSelections(mapOf("year" to listOf("2020"), "skip" to listOf("100")), series))

        val cinemeta = AddonInfo("a", "a", "A", listOf("movie", "series"), listOf(movie, series))
        val current = CatalogRef("a", movie)
        assertEquals(series, catalogForType(listOf(cinemeta), current, "series", mapOf("genre" to listOf("Comedy")))!!.catalog)
        // The closest series catalog has no Drama, another one does: that one keeps the pick.
        val dramaSeries = AddonCatalog("drama", "series", "Other", extra = listOf(AddonExtra("genre", options = listOf("Drama"))))
        val other = AddonInfo("b", "b", "B", listOf("series"), listOf(dramaSeries))
        assertEquals(dramaSeries, catalogForType(listOf(cinemeta, other), current, "series", mapOf("genre" to listOf("Drama")))!!.catalog)
        // Nothing keeps it: the closest catalog still opens.
        assertEquals(series, catalogForType(listOf(cinemeta), current, "series", mapOf("genre" to listOf("Drama")))!!.catalog)
    }
}
