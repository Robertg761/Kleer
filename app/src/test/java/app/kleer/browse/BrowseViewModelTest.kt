package app.kleer.browse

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
    companion object {
        fun media(id: String) = MediaItem(id, "series", "Fixture", videos = listOf(VideoInfo("kitsu:123:7", "Episode 7", 1, 7, null)), payload = buildJsonObject { put("id", id) })
    }
}
