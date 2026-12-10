package app.kleer.features

import app.kleer.core.CatalogRow
import app.kleer.core.MediaItem
import org.junit.Assert.*
import org.junit.Test

/** The stored order of a profile's Home rows: new rows, removed addons, hiding, moving, resetting. */
class HomeRowLayoutTest {
    private fun row(addon: String, id: String, type: String = "movie") =
        CatalogRow("$addon-$id-key", addon, type, id, id, listOf(MediaItem("$addon$id", type, "T", payload = kotlinx.serialization.json.JsonObject(emptyMap()))), false)
    private val popular = row("cinemeta", "top")
    private val new = row("cinemeta", "new")
    private val series = row("cinemeta", "top", "series")
    private val anime = row("kitsu", "trending")
    private val rows = listOf(popular, new, series, anime)
    private fun ids(vararg r: CatalogRow) = r.map(HomeRowLayout::idOf)
    private val natural = ids(popular, new, series, anime)
    private fun shown(id: String) = HomeRowChoice(id, false)
    private fun hidden(id: String) = HomeRowChoice(id, true)

    @Test fun aRowIsKnownByItsAddonTypeAndCatalogAndAnInsertedRowByItsKey() {
        assertEquals("cinemeta|movie|top", HomeRowLayout.idOf(popular))
        assertNotEquals(HomeRowLayout.idOf(popular), HomeRowLayout.idOf(series))
        // The name is not part of it: a renamed catalog keeps its place.
        assertEquals(HomeRowLayout.idOf(popular), HomeRowLayout.idOf(popular.copy(name = "Renamed", key = "other")))
        assertEquals("kleer-feature:watchlist", HomeRowLayout.idOf(FeatureRows.row("watchlist", "Watchlist", "movie", emptyList())))
    }

    @Test fun nothingStoredLeavesHomeExactlyAsItIs() {
        assertSame(rows, HomeRowLayout.apply(rows, null))
        assertNull(HomeRowLayout.decode(null)); assertNull(HomeRowLayout.decode("")); assertNull(HomeRowLayout.decode("junk"))
        assertEquals(natural.map(::shown), HomeRowLayout.arrange(natural, null))
        // An arrangement equal to Home's own also gives back the same list instance.
        assertSame(rows, HomeRowLayout.apply(rows, natural.map(::shown)))
    }

    @Test fun storedFormRoundTrips() {
        val choices = listOf(shown("a|movie|x"), hidden("kleer-feature:upcoming"))
        assertEquals("+a|movie|x\n-kleer-feature:upcoming", HomeRowLayout.encode(choices))
        assertEquals(choices, HomeRowLayout.decode(HomeRowLayout.encode(choices)))
        assertNull(HomeRowLayout.encode(null))
    }

    @Test fun hidingAndMovingChangeWhatHomeShows() {
        var order = HomeRowLayout.arrange(natural, null)
        order = HomeRowLayout.toggle(order, HomeRowLayout.idOf(new))
        order = HomeRowLayout.move(order, HomeRowLayout.idOf(anime), -1)
        order = HomeRowLayout.move(order, HomeRowLayout.idOf(anime), -1)
        val stored = HomeRowLayout.stored(order, null, natural)
        assertEquals(listOf(popular, anime, series), HomeRowLayout.apply(rows, stored))
        // The rows themselves pass through untouched.
        assertSame(anime, HomeRowLayout.apply(rows, stored)[1])
        // Moving past either end changes nothing.
        assertSame(order, HomeRowLayout.move(order, HomeRowLayout.idOf(popular), -1))
        assertSame(order, HomeRowLayout.move(order, HomeRowLayout.idOf(series), 1))
    }

    @Test fun aNewRowAppearsAtItsNaturalPlaceAndShown() {
        val stored = listOf(shown(HomeRowLayout.idOf(anime)), shown(HomeRowLayout.idOf(popular)), hidden(HomeRowLayout.idOf(new)))
        val inserted = FeatureRows.row("upcoming", "Upcoming", "series", emptyList(), loading = true)
        // Not stored: `series` (after `new`, which is hidden) and the inserted row (first in Home's own order).
        val withNew = listOf(inserted) + rows
        val result = HomeRowLayout.apply(withNew, stored)
        assertEquals(listOf(inserted, anime, popular, series), result)
        assertEquals(listOf(HomeRowLayout.idOf(inserted), HomeRowLayout.idOf(anime), HomeRowLayout.idOf(popular),
            HomeRowLayout.idOf(new), HomeRowLayout.idOf(series)), HomeRowLayout.arrange(withNew.map(HomeRowLayout::idOf), stored).map { it.id })
    }

