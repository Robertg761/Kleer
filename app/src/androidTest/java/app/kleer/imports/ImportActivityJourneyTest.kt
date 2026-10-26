package app.kleer.imports

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.FileObserver
import android.os.Looper
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import app.kleer.MainActivity
import app.kleer.addons.AddonRuntime
import app.kleer.core.*
import app.kleer.playback.*
import app.kleer.playback.torrent.TorrentSessionCoordinator
import app.kleer.testfixture.LocalTorrentFixture
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Fresh disposable target/test packages. Real Activity/Compose/provider/native/core; no rendered-frame claim. */
@OptIn(ExperimentalTestApi::class)
class ImportActivityJourneyTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val resolver get() = context.contentResolver
    private val provider = Uri.parse("content://${ImportFixtureProvider.AUTHORITY}")

    @Test fun coldDocumentWarmIntentsAndRecreationRequireExplicitOpenAndReleaseMetadata() = runBlocking {
        withFixture { fixture, core, watcher ->
            val document = put(fixture.metadata)
            try {
                MonitoredActivity(viewDocument(document)).use { scenario ->
                    awaitImports()
                    val controller = owner(scenario)
                    assertPending(controller, watcher, core)
                    assertEquals(0, reads(document)); assertConsumed(scenario)
                    scenario.recreate(); awaitImports()
                    assertSame(controller, owner(scenario))
                    assertEquals(document.toString(), (controller.state.value.input as ImportInput.Document).uri)
                    assertEquals(0, reads(document)); assertEquals(0, watcher.count)

                    val beforeWarm = controller.state.value.input
                    var current: MainActivity? = null
                    scenario.onActivity { current = it; it.startActivity(sendDocument(document)) }
                    awaitImport("warm-document-input-delivered", controller, core, watcher) { controller.state.value.input !== beforeWarm }
                    scenario.onActivity { assertSame("Warm singleTop must reuse the Activity", current, it) }
                    assertConsumed(scenario); assertEquals(0, reads(document)); assertEquals(0, watcher.count)
                    click("Open")
                    awaitChoices(controller)
                    LocalTorrentFixture.await { watcher.count == 1 }
                    assertEquals(1, reads(document)); assertResolved(controller, fixture)
                    assertTrue(watcher.empty())
                    assertEquals(PlaybackPhase.IDLE, runtime(core).state.value.phase)
                    assertTrue(core.importedMedia().isEmpty())
                    scenario.recreate(); awaitImports()
                    assertSame(controller, owner(scenario)); assertEquals(ImportPhase.CHOOSING, controller.state.value.phase)
                    assertResolved(controller, fixture)
                    compose.onNodeWithText("Choose a file").assertExists()
                    assertEquals(1, reads(document)); assertEquals(1, watcher.count); assertTrue(watcher.empty())

                    // Real warm magnet entry replaces the prior choices but remains pending until Open.
                    val prior = controller.state.value.input
                    val warmMagnet = viewMagnet(fixture)
                    scenario.onActivity { it.startActivity(warmMagnet) }
                    awaitImport("warm-magnet-input-delivered", controller, core, watcher) { controller.state.value.input !== prior && controller.state.value.input is ImportInput.Magnet }
                    assertEquals(ImportPhase.INPUT, controller.state.value.phase)
                    assertConsumed(scenario); assertEquals(1, watcher.count)
                    assertEquals(0, fixture.announces.get())
                    click("Open"); awaitChoices(controller)
                    LocalTorrentFixture.await { watcher.count == 2 }
                    assertResolved(controller, fixture)
                    assertTrue(fixture.announces.get() > 0); assertTrue(watcher.empty())
                    click("Cancel")
                    assertEquals(ImportPhase.INPUT, controller.state.value.phase)
                    assertTrue(core.importedMedia().isEmpty())
                    assertEquals(PlaybackPhase.IDLE, runtime(core).state.value.phase)
                }
            } finally { remove(document) }
        }
    }

    @Test fun coldMagnetCancelDuringMetadataAndLateTrackerResponseCannotOpenPlayer() = runBlocking {
        withFixture { fixture, core, watcher ->
            val gate = TrackerGate(fixture.server.dispatcher)
            fixture.server.dispatcher = gate
            val document = put(fixture.metadata)
            try {
                MonitoredActivity(viewMagnet(fixture)).use { scenario ->
                    awaitImports()
                    val controller = owner(scenario)
                    assertPending(controller, watcher, core); assertConsumed(scenario)
                    click("Open")
                    assertTrue("Real native tracker request required", withContext(Dispatchers.IO) { gate.entered.await(30, TimeUnit.SECONDS) })
                    assertEquals(ImportPhase.RESOLVING, controller.state.value.phase)
                    compose.onNode(hasText("Finding files…") or hasText("Waiting for peers to share the video files…"))
                        .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
                    LocalTorrentFixture.await { watcher.count == 1 }
                    scenario.recreate(); awaitImports()
                    assertSame(controller, owner(scenario)); assertEquals(ImportPhase.RESOLVING, controller.state.value.phase)
                    assertEquals(1, watcher.count)
                    click("Cancel")
                    LocalTorrentFixture.await(15_000) { watcher.empty() }
                    assertEquals(ImportPhase.INPUT, controller.state.value.phase)
                    gate.release.countDown() // Real delayed response is released only after actual native cache teardown.
                    delay(2_000)
                    assertEquals(ImportPhase.INPUT, controller.state.value.phase)
                    assertNull(controller.state.value.launch); assertFalse(controller.hasPlayback)
                    assertEquals(PlaybackPhase.IDLE, runtime(core).state.value.phase)
                    assertTrue(core.importedMedia().isEmpty()); assertEquals(1, watcher.count); assertTrue(watcher.empty())
                    compose.onNodeWithText("Choose a file").assertDoesNotExist()

                    // A new real content import still works; the old tracker cannot overwrite its generation.
                    val before = controller.state.value.input
                    scenario.onActivity { it.startActivity(sendDocument(document)) }
                    awaitImport("post-cancel-document-input-delivered", controller, core, watcher) { controller.state.value.input !== before && controller.state.value.input is ImportInput.Document }
                    assertEquals(0, reads(document)); assertConsumed(scenario)
                    click("Open"); awaitChoices(controller)
                    LocalTorrentFixture.await { watcher.count == 2 }
                    assertEquals(1, reads(document)); assertResolved(controller, fixture)
                    assertFalse(controller.hasPlayback); assertTrue(watcher.empty())
                }
            } finally { gate.release.countDown(); remove(document) }
        }
    }

    @Test fun registeredImportReturnsToImportsAndReopenReadsActualCoreHistory() = runBlocking {
        withFixture { fixture, core, watcher ->
            MonitoredActivity(viewMagnet(fixture)).use { scenario ->
                awaitImports(); val controller = owner(scenario)
                click("Open"); awaitChoices(controller); assertResolved(controller, fixture)
                assertTrue(watcher.empty())
                importProbe("before-first-Play", controller, core, watcher)
                click("Play")
                importProbe("after-first-Play", controller, core, watcher)
                awaitImport("first-Play-consumed", controller, core, watcher) { controller.hasPlayback }
                val player = runtime(core)
                awaitImport("first-playback-session-created", controller, core, watcher) { watcher.count >= 2 }
                assertNotEquals(PlaybackFailure.CORE_STARTUP, player.state.value.failure)
                var registered: ImportedMedia? = null
                try {
                    withTimeout(15_000) {
                        while (registered == null) { registered = core.importedMedia().singleOrNull(); delay(50) }
                    }
                } catch (timeout: TimeoutCancellationException) {
                    timeout.addSuppressed(AssertionError(importProbe("registered-import-timeout", controller, core, watcher)))
                    throw timeout
                }
                val media = requireNotNull(registered)
                assertEquals(fixture.hash, media.infoHash); assertEquals(0, media.fileIndex)
                assertEquals(magnet(fixture), (media.source as ImportedSource.Magnet).uri)
                // Back exercises the real product route even if the VM codec fails. No decoding assertion here.
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                awaitImports()
                assertFalse(controller.hasPlayback)
                assertEquals(CoreCommandResult.Success, player.awaitStopped())
                awaitImport("first-playback-session-released", controller, core, watcher) { watcher.empty() }
                scrollTo("Your imports")

                // Explicit history fixture setup through real acknowledged native core commands.
                // This is NOT a claim that a decoder played 90 seconds or reached normal completion.
                val initial = core.selectImported(media)
                assertEquals(CoreCommandResult.Success, core.dispatchWithResult(CoreCommand.StartPlayback(initial, initial.metaId!!)))
                assertEquals(CoreCommandResult.Success, core.dispatchWithResult(CoreCommand.ReportPlayback(90_000, 125_000, paused = true)))
                assertEquals(CoreCommandResult.Success, core.dispatchWithResult(CoreCommand.StopPlayback))
                assertEquals(90_000L, core.selectImported(media).resumeMs)
                scenario.recreate(); awaitImports()
                assertSame(controller, owner(scenario))
                importProbe("before-reopen", controller, core, watcher)
                click("Open ${media.name}")
                awaitImport("reopen-consumed", controller, core, watcher) { controller.hasPlayback }
                awaitImport("reopen-session-and-resume-position", controller, core, watcher) {
                    watcher.count >= 3 && player.state.value.phase != PlaybackPhase.IDLE && player.state.value.positionMs >= 90_000
                }
                assertNotEquals(PlaybackFailure.CORE_STARTUP, player.state.value.failure)
                assertNotNull(core.selectImported(media).importedMedia)
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                awaitImports(); assertFalse(controller.hasPlayback)
                assertEquals(CoreCommandResult.Success, player.awaitStopped())
                awaitImport("reopen-playback-session-released", controller, core, watcher) { watcher.empty() }
                scrollTo("Your imports")
                click("Remove ${media.name}")
                scrollTo("Remove saved import ${media.name}?")
                click("Keep import")
                assertEquals(media.id, core.importedMedia().single().id)
                click("Remove ${media.name}")
                click("Remove saved import")
                awaitImport("saved-import-removed", controller, core, watcher) {
                    controller.state.value.entries.none { it.id == media.id }
                }
                assertTrue(core.importedMedia().isEmpty())
                compose.onNode(named("Open ${media.name}")).assertDoesNotExist()
            }
        }
    }

    /** Diagnostic-only: deadlines, UI actions and success predicates stay unchanged. */
    private suspend fun awaitImport(label: String, controller: ImportController, core: CoreFacade,
        watcher: SessionDirectories, condition: () -> Boolean) {
        importProbe("$label-start", controller, core, watcher)
        try {
            // These predicates can depend on recomposition/LaunchedEffect. Real delay alone
            // cannot advance Compose's controlled frame clock, even with autoAdvance enabled.
            compose.waitUntil(30_000) { condition() }
        } catch (timeout: ComposeTimeoutException) {
            timeout.addSuppressed(AssertionError(importProbe("$label-timeout", controller, core, watcher)))
            throw timeout
        }
        importProbe("$label-complete", controller, core, watcher)
    }
    private fun importProbe(label: String, controller: ImportController, core: CoreFacade,
        watcher: SessionDirectories): String {
        val imports = controller.state.value
        val player = runtime(core).state.value
        val snapshot = core.state.value
        // No URI, hash, file name, input, raw failure message or core request identity is logged.
        val diagnostic = "stage=$label import=${imports.phase} files=${imports.files.size} " +
            "selected=${imports.selectedIndex != null} entries=${imports.entries.size} " +
            "message=${imports.message != null} launch=${imports.launch != null} hasPlayback=${controller.hasPlayback} " +
            "player=${player.phase} source=${player.sourceStatus} failure=${player.failure} " +
            "position=${player.positionMs} duration=${player.durationMs} " +
            "library=${snapshot.library.size} errors=${snapshot.errors.take(4).map { it.category }} " +
            "sessionCreates=${watcher.count} sessionsEmpty=${watcher.empty()}"
        android.util.Log.i("ImportJourneyProbe", diagnostic)
        return diagnostic
    }

    private suspend fun withFixture(block: suspend (LocalTorrentFixture, CoreFacade, SessionDirectories) -> Unit) {
        require(context.packageName == ImportFixtureProvider.TARGET)
        val core = AddonRuntime.core(context).await()
        assertTrue("Use a fresh disposable target package; existing imports must not be touched", core.importedMedia().isEmpty())
        val fixture = LocalTorrentFixture(context, instrumentation.context.assets.open("torrent-journey/test-pattern.mp4").use { it.readBytes() })
        val root = File(context.cacheDir, "torrent-playback").apply { mkdirs() }
        assertTrue("No existing native owner may be disturbed", root.listFiles().orEmpty().isEmpty())
        val watcher = SessionDirectories(root)
        watcher.startWatching()
        try { fixture.start(); block(fixture, core, watcher) }
        finally {
            try {
                withContext(NonCancellable) {
                    try {
                        withContext(Dispatchers.Main) { runtime(core).stop() }
                        runtime(core).awaitStopped()
                    } finally {
                        try {
                            TorrentSessionCoordinator.shared.closeCurrent() // Tests assert teardown before this safety close.
                        } finally { fixture.close() }
                    }
                }
            } finally { watcher.stopWatching() }
        }
    }
    private fun runtime(core: CoreFacade): PlaybackController {
        if (Looper.myLooper() == Looper.getMainLooper()) return PlaybackRuntime.controller(context, core)
        lateinit var result: PlaybackController
        instrumentation.runOnMainSync { result = PlaybackRuntime.controller(context, core) }
        return result
    }
    private fun owner(scenario: MonitoredActivity): ImportController {
        lateinit var result: ImportController
        scenario.onActivity { result = ViewModelProvider(it)[ImportsViewModel::class.java].controller }
        return result
    }
    private fun awaitImports() = compose.waitUntil(30_000) {
        try { scrollTo("Open torrent"); true } catch (_: AssertionError) { false }
    }
    /** Saved-import actions are icon buttons named by contentDescription; everything else is visible text. */
    private fun named(label: String) = hasText(label) or hasContentDescription(label)
    private fun scrollTo(label: String) {
        compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(named(label))
        compose.onNode(named(label)).assertExists()
    }
    private fun click(label: String) { scrollTo(label); compose.onNode(named(label)).performClick() }
    private suspend fun awaitChoices(controller: ImportController) {
        LocalTorrentFixture.await(45_000) { assertNotEquals(ImportPhase.FAILED, controller.state.value.phase); controller.state.value.phase == ImportPhase.CHOOSING }
        scrollTo("Choose a file")
    }
    private suspend fun assertPending(controller: ImportController, watcher: SessionDirectories, core: CoreFacade) {
        assertEquals(ImportPhase.INPUT, controller.state.value.phase); assertNotNull(controller.state.value.input)
        assertEquals(0, watcher.count); assertTrue(watcher.empty()); assertTrue(core.importedMedia().isEmpty())
        assertEquals(PlaybackPhase.IDLE, runtime(core).state.value.phase)
    }
    private fun assertResolved(controller: ImportController, fixture: LocalTorrentFixture) {
        assertEquals(1, controller.state.value.files.size)
        val file = controller.state.value.files.single()
        assertEquals(0, file.index); assertEquals(0, controller.state.value.selectedIndex)
        assertEquals("controlled-eof.mp4", file.name); assertEquals(fixture.media.size.toLong(), file.size)
    }
    private fun assertConsumed(scenario: MonitoredActivity) = scenario.onActivity {
        assertNull(it.intent.data); assertNull(it.intent.clipData)
        assertFalse(it.intent.hasExtra(Intent.EXTRA_TEXT)); assertFalse(it.intent.hasExtra(Intent.EXTRA_STREAM))
    }
    private fun baseIntent(action: String) = Intent(context, MainActivity::class.java).setAction(action)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    private fun viewDocument(uri: Uri) = baseIntent(Intent.ACTION_VIEW).setDataAndType(uri, ImportIntentInput.MIME)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = ClipData.newRawUri("Generated torrent", uri) }
    private fun sendDocument(uri: Uri) = baseIntent(Intent.ACTION_SEND).setType(ImportIntentInput.MIME)
        .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        .apply { clipData = ClipData.newRawUri("Generated torrent", uri) }
    private fun magnet(fixture: LocalTorrentFixture) = "magnet:?xt=urn:btih:${fixture.hash}&tr=${URLEncoder.encode(fixture.trackerUrl, "UTF-8")}"
    private fun viewMagnet(fixture: LocalTorrentFixture) = baseIntent(Intent.ACTION_VIEW).setData(Uri.parse(magnet(fixture)))
    private fun put(bytes: ByteArray): Uri {
        assertEquals("Target must not have generic fixture read permission", PackageManager.PERMISSION_DENIED,
            context.checkSelfPermission("app.kleer.test.permission.READ_IMPORT_FIXTURE"))
        val uri = Uri.parse(requireNotNull(resolver.call(provider, "put", null,
            Bundle().apply { putByteArray("bytes", bytes) })).getString("uri")!!)
        try {
            assertReadGrant(uri, PackageManager.PERMISSION_GRANTED, "put must grant the exact fixture URI")
            return uri
        } catch (failure: Throwable) {
            try { remove(uri) } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }
    private fun reads(uri: Uri) = requireNotNull(resolver.call(provider, "reads", uri.lastPathSegment, null)).getInt("reads")
    private fun remove(uri: Uri) {
        resolver.call(provider, "remove", uri.toString(), null)
        assertReadGrant(uri, PackageManager.PERMISSION_DENIED, "remove must revoke the exact fixture URI")
    }
    private fun assertReadGrant(uri: Uri, expected: Int, message: String) {
        // checkUriPermission checks the explicit URI grant; checkCallingUriPermission would
        // deliberately deny a same-process caller and is only correct inside the provider.
        assertEquals(message, expected, context.checkUriPermission(uri, android.os.Process.myPid(),
            android.os.Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }
    /**
     * MainActivity clears consumed Intent data, so ActivityScenario's Intent matcher loses
     * lifecycle events at PRE_ON_CREATE. Match the real class as AddonInstallTest does,
     * and observe framework lifecycle callbacks to retain genuine recreate() semantics.
     */
    private inner class MonitoredActivity(launch: Intent) : AutoCloseable {
        private val application = context.applicationContext as Application
        private val stages = ConcurrentHashMap<MainActivity, Stage>()
        private val created = ConcurrentHashMap.newKeySet<MainActivity>()
        private val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        private var registered = false
        @Volatile private var closing = false
        private var current: MainActivity? = null
        private val lifecycle = object : Application.ActivityLifecycleCallbacks {
            private fun record(activity: Activity, stage: Stage) {
                if (activity is MainActivity) stages[activity] = stage
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (activity is MainActivity) created.add(activity)
                record(activity, Stage.CREATED)
                if (closing && activity is MainActivity) activity.finish()
            }
            override fun onActivityStarted(activity: Activity) = record(activity, Stage.STARTED)
            override fun onActivityResumed(activity: Activity) = record(activity, Stage.RESUMED)
            override fun onActivityPaused(activity: Activity) = record(activity, Stage.PAUSED)
            override fun onActivityStopped(activity: Activity) = record(activity, Stage.STOPPED)
            override fun onActivityDestroyed(activity: Activity) = record(activity, Stage.DESTROYED)
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        }
        init {
            try {
                instrumentation.runOnMainSync {
                    application.registerActivityLifecycleCallbacks(lifecycle)
                    registered = true
                }
                // Force a genuinely new Activity while preserving the actual private URI/extras.
                val cold = Intent(launch).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    .apply { removeFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP) }
                context.startActivity(cold)
                val launched = instrumentation.waitForMonitorWithTimeout(monitor, 30_000) as? MainActivity
                assertNotNull("Cold input must launch the real MainActivity", launched)
                current = requireNotNull(launched)
                waitFor("Cold Activity must reach RESUMED") { launched in created && stages[launched] == Stage.RESUMED }
            } catch (failure: Throwable) {
                try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }
        fun onActivity(action: (MainActivity) -> Unit) {
            waitFor("MainActivity must be resumed before callback") { current?.let { stages[it] == Stage.RESUMED } == true }
            instrumentation.runOnMainSync {
                val activity = requireNotNull(current)
                check(stages[activity] == Stage.RESUMED) { "MainActivity is not resumed" }
                action(activity)
            }
        }
        fun recreate() {
            val previous = requireNotNull(current)
            onActivity { it.recreate() }
            var replacement: MainActivity? = null
            waitFor("Real recreation must destroy old Activity and resume a distinct instance") {
                replacement = stages.entries.firstOrNull { (activity, stage) -> activity !== previous && activity in created && stage == Stage.RESUMED }?.key
                stages[previous] == Stage.DESTROYED && replacement != null
            }
            current = requireNotNull(replacement)
            assertNotSame(previous, current)
            // Existing test assertions verify that this new Activity retains the same ViewModel.
        }
        override fun close() {
            closing = true
            try {
                instrumentation.waitForIdleSync()
                instrumentation.runOnMainSync {
                    (created.toList() + listOfNotNull(current)).distinct().forEach {
                        if (!it.isDestroyed && !it.isFinishing) it.finish()
                    }
                }
                waitFor("Every monitored MainActivity must be destroyed after finish") {
                    created.all { stages[it] == Stage.DESTROYED }
                }
            } finally {
                try {
                    if (registered) instrumentation.runOnMainSync {
                        application.unregisterActivityLifecycleCallbacks(lifecycle)
                        registered = false
                    }
                } finally { instrumentation.removeMonitor(monitor) }
            }
        }
        private fun waitFor(message: String, predicate: () -> Boolean) {
            check(Looper.myLooper() != Looper.getMainLooper())
            val deadline = SystemClock.uptimeMillis() + 30_000
            while (!predicate() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(25)
            assertTrue(message, predicate())
        }
    }
    private enum class Stage { CREATED, STARTED, RESUMED, PAUSED, STOPPED, DESTROYED }

    private class TrackerGate(private val delegate: Dispatcher) : Dispatcher() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        override fun dispatch(request: RecordedRequest): MockResponse {
            if (request.requestUrl?.encodedPath == "/announce") {
                entered.countDown()
                if (!release.await(60, TimeUnit.SECONDS)) return MockResponse().setResponseCode(503)
            }
            return delegate.dispatch(request)
        }
    }
    @Suppress("DEPRECATION")
    private class SessionDirectories(private val root: File) : FileObserver(root.absolutePath, FileObserver.CREATE or FileObserver.MOVED_TO) {
        private val names = ConcurrentHashMap.newKeySet<String>()
        val count get() = names.size
        fun empty() = root.listFiles().orEmpty().isEmpty()
        override fun onEvent(event: Int, path: String?) { if (path?.startsWith("session-") == true) names.add(path) }
    }
}
