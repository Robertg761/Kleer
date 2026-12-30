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
        h.source.value = CoreSnapshot(selectedCatalog = CatalogSelection("a", "series", "featured", emptyMap()), catalogHasNextPage = true)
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
    @Test fun aSourcePressedJustAfterTheListRefreshedStillPlaysAndAGoneSourceDoesNot() {
        val h = Harness()
        h.model.openDetails("series", "kitsu:123")
        h.source.value = CoreSnapshot(selectedMetaId = "kitsu:123", details = media("kitsu:123"))
        h.model.openStreams("series", "kitsu:123:7")
        fun listed(url: String) = StreamDescriptor("a", buildJsonObject { put("url", url) })
        fun show(vararg streams: StreamDescriptor) { h.source.value = CoreSnapshot(selectedMetaId = "kitsu:123", selectedVideoId = "kitsu:123:7",
            details = media("kitsu:123"), streams = listOf(StreamGroup("a", "kitsu:123:7", "series", streams.toList(), false))) }
        val pressed = listed("https://example.test/video")
        show(pressed)
        val refreshed = listed("https://example.test/video")
        show(refreshed)
        assertSame(refreshed, h.model.selectStream(pressed)?.stream)
        show(listed("https://example.test/other"))
        assertNull(h.model.selectStream(pressed))
        assertNull(h.model.selectStream(StreamDescriptor("b", buildJsonObject { put("url", "https://example.test/other") })))
    }
    @Test fun aSearchRunWhileTypingIsRememberedOnlyOnceAResultIsOpened() {
        val h = Harness()
        h.model.search("br", remember = false); h.model.search("breaking", remember = false)
        assertEquals("breaking", (h.commands.last() as CoreCommand.Search).query)
        assertTrue(h.model.state.value.recentSearches.isEmpty())
        h.model.rememberSearch("breaking ")
        assertEquals(listOf("breaking"), h.model.state.value.recentSearches)
        h.model.search("dune")
        assertEquals(listOf("dune", "breaking"), h.model.state.value.recentSearches)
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
    @Test fun restoringTheEpisodeShortcutDoesNotResumeAnOldSourceRequest() {
        val id = "kitsu:123"
        val source = MutableStateFlow(CoreSnapshot(selectedMetaId = id, details = media(id)))
        val handle = SavedStateHandle()
        val commands = mutableListOf<CoreCommand>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        fun model() = BrowseViewModel(source, { commands += it }, scope, handle)
        try {
            val first = model()
            first.openDetails("series", id)
            first.openStreams("series", "kitsu:123:7")
            assertTrue(commands.last() is CoreCommand.LoadStreams)
            commands.clear()
            first.openDetails("series", id, startAtEpisodes = true)
            val restored = model()
            assertTrue(restored.state.value.startAtEpisodes)
            assertNull(restored.state.value.videoId)
            assertEquals(2, commands.size)
            assertTrue(commands.all { it is CoreCommand.LoadDetails && it.type == "series" && it.id == id })
            restored.openDetails("series", id)
            assertFalse(restored.state.value.startAtEpisodes)
        } finally { scope.cancel() }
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
    @Test fun exhaustedCatalogDoesNotDispatchAnotherPage() {
        val h = Harness()
        h.model.openCatalog("a", "series", "featured", emptyMap())
        h.source.value = CoreSnapshot(selectedCatalog = CatalogSelection("a", "series", "featured", emptyMap()), catalogHasNextPage = false)
        val before = h.commands.size
        h.model.nextPage()
        assertEquals(before, h.commands.size)
    }
    @Test fun catalogOptionsRetainRepeatedValuesOnPaginationAndRejectOverLimit() {
        val catalog = AddonCatalog("filtered", "series", "Filtered", listOf("genre", "skip"), listOf("genre"),
            listOf(AddonExtra("genre", true, listOf("Drama", "Comedy", "Action"), 2)))
        val source = MutableStateFlow(CoreSnapshot(addons = listOf(AddonInfo("a", "fixture", "Fixture", listOf("series"), listOf(catalog)))))
        val commands = mutableListOf<CoreCommand>()
        val model = BrowseViewModel(source, { commands += it }, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        model.openCatalog("a", "series", "filtered", emptyMap(), mapOf("genre" to listOf("Drama", "Comedy", "Action")))
        assertTrue(commands.isEmpty())
        model.openCatalog("a", "series", "filtered", emptyMap(), mapOf("genre" to listOf("Drama", "Comedy")))
        assertEquals(listOf("Drama", "Comedy"), (commands.single() as CoreCommand.LoadCatalog).extraSelections["genre"])
        source.value = CoreSnapshot(selectedCatalog = model.state.value.selectedCatalog, catalogHasNextPage = true)
        model.nextPage()
        val page = commands.last() as CoreCommand.LoadCatalog
        assertTrue(page.nextPage)
        assertEquals(listOf("Drama", "Comedy"), page.extraSelections["genre"])
    }
    @Test fun restoredEpisodeWaitsForMetadataBeforeRequestingSources() {
        val source = MutableStateFlow(CoreSnapshot())
        val handle = SavedStateHandle(mapOf("browse.type" to "series", "browse.meta" to "kitsu:123", "browse.video" to "kitsu:123:7"))
        val commands = mutableListOf<CoreCommand>()
        val job = SupervisorJob()
        try {
            val model = BrowseViewModel(source, { commands += it }, CoroutineScope(job + Dispatchers.Unconfined), handle)
            assertEquals(1, commands.size)
            assertTrue(commands.single() is CoreCommand.LoadDetails)
            source.value = CoreSnapshot(selectedMetaId = "other", details = media("other"))
            assertEquals(1, commands.size)
            source.value = CoreSnapshot(selectedMetaId = "kitsu:123", details = media("kitsu:123"))
            assertEquals("kitsu:123:7", (commands.last() as CoreCommand.LoadStreams).videoId)
            assertEquals("kitsu:123:7", model.state.value.videoId)
        } finally { job.cancel() }
    }
    @Test fun refreshingSourcesRetainsStartOverPositionAndEpisode() {
        val h = Harness()
        h.model.openDetails("series", "kitsu:123")
        h.source.value = CoreSnapshot(selectedMetaId = "kitsu:123", details = media("kitsu:123"))
        h.model.openStreams("series", "kitsu:123:7")
        val stream = StreamDescriptor("a", buildJsonObject { put("url", "https://example.test/video") })
        h.source.value = CoreSnapshot(selectedMetaId = "kitsu:123", selectedVideoId = "kitsu:123:7", details = media("kitsu:123"),
            library = listOf(LibraryEntry("kitsu:123", "series", "Fixture", null, true, false, "kitsu:123:7", 90_000, 125_000)),
            streams = listOf(StreamGroup("a", "kitsu:123:7", "series", listOf(stream), false)))
        h.model.resumeAt(0)
        h.model.reloadStreams()
        assertTrue((h.commands.last() as CoreCommand.LoadStreams).forceReload)
        assertEquals("kitsu:123:7", (h.commands.last() as CoreCommand.LoadStreams).videoId)
        assertEquals(0L, h.model.selectStream(stream)?.resumeMs)
    }
    @Test fun providerReturnRefreshWaitsForRestoredMetadata() {
        val source = MutableStateFlow(CoreSnapshot())
        val handle = SavedStateHandle(mapOf("browse.type" to "series", "browse.meta" to "kitsu:123", "browse.video" to "kitsu:123:7"))
        val commands = mutableListOf<CoreCommand>()
        val job = SupervisorJob()
        try {
            val model = BrowseViewModel(source, { commands += it }, CoroutineScope(job + Dispatchers.Unconfined), handle)
            model.retryStreams()
            assertTrue(commands.none { it is CoreCommand.LoadStreams })
            source.value = CoreSnapshot(selectedMetaId = "kitsu:123", details = media("kitsu:123"))
            assertTrue(commands.filterIsInstance<CoreCommand.LoadStreams>().any { it.forceReload && it.videoId == "kitsu:123:7" })
        } finally { job.cancel() }
    }
    @Test fun restoredMetadataFailureEndsSourceLoadingAndRefreshRetriesMetadata() {
        val source = MutableStateFlow(CoreSnapshot())
        val handle = SavedStateHandle(mapOf("browse.type" to "series", "browse.meta" to "kitsu:123", "browse.video" to "kitsu:123:7"))
        val commands = mutableListOf<CoreCommand>()
        val job = SupervisorJob()
        try {
            val model = BrowseViewModel(source, { commands += it }, CoroutineScope(job + Dispatchers.Unconfined), handle)
            source.value = CoreSnapshot(selectedMetaId = "kitsu:123", detailsLoading = false,
                errors = listOf(CoreError(CoreOperation.DETAILS, "kitsu:123", CoreErrorCategory.NETWORK)))
            assertFalse(model.state.value.streamsLoading)
            assertEquals("kitsu:123:7", model.state.value.videoId)
            assertTrue(commands.none { it is CoreCommand.LoadStreams })
            model.retryStreams()
            assertTrue(commands.filterIsInstance<CoreCommand.LoadDetails>().last().forceReload)
            source.value = CoreSnapshot(selectedMetaId = "kitsu:123", details = media("kitsu:123"))
            assertTrue(commands.filterIsInstance<CoreCommand.LoadStreams>().any { it.forceReload && it.videoId == "kitsu:123:7" })
        } finally { job.cancel() }
    }
    @Test fun openingNewTitleDuringRestoredSearchPreventsStaleMetadataDispatch() {
        val source = MutableStateFlow(CoreSnapshot())
        val handle = SavedStateHandle(mapOf("browse.query" to "old query", "browse.type" to "series", "browse.meta" to "old"))
        val commands = mutableListOf<CoreCommand>()
        val blockedSearch = CompletableDeferred<Unit>()
        val job = SupervisorJob()
        try {
            val model = BrowseViewModel(source, { command ->
                commands += command
                if (command is CoreCommand.Search) blockedSearch.await()
            }, CoroutineScope(job + Dispatchers.Unconfined), handle)
            model.openDetails("movie", "new")
            blockedSearch.complete(Unit)
            val details = commands.filterIsInstance<CoreCommand.LoadDetails>()
            assertEquals(listOf("new"), details.map { it.id })
            assertEquals(listOf("movie"), details.map { it.type })
            assertEquals("new", model.state.value.metaId)
        } finally { job.cancel() }
    }
    companion object {
        fun media(id: String) = MediaItem(id, "series", "Fixture", videos = listOf(VideoInfo("kitsu:123:7", "Episode 7", 1, 7, null)), payload = buildJsonObject { put("id", id) })
    }
}
