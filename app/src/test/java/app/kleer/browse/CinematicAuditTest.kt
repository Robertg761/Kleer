package app.kleer.browse

import androidx.lifecycle.SavedStateHandle
import app.kleer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class CinematicAuditTest {
    @Test fun catalogFiltersSurviveDesktopSavedState() {
        val handle = SavedStateHandle()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        fun model() = BrowseViewModel(MutableStateFlow(CoreSnapshot()), {}, scope, handle)
        try {
            val extras = mapOf("search" to "Café & \"Tea\"")
            val selections = mapOf("genre" to listOf("Drama", "Action"))
            model().openCatalog("addon", "movie", "popular", extras, selections)
            assertTrue(handle.get<Any>("browse.catalog.extras") is String)
            assertTrue(handle.get<Any>("browse.catalog.selections") is String)
            assertEquals(CatalogSelection("addon", "movie", "popular", extras, selections), model().state.value.selectedCatalog)
            handle["browse.catalog.selections"] = "invalid"
            assertTrue(model().state.value.selectedCatalog!!.extraSelections.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test fun onlyFailedEmptyShelvesAreGroupedPerAddon() {
        val error = CoreError(CoreOperation.CATALOG, "request", CoreErrorCategory.NETWORK)
        val one = CatalogRow("one", "a", "movie", "id", "Movies", emptyList(), false, error)
        val two = one.copy(key = "two")
        val three = one.copy(key = "three", addonKey = "b")
        val good = one.copy(key = "good", error = null)
        assertEquals(mapOf("a" to listOf(one, two), "b" to listOf(three)),
            failedShelves(listOf(one, good, two, three, good.copy(loading = true))))
    }

    @Test fun sourceWarningsDistinguishTransfersFromPeerAvailability() {
        val torrent = StreamDisplay("Demo", "", "Torrent", true, quality = StreamQuality(seeders = 0))
        assertEquals("No seeders reported", sourceDelay(torrent))
        assertEquals("Needs download", sourceDelay(torrent.copy(quality = StreamQuality(needsDownload = true))))
        assertNull(sourceDelay(torrent.copy(quality = StreamQuality(seeders = 1))))
        assertNull(sourceDelay(torrent.copy(kind = "Direct video")))
    }

    @Test fun failedProvidersHaveOneRecoveryAndShortCopy() {
        val groups = List(3) { StreamGroup("addon$it", "video", "movie", emptyList(), false,
            CoreError(CoreOperation.STREAMS, "request", CoreErrorCategory.NETWORK)) }
        val failure = emptySources(groups) { "Long provider name" }
        assertTrue(failure.canRetry)
        assertFalse(failure.offerAddon)
        assertFalse(failure.title.contains("provider"))
        assertTrue(failure.message.contains("3 addons"))
        assertTrue(emptySources(emptyList()) { "" }.offerAddon)
    }
}
