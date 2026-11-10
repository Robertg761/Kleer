package app.kleer.browse

import app.kleer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class BrowseConvenienceTest {
    @Test fun recentSearchesAreTrimmedDeduplicatedBoundedAndClearable() {
        val job = SupervisorJob()
        try {
            val model = BrowseViewModel(MutableStateFlow(CoreSnapshot()), {}, CoroutineScope(job + Dispatchers.Unconfined))
            (1..10).forEach { model.search("Query $it") }
            model.search("  query 7  ")
            assertEquals("query 7", model.state.value.recentSearches.first())
            assertEquals(8, model.state.value.recentSearches.size)
            assertEquals(1, model.state.value.recentSearches.count { it.equals("query 7", true) })
            model.search(""); assertEquals(8, model.state.value.recentSearches.size)
            model.clearRecentSearches(); assertTrue(model.state.value.recentSearches.isEmpty())
        } finally { job.cancel() }
    }
    @Test fun removalUndoRestoresTheSameIdentityOnlyOnce() {
        val job = SupervisorJob()
        try {
            val entry = LibraryEntry("show", "series", "Show", null, true, false, "episode", 10, 100)
            val source = MutableStateFlow(CoreSnapshot(library = listOf(entry)))
            val commands = mutableListOf<CoreCommand>()
            val model = BrowseViewModel(source, { commands += it }, CoroutineScope(job + Dispatchers.Unconfined))
            model.setLibrary("series", "show", false)
            assertEquals(entry, model.state.value.removedFromLibrary)
            source.value = CoreSnapshot(library = listOf(entry.copy(inLibrary = false)))
            model.undoLibraryRemoval(); model.undoLibraryRemoval()
            val restores = commands.filterIsInstance<CoreCommand.SetLibraryMembership>().filter { it.inLibrary }
            assertEquals(1, restores.size); assertEquals("show", restores.single().id)
            assertNull(model.state.value.removedFromLibrary)
        } finally { job.cancel() }
    }
    @Test fun immediateUndoWaitsForRemovalToFinishBeforeRestoring() {
        val job = SupervisorJob()
        try {
            val removed = CompletableDeferred<Unit>()
            val commands = mutableListOf<CoreCommand.SetLibraryMembership>()
            val entry = LibraryEntry("show", "series", "Show", null, true, false, null, 0, 0)
            val model = BrowseViewModel(MutableStateFlow(CoreSnapshot(library = listOf(entry))), { command ->
                if (command is CoreCommand.SetLibraryMembership) {
                    commands += command
                    if (!command.inLibrary) removed.await()
                }
            }, CoroutineScope(job + Dispatchers.Unconfined))
            model.setLibrary("series", "show", false)
            model.undoLibraryRemoval()
            assertEquals(listOf(false), commands.map { it.inLibrary })
            removed.complete(Unit)
            assertEquals(listOf(false, true), commands.map { it.inLibrary })
            assertNull(model.state.value.removedFromLibrary)
        } finally { job.cancel() }
    }
    @Test fun targetSpecificQuickPlayMessagesDoNotLeakIntoOtherDetails() {
        val job = SupervisorJob()
        try {
            val model = BrowseViewModel(MutableStateFlow(CoreSnapshot()), {}, CoroutineScope(job + Dispatchers.Unconfined))
            model.adoptPlaybackTarget(QuickPlayResult("movie", "first", "first", false, null, "Provider unavailable"))
            assertNotNull(model.state.value.message)
            model.openDetails("movie", "second")
            assertNull(model.state.value.message)
        } finally { job.cancel() }
    }
    @Test fun adoptingFreshQuickPlayTargetPreservesStartOverForManualFallback() {
        val job = SupervisorJob()
        try {
            val stream = StreamDescriptor("a", buildJsonObject { put("url", "https://fixture.invalid/video") })
            val source = MutableStateFlow(CoreSnapshot(details = MediaItem("show", "series", "Show", payload = buildJsonObject {}),
                selectedMetaId = "show", selectedVideoId = "episode", streams = listOf(StreamGroup("a", "episode", "series", listOf(stream), false)),
                library = listOf(LibraryEntry("show", "series", "Show", null, true, false, "episode", 50, 100))))
            val model = BrowseViewModel(source, {}, CoroutineScope(job + Dispatchers.Unconfined))
            model.adoptPlaybackTarget(QuickPlayResult("series", "show", "episode", true, null))
            assertEquals("episode", model.state.value.videoId)
            assertEquals(0L, model.selectStream(stream)?.resumeMs)
        } finally { job.cancel() }
    }
    @Test fun recentSearchesOutliveTheViewModel() {
        val job = SupervisorJob()
        val saved = mutableListOf<String>()
        val store = object : RecentSearchStore {
            override fun load() = saved.toList()
            override fun save(searches: List<String>) { saved.clear(); saved += searches }
        }
        fun model() = BrowseViewModel(MutableStateFlow(CoreSnapshot()), {}, CoroutineScope(job + Dispatchers.Unconfined), recentStore = store)
        try {
            model().apply { search("Dune"); search("Severance") }
            assertEquals(listOf("Severance", "Dune"), model().state.value.recentSearches)
            model().clearRecentSearches()
            assertTrue(model().state.value.recentSearches.isEmpty())
        } finally { job.cancel() }
    }
}