    @Test fun aRemovedAddonsRowsAreKeptQuietlyAndComeBackAsTheyWere() {
        val stored = listOf(hidden(HomeRowLayout.idOf(anime)), shown(HomeRowLayout.idOf(series)), shown(HomeRowLayout.idOf(popular)), shown(HomeRowLayout.idOf(new)))
        val withoutKitsu = listOf(popular, new, series)
        assertEquals(listOf(series, popular, new), HomeRowLayout.apply(withoutKitsu, stored))
        // A change made while the addon is gone keeps its choice.
        val order = HomeRowLayout.toggle(HomeRowLayout.arrange(ids(popular, new, series), stored), HomeRowLayout.idOf(new))
        val next = HomeRowLayout.stored(order, stored, ids(popular, new, series))!!
        assertTrue(hidden(HomeRowLayout.idOf(anime)) in next)
        // The addon is back: its row is still hidden.
        assertEquals(listOf(series, popular), HomeRowLayout.apply(rows, next))
    }

    @Test fun rowsNotOnHomeAreRememberedOnlyUpToALimit() {
        val gone = (1..100).map { shown("gone$it|movie|x") }
        val next = HomeRowLayout.stored(HomeRowLayout.arrange(natural, null).let { HomeRowLayout.toggle(it, natural[0]) }, gone, natural)!!
        assertEquals(natural.size + HomeRowLayout.MaxAbsent, next.size)
    }

    @Test fun backToHomesOwnOrderStoresNothing() {
        var order = HomeRowLayout.arrange(natural, null)
        order = HomeRowLayout.move(order, natural[1], -1)
        assertNotNull(HomeRowLayout.stored(order, null, natural))
        order = HomeRowLayout.move(order, natural[1], 1)
        assertNull(HomeRowLayout.stored(order, null, natural))
    }

    @Test fun eachProfileHasItsOwnKey() {
        assertNotEquals(homeRowsKey("p1"), homeRowsKey("p2"))
        assertEquals(homeRowsKey("p1"), homeRowsKey("p1"))
    }

    @Test fun featureRowsCanNameThemselvesForThePage() {
        HomeRowLabels.register("history-picks", source = "Your history", name = "Because you watched")
        assertEquals("Your history", HomeRowLabels.source("kleer-feature:history-picks"))
        assertEquals("Because you watched", HomeRowLabels.name("kleer-feature:history-picks"))
        assertNull(HomeRowLabels.source("kleer-feature:unknown"))
    }

    @Test fun aRowMissingForAMomentKeepsItsPlaceThroughAnEdit() {
        val stored = listOf(shown(HomeRowLayout.idOf(series)), shown("kleer-feature:history-watched-1"), shown(HomeRowLayout.idOf(popular)), shown(HomeRowLayout.idOf(new)))
        // The inserted row is not on Home this moment; the viewer moves `new` up.
        val natural = ids(popular, new, series)
        val order = HomeRowLayout.move(HomeRowLayout.arrange(natural, stored), HomeRowLayout.idOf(new), -1)
        val next = HomeRowLayout.stored(order, stored, natural)!!
        assertEquals(listOf(HomeRowLayout.idOf(series), "kleer-feature:history-watched-1", HomeRowLayout.idOf(new), HomeRowLayout.idOf(popular)), next.map { it.id })
    }

    @Test fun aCarriageReturnInACatalogIdStillMatches() {
        val odd = popular.copy(catalogId = "top\rmovies")
        val id = HomeRowLayout.idOf(odd)
        val stored = HomeRowLayout.decode(HomeRowLayout.encode(listOf(shown(HomeRowLayout.idOf(new)), shown(id))))!!
        assertEquals(listOf(new, odd), HomeRowLayout.apply(listOf(odd, new), stored))
    }
}
