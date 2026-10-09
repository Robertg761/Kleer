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
        override suspend fun ready() = withContext(NonCancellable) { result.await() }
        override fun cancel() { cancelled = true }
        override suspend fun close() { closed = true }
    }
    private inner class Services : ImportServices {
        val sessions = mutableListOf<Session>(); var registers = 0; var failStorage = false
        var savedSelection = selection(90_000)
        var registrationGate: CompletableDeferred<Unit>? = null
        var stopGate: CompletableDeferred<CoreCommandResult>? = null
        var reopens = 0
        override suspend fun readDocument(uri: String): ImportedSource = throw IllegalArgumentException()
        override suspend fun open(source: ImportedSource): ImportSession = Session().also { sessions += it }
        override suspend fun entries() = emptyList<ImportEntry>()
        override suspend fun register(source: ImportedSource, result: ImportResolution, file: ImportFile): SelectedStream? {
            registers++; registrationGate?.let { withContext(NonCancellable) { it.await() } }
            return if (failStorage) null else savedSelection
        }
        override suspend fun reopen(entry: ImportEntry): SelectedStream { reopens++; return savedSelection }
        override suspend fun awaitPlaybackStop() = stopGate?.await() ?: CoreCommandResult.Success
    }
    private fun resolved() = ImportResolution(hash, listOf(ImportFile(0, "small.mp4", 3), ImportFile(1, "large.mp4", 8)), 1)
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
}
