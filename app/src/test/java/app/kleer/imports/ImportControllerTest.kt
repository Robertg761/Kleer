package app.kleer.imports

import app.kleer.core.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test

class ImportControllerTest {
    private val hash = "0123456789abcdef0123456789abcdef01234567"
    private fun input() = ImportInput.Magnet("magnet:?xt=urn:btih:$hash")
    private fun selection(position: Long = 0) = SelectedStream("other", "import-id", StreamDescriptor("private", JsonObject(emptyMap())), position, "import-id")
    private class Session : ImportSession {
        val result = CompletableDeferred<ImportResolution>()
        var cancelled = false; var closed = false
        var stalled = false
        var ignoreReadyCancellation = true
        override suspend fun ready() = if (ignoreReadyCancellation) withContext(NonCancellable) { result.await() } else result.await()
        override fun isStalled() = stalled
        override fun cancel() { cancelled = true }
        override suspend fun close() { closed = true }
    }
    private inner class Services : ImportServices {
        val sessions = mutableListOf<Session>(); var registers = 0; var failStorage = false; var failCapacity = false
        var ignoreReadyCancellation = true
        var savedSelection = selection(90_000)
        var registrationGate: CompletableDeferred<Unit>? = null
        var stopGate: CompletableDeferred<CoreCommandResult>? = null
        var reopens = 0
        var savedEntries = emptyList<ImportEntry>()
        var removals = mutableListOf<String>(); var failRemoval = false
        var entriesGate: CompletableDeferred<Unit>? = null
        var openGate: CompletableDeferred<Unit>? = null
        override suspend fun readDocument(uri: String): ImportedSource = throw IllegalArgumentException()
        override suspend fun open(source: ImportedSource): ImportSession {
            openGate?.await()
            return Session().also { it.ignoreReadyCancellation = ignoreReadyCancellation; sessions += it }
        }
        override suspend fun entries(): List<ImportEntry> { entriesGate?.let { withContext(NonCancellable) { it.await() } }; return savedEntries }
        override suspend fun register(source: ImportedSource, result: ImportResolution, file: ImportFile): SelectedStream? {
            registers++; registrationGate?.let { withContext(NonCancellable) { it.await() } }
            if (failCapacity) throw ImportCapacityException()
            return if (failStorage) null else savedSelection
        }
        override suspend fun remove(id: String): CoreCommandResult {
            removals += id
            if (failRemoval) return CoreCommandResult.Failure(CoreError(CoreOperation.STORAGE, "import-registry", CoreErrorCategory.STORAGE))
            savedEntries = savedEntries.filterNot { it.id == id }
            return CoreCommandResult.Success
        }
        override suspend fun reopen(entry: ImportEntry): SelectedStream { reopens++; return savedSelection }
        override suspend fun awaitPlaybackStop() = stopGate?.await() ?: CoreCommandResult.Success
    }
    private fun resolved() = ImportResolution(hash, listOf(ImportFile(0, "small.mp4", 3), ImportFile(1, "large.mp4", 8)), 1)
    @Test fun homeResumeResolvesSavedImportBeforeLaunchingItsResumePosition() = runBlocking<Unit> {
        val services = Services(); val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            services.savedEntries = listOf(ImportEntry("kleer-import:fixture", "Disc1/video.mp4"))
            val controller = ImportController(scope, services)
            controller.reopen("kleer-import:fixture"); yield()
            assertEquals(90_000L, controller.state.value.launch?.resumeMs)
            assertEquals(1, services.reopens)
            controller.reopen("kleer-import:missing"); yield()
            assertNull(controller.state.value.launch)
            assertNotNull(controller.state.value.message)
            assertEquals(1, services.reopens)
        } finally { scope.cancel() }
    }
    @Test fun canceledHomeResumeCannotLaunchAfterRegistryLookupFinishes() = runBlocking<Unit> {
        val services = Services(); val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            services.savedEntries = listOf(ImportEntry("kleer-import:fixture", "Video"))
            services.entriesGate = CompletableDeferred()
            val controller = ImportController(scope, services)
            controller.reopen("kleer-import:fixture")
            controller.cancel(); services.entriesGate!!.complete(Unit); yield()
            assertNull(controller.state.value.launch)
            assertEquals(0, services.reopens)
        } finally { scope.cancel() }
    }
    @Test fun pendingDoesNotFetchAndExplicitOpenShowsNativeChoicesOnlyAfterClose() = runBlocking<Unit> {
        val services = Services(); val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = ImportController(scope, services); controller.pending(input())
            assertTrue(services.sessions.isEmpty()); controller.open(); assertEquals(1, services.sessions.size)
            services.sessions.single().result.complete(resolved()); yield()
            assertTrue(services.sessions.single().closed)
            assertEquals(ImportPhase.CHOOSING, controller.state.value.phase)
            assertEquals(1, controller.state.value.selectedIndex)
        } finally { scope.cancel() }
    }
    @Test fun cancelledLateMetadataCannotReplaceNewInputOrLaunchPlayer() = runBlocking<Unit> {
        val services = Services(); val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = ImportController(scope, services); controller.pending(input()); controller.open()
            val old = services.sessions.single(); controller.cancel()
            assertTrue(old.cancelled)
            controller.pending(ImportInput.Magnet("new draft")); old.result.complete(resolved()); yield()
            assertTrue(old.closed); assertEquals(ImportPhase.INPUT, controller.state.value.phase)
            assertEquals("new draft", (controller.state.value.input as ImportInput.Magnet).value)
            assertNull(controller.state.value.launch); assertEquals(0, services.registers)
        } finally { scope.cancel() }
    }
    @Test fun failedRegistrationRetriesSameResolvedFileAndCancelledLateSaveCannotLaunch() = runBlocking<Unit> {
        val services = Services(); val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = ImportController(scope, services); controller.pending(input()); controller.open()
            services.sessions.single().result.complete(resolved()); yield(); controller.choose(0)
            services.failStorage = true; controller.play(); yield()
            assertEquals(ImportPhase.CHOOSING, controller.state.value.phase); assertNull(controller.state.value.launch)
            assertEquals(0, controller.state.value.selectedIndex)
            services.failStorage = false; services.registrationGate = CompletableDeferred(); controller.play()
            controller.cancel(); services.registrationGate!!.complete(Unit); yield()
            assertNull(controller.state.value.launch); assertEquals(2, services.registers)
        } finally { scope.cancel() }
    }
    @Test fun aRefusedTorrentSaysWhyAndOtherFailuresStayGeneric() = runBlocking<Unit> {
        val services = Services(); val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = ImportController(scope, services); controller.pending(input()); controller.open()
            services.sessions.single().result.completeExceptionally(ImportRefusedException("Blu-ray folder without a main clip")); yield()
            assertEquals(ImportPhase.FAILED, controller.state.value.phase)
            assertEquals("Blu-ray folder without a main clip", controller.state.value.message)
            controller.open()
            services.sessions.last().result.completeExceptionally(java.io.IOException("native detail")); yield()
            assertEquals("This torrent could not be opened. Check the input and try again.", controller.state.value.message)
        } finally { scope.cancel() }
    }
    @Test fun malformedInputNeverOpensAndReopenPreservesNinetySecondResume() = runBlocking<Unit> {
        val services = Services(); val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = ImportController(scope, services); controller.pending(ImportInput.Magnet("https://x/video.torrent")); controller.open(); yield()
            assertEquals(ImportPhase.FAILED, controller.state.value.phase); assertTrue(services.sessions.isEmpty())
            val entry = ImportEntry("import-id", "Saved"); controller.reopen(entry); yield()
            val first = requireNotNull(controller.state.value.launch); assertEquals(90_000L, first.resumeMs)
            assertTrue(controller.consumeLaunch(first)); assertFalse(controller.consumeLaunch(first))
            controller.returned(); services.savedSelection = selection(92_000); controller.reopen(entry); yield()
            assertEquals(92_000L, controller.state.value.launch?.resumeMs)
        } finally { scope.cancel() }
    }
    @Test fun completedReturnUsesNativeRestartPositionAndLaterNativeHistory() = runBlocking<Unit> {
        val services = Services(); val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = ImportController(scope, services)
            val entry = ImportEntry("import-id", "Saved")
            controller.reopen(entry); yield()
            assertTrue(controller.consumeLaunch(requireNotNull(controller.state.value.launch)))
            controller.returned()
            services.savedSelection = selection(0)
            controller.reopen(entry); yield()
            assertEquals(0L, controller.state.value.launch?.resumeMs)
            controller.cancel()
            services.savedSelection = selection(32_000)
            controller.reopen(entry); yield()
            assertEquals(32_000L, controller.state.value.launch?.resumeMs)
        } finally { scope.cancel() }
    }
    @Test fun reopenWaitsForFinalCoreStopAndDoesNotSelectAfterFailure() = runBlocking<Unit> {
        val services = Services(); val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = ImportController(scope, services)
            val entry = ImportEntry("import-id", "Saved")
            services.stopGate = CompletableDeferred()
            controller.reopen(entry); yield()
            assertEquals(0, services.reopens)
            assertNull(controller.state.value.launch)
            services.stopGate!!.complete(CoreCommandResult.Failure(CoreError(CoreOperation.PLAYBACK, "stop", CoreErrorCategory.UNAVAILABLE)))
            yield()
            assertEquals(0, services.reopens)
            assertNotNull(controller.state.value.message)
            services.stopGate = CompletableDeferred(CoreCommandResult.Success)
            services.savedSelection = selection(92_000)
            controller.reopen(entry); yield()
            assertEquals(1, services.reopens)
            assertEquals(92_000L, controller.state.value.launch?.resumeMs)
        } finally { scope.cancel() }
    }
    @Test fun capacityFailureOffersRemovalAndConfirmedRemovalUpdatesSavedList() = runBlocking<Unit> {
        val services = Services(); val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val saved = ImportEntry("kleer-import:saved", "Saved video")
            services.savedEntries = listOf(saved)
            val controller = ImportController(scope, services)
            controller.refresh(); yield(); controller.pending(input()); controller.open()
            services.sessions.single().result.complete(resolved()); yield()
            services.failCapacity = true; controller.play(); yield()
            assertEquals(ImportPhase.CHOOSING, controller.state.value.phase)
            assertTrue(controller.state.value.message!!.contains("16"))
            assertEquals(saved.id, controller.state.value.entries.single().id)
            controller.requestRemoval(saved)
            assertEquals(saved.id, controller.state.value.removalCandidate?.id)
            assertTrue(services.removals.isEmpty())
            controller.confirmRemoval(); yield()
            assertEquals(listOf(saved.id), services.removals)
            assertTrue(controller.state.value.entries.isEmpty())
            assertNull(controller.state.value.removalCandidate)
            assertEquals(ImportPhase.CHOOSING, controller.state.value.phase)
            assertEquals(1, controller.state.value.selectedIndex)
            services.failCapacity = false; controller.play(); yield()
            assertSame(services.savedSelection, controller.state.value.launch)
        } finally { scope.cancel() }
    }
    @Test fun failedRemovalRetainsImportAndAllowsConfirmationRetry() = runBlocking<Unit> {
        val services = Services(); val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val saved = ImportEntry("kleer-import:saved", "Saved video")
            services.savedEntries = listOf(saved); services.failRemoval = true
            val controller = ImportController(scope, services); controller.refresh(); yield()
            controller.requestRemoval(saved); controller.confirmRemoval(); yield()
            assertEquals(saved.id, controller.state.value.entries.single().id)
            assertEquals(saved.id, controller.state.value.removalCandidate?.id)
            assertNotNull(controller.state.value.message)
            services.failRemoval = false; controller.confirmRemoval(); yield()
            assertTrue(controller.state.value.entries.isEmpty())
        } finally { scope.cancel() }
    }
    @Test fun stalledMetadataShowsElapsedRecoveryThenTimesOutAndCanRetry() = runBlocking<Unit> {
        val services = Services(); val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var now = 0L
        try {
            services.ignoreReadyCancellation = false
            val controller = ImportController(scope, services, clockMillis = { now }, metadataWaitMs = 100,
                metadataTimeoutMs = 80, metadataTickMs = 5)
            controller.pending(input()); controller.open()
            val old = services.sessions.single(); old.stalled = true
            now = 16_000
            delay(20)
            assertTrue(controller.state.value.metadataWaiting)
            assertEquals(16, controller.state.value.metadataElapsedSeconds)
            delay(100)
            assertEquals(ImportPhase.FAILED, controller.state.value.phase)
            assertTrue(old.closed)
            controller.open()
            assertEquals(2, services.sessions.size)
            assertEquals(ImportPhase.RESOLVING, controller.state.value.phase)
        } finally { scope.cancel() }
    }
    @Test fun sessionStartupIsBoundedByMetadataTimeoutAndRetryUsesFreshSession() = runBlocking<Unit> {
        val services = Services(); val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            services.openGate = CompletableDeferred()
            services.ignoreReadyCancellation = false
            val controller = ImportController(scope, services, metadataTimeoutMs = 50, metadataTickMs = 5)
            controller.pending(input()); controller.open()
            delay(100)
            assertEquals(ImportPhase.FAILED, controller.state.value.phase)
            assertNotNull(controller.state.value.message)
            assertTrue(services.sessions.isEmpty())
            services.openGate = null
            controller.open()
            services.sessions.single().result.complete(resolved()); yield()
            assertEquals(ImportPhase.CHOOSING, controller.state.value.phase)
            assertNull(controller.state.value.message)
        } finally { scope.cancel() }
    }
    @Test fun partialRemovalFailureRetainsConfirmationSoRetryFinishesHistoryCleanup() = runBlocking<Unit> {
        val services = Services(); val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val saved = ImportEntry("kleer-import:saved", "Saved video")
            services.savedEntries = listOf(saved)
            val controller = ImportController(scope, services); controller.refresh(); yield()
            controller.requestRemoval(saved)
            // A facade failure can happen after the registry write has removed provenance.
            services.savedEntries = emptyList(); services.failRemoval = true
            controller.confirmRemoval(); yield()
            assertEquals(saved.id, controller.state.value.removalCandidate?.id)
            assertEquals(saved.id, controller.state.value.entries.single().id)
            services.failRemoval = false; controller.confirmRemoval(); yield()
            assertEquals(listOf(saved.id, saved.id), services.removals)
            assertNull(controller.state.value.removalCandidate)
            assertTrue(controller.state.value.entries.isEmpty())
        } finally { scope.cancel() }
    }
}
