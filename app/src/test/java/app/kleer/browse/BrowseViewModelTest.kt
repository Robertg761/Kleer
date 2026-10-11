package app.kleer.browse

import androidx.lifecycle.SavedStateHandle
import app.kleer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class BrowseViewModelTest {
    private class Harness {
        val source = MutableStateFlow(CoreSnapshot(addons = listOf(AddonInfo("a", "fixture", "Fixture", listOf("series"), listOf(
            AddonCatalog("featured", "series", "Featured", listOf("skip")),
            AddonCatalog("search", "movie", "Search", listOf("search"), listOf("search")))))))
        val commands = mutableListOf<CoreCommand>()
        val model = BrowseViewModel(source, { commands += it }, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
    }
    @Test fun requiredSearchCatalogDoesNotPrefetch() {
        val h = Harness()
        h.model.openCatalog("a", "movie", "search", emptyMap())
        assertTrue(h.commands.isEmpty())
        h.model.search("café & tea")
        assertEquals("café & tea", (h.commands.single() as CoreCommand.Search).query)
    }
    @Test fun paginationRetainsCatalogAndRequestsNextPage() {
        val h = Harness()
        h.model.openCatalog("a", "series", "featured", emptyMap())
        h.source.value = CoreSnapshot(selectedCatalog = CatalogSelection("a", "series", "featured", emptyMap()))
        h.model.nextPage()
        assertTrue((h.commands.last() as CoreCommand.LoadCatalog).nextPage)
    }
    @Test fun episodeIdentityAndMetadataIdentityRemainSeparate() {
        val h = Harness()
        h.model.openDetails("series", "kitsu:123")
        h.source.value = CoreSnapshot(selectedMetaId = "kitsu:123", details = media("kitsu:123"))
        h.model.openStreams("series", "kitsu:123:7")
        val command = h.commands.last() as CoreCommand.LoadStreams
        assertEquals("kitsu:123:7", command.videoId)
        assertEquals("kitsu:123", command.metaId)
        val stream = StreamDescriptor("a", buildJsonObject { put("url", "https://example.test/video") })
        h.source.value = CoreSnapshot(selectedMetaId = "kitsu:123", selectedVideoId = "kitsu:123:7", details = media("kitsu:123"), streams = listOf(StreamGroup("a", "kitsu:123:7", "series", listOf(stream), false)))
        val selection = h.model.selectStream(stream)!!
        assertEquals("kitsu:123:7", selection.videoId)
        assertEquals("kitsu:123", selection.metaId)
    }
    @Test fun newerSearchWinsEvenWhenOldSnapshotArrivesLast() {
        val h = Harness()
        h.model.search("old"); h.model.search("new")
        val latest = CatalogRow("new", "a", "series", "search", "Latest", listOf(media("new")), false)
        h.source.value = CoreSnapshot(searchQuery = "new", searchRows = listOf(latest))
        h.source.value = CoreSnapshot(searchQuery = "old", searchRows = listOf(latest.copy(key = "old")))
        assertEquals("new", h.model.state.value.query)
        assertEquals("new", h.model.state.value.searchRows.single().key)
    }
    @Test fun healthyStreamsSurvivePartialFailureAndKeepDuplicatesInOrder() {
        val h = Harness()
        h.model.openDetails("series", "kitsu:123")
        h.source.value = CoreSnapshot(details = media("kitsu:123"), selectedMetaId = "kitsu:123")
        h.model.openStreams("series", "kitsu:123:7")
        val streams = listOf("Direct A", "Direct B", "Notice").map { name -> StreamDescriptor("a", buildJsonObject { put("name", name) }) }
        val error = CoreError(CoreOperation.STREAMS, "b", CoreErrorCategory.NETWORK)
        h.source.value = CoreSnapshot(selectedMetaId = "kitsu:123", selectedVideoId = "kitsu:123:7", details = media("kitsu:123"), streams = listOf(StreamGroup("a", "kitsu:123:7", "series", streams, false), StreamGroup("b", "kitsu:123:7", "series", emptyList(), false, error)))
        assertEquals(streams, h.model.state.value.streams.first().streams)
        assertEquals(error, h.model.state.value.streams.last().error)
    }
    @Test fun homeRetryTargetsFailedRowAndKeepsHealthyShelfVisible() {
        val h = Harness()
        val healthy = CatalogRow("healthy", "a", "series", "featured", "Healthy", listOf(media("kitsu:123")), false)
        val failed = CatalogRow("failed", "b", "movie", "featured", "Unavailable", emptyList(), false,
            CoreError(CoreOperation.CATALOG, "failed", CoreErrorCategory.NETWORK))
        h.source.value = CoreSnapshot(catalogRows = listOf(healthy, failed))
        h.model.retryCatalog(failed)
        assertEquals(1, h.commands.size)
        assertTrue("Retry must target the failed core resource, not reload Board", h.commands.single() is CoreCommand.RetryCatalog)
        assertEquals("failed", (h.commands.single() as CoreCommand.RetryCatalog).rowKey)
        assertSame(healthy, h.model.state.value.catalogRows.first())
        h.source.value = CoreSnapshot(catalogRows = listOf(healthy, failed.copy(loading = true, error = null)), loading = true)
        assertSame(healthy, h.model.state.value.catalogRows.first())
        assertEquals("kitsu:123", h.model.state.value.catalogRows.first().items.single().id)
        assertTrue(h.model.state.value.catalogRows.last().loading)
    }
    @Test fun savedLibraryAndResumeAreProjectedWithoutShadowStorage() {
        val h = Harness()
        val saved = LibraryEntry("kitsu:123", "series", "Saved", null, true, true, "kitsu:123:7", 90000, 125000)
        h.source.value = CoreSnapshot(library = listOf(saved))
        assertEquals(saved, h.model.state.value.library.single())
        h.model.setLibrary(saved.type, saved.id, false)
        assertFalse((h.commands.last() as CoreCommand.SetLibraryMembership).inLibrary)
    }
    @Test fun reopeningCachedHomeRetainsCatalogWithoutAnotherCoreEmission() {
        val h = Harness()
        val row = CatalogRow("featured", "a", "series", "featured", "Featured", listOf(media("kitsu:123")), false)
        h.source.value = CoreSnapshot(catalogRows = listOf(row))
        h.model.openHome()
        assertEquals("kitsu:123", h.model.state.value.catalogRows.single().items.single().id)
        assertFalse(h.model.state.value.loading)
    }
    @Test fun reopeningCachedDetailsRestoresMetadataWithoutAnotherCoreEmission() {
        val h = Harness()
        h.model.openDetails("series", "kitsu:123")
        h.source.value = CoreSnapshot(selectedMetaId = "kitsu:123", details = media("kitsu:123"))
        h.model.openDetails("series", "kitsu:123")
        assertEquals("kitsu:123", h.model.state.value.details?.id)
        assertFalse(h.model.state.value.loading)
    }
    @Test fun reopeningCachedSourcesRestoresChoicesWithoutAnotherCoreEmission() {
        val h = Harness()
        h.model.openDetails("series", "kitsu:123")
        h.source.value = CoreSnapshot(selectedMetaId = "kitsu:123", details = media("kitsu:123"))
        h.model.openStreams("series", "kitsu:123:7")
        val stream = StreamDescriptor("a", buildJsonObject { put("url", "https://example.test/video") })
        h.source.value = CoreSnapshot(selectedMetaId = "kitsu:123", selectedVideoId = "kitsu:123:7", details = media("kitsu:123"),
            streams = listOf(StreamGroup("a", "kitsu:123:7", "series", listOf(stream), false)))
        h.model.openStreams("series", "kitsu:123:7")
        assertNotNull(h.model.selectStream(stream))
        assertFalse(h.model.state.value.loading)
    }
    @Test fun repeatingCachedSearchRetainsResultsWithoutAnotherCoreEmission() {
        val h = Harness()
        h.model.search("fixture")
        val row = CatalogRow("search", "a", "series", "search", "Search", listOf(media("kitsu:123")), false)
        h.source.value = CoreSnapshot(searchQuery = "fixture", searchRows = listOf(row))
        h.model.search("fixture")
        assertEquals("kitsu:123", h.model.state.value.searchRows.single().items.single().id)
        assertFalse(h.model.state.value.loading)
    }
    @Test fun unfinishedEpisodeResumesAfterAnEarlierEpisodeWasWatched() {
        val h = Harness()
        h.model.openDetails("series", "kitsu:123")
        h.source.value = CoreSnapshot(selectedMetaId = "kitsu:123", details = media("kitsu:123"))
        h.model.openStreams("series", "kitsu:123:7")
        val stream = StreamDescriptor("a", buildJsonObject { put("url", "https://example.test/video") })
        h.source.value = CoreSnapshot(selectedMetaId = "kitsu:123", selectedVideoId = "kitsu:123:7", details = media("kitsu:123"),
            library = listOf(LibraryEntry("kitsu:123", "series", "Fixture", null, true, true, "kitsu:123:7", 90_000, 125_000)),
            streams = listOf(StreamGroup("a", "kitsu:123:7", "series", listOf(stream), false)))
        assertEquals(90_000L, h.model.selectStream(stream)?.resumeMs)
    }
    @Test fun metadataAndSourcesUseTheirOwnLoadingState() {
        val h = Harness()
        h.model.openDetails("series", "kitsu:123")
        h.source.value = CoreSnapshot(selectedMetaId = "kitsu:123", details = media("kitsu:123"),
            loading = true, detailsLoading = false)
        assertFalse(h.model.state.value.detailsLoading)
        h.model.openStreams("series", "kitsu:123:7")
        h.source.value = CoreSnapshot(selectedMetaId = "kitsu:123", selectedVideoId = "kitsu:123:7",
            details = media("kitsu:123"), loading = true, streamsLoading = false)
        assertFalse(h.model.state.value.streamsLoading)
    }
    @Test fun processRestorationReloadsDetailsBeforeEpisodeSources() {
        val source = MutableStateFlow(CoreSnapshot())
        val commands = mutableListOf<CoreCommand>()
        val handle = SavedStateHandle()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val first = BrowseViewModel(source, { commands += it }, scope, handle)
        first.openDetails("series", "kitsu:123")
        source.value = CoreSnapshot(selectedMetaId = "kitsu:123", details = media("kitsu:123"))
        first.openStreams("series", "kitsu:123:7")
        commands.clear()
        val restored = BrowseViewModel(source, { commands += it }, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), handle)
        assertEquals("kitsu:123", restored.state.value.metaId)
        assertEquals("kitsu:123:7", restored.state.value.videoId)
        assertEquals(listOf(CoreCommand.LoadDetails::class, CoreCommand.LoadStreams::class), commands.map { it::class })
    }
    @Test fun processRestorationRetainsSubmittedSearchAndCatalogSelection() {
        val source = MutableStateFlow(CoreSnapshot())
        val handle = SavedStateHandle()
        val commands = mutableListOf<CoreCommand>()
        val first = BrowseViewModel(source, { commands += it }, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), handle)
        first.search("Night watch")
        first.openCatalog("a", "series", "featured", mapOf("genre" to "Drama"))
        commands.clear()
        val restored = BrowseViewModel(source, { commands += it }, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), handle)
        assertEquals("Night watch", restored.state.value.query)
        assertEquals("featured", restored.state.value.selectedCatalog?.catalogId)
        assertTrue(commands.any { it is CoreCommand.Search && it.query == "Night watch" })
        assertTrue(commands.any { it is CoreCommand.LoadCatalog && it.catalogId == "featured" })
    }
    @Test fun failedUndoKeepsRetryableLibraryEntry() {
        val source = MutableStateFlow(CoreSnapshot(library = listOf(LibraryEntry("kitsu:123", "series", "Fixture", null,
            true, true, "kitsu:123:7", 90_000, 125_000))))
        val commands = mutableListOf<CoreCommand>()
        val model = BrowseViewModel(source, { commands += it }, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            SavedStateHandle()) { command ->
            commands += command
            CoreCommandResult.Failure(CoreError(CoreOperation.LIBRARY, "test", CoreErrorCategory.UNAVAILABLE))
        }
        model.setLibrary("series", "kitsu:123", false)
        model.undoLibraryRemoval()
        assertEquals("kitsu:123", model.state.value.removedFromLibrary?.id)
        assertEquals(2, commands.size)
        model.undoLibraryRemoval()
        assertEquals(3, commands.size)
    }
    companion object {
        fun media(id: String) = MediaItem(id, "series", "Fixture", videos = listOf(VideoInfo("kitsu:123:7", "Episode 7", 1, 7, null)), payload = buildJsonObject { put("id", id) })
    }
}
