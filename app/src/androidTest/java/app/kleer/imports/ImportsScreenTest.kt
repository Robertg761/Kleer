package app.kleer.imports

import androidx.activity.ComponentActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.kleer.core.*
import app.kleer.ui.KleerTheme
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Real import state/Compose recovery; only metadata and durable-core boundaries are replaced. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class ImportsScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun remoteStartsOnTheMagnetFieldAfterLazyAttachment() = withImports(remote = true) { _, _ ->
        compose.onNodeWithContentDescription("Magnet link").assertIsDisplayed().assertIsFocused()
        compose.onNodeWithText("Back").assertIsNotFocused()
    }

    @Test fun waitingStatusAnnouncesRecoveryWithoutAnnouncingElapsedClockAndAllowsRetryChangeCancel() = withImports { controller, services ->
        click("Open")
        compose.waitUntil(5_000) { controller.state.value.metadataWaiting }
        scrollTo("Waiting for peers to share the video files…")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        val clock = compose.onNodeWithTag("import-elapsed").fetchSemanticsNode()
        assertFalse(clock.config.contains(SemanticsProperties.LiveRegion))
        click("Retry finding files")
        compose.waitUntil(5_000) { services.sessions.size == 2 && services.sessions.first().closed }
        compose.waitUntil(5_000) { controller.state.value.metadataWaiting }
        click("Change input")
        compose.waitUntil(5_000) { controller.state.value.phase == ImportPhase.INPUT && services.sessions.last().closed }
        compose.onNodeWithText("Magnet link").assertExists()
        compose.onNode(hasSetTextAction()).assertIsEnabled().assertIsFocused()
        click("Open")
        click("Cancel")
        compose.waitUntil(5_000) { controller.state.value.phase == ImportPhase.INPUT && services.sessions.last().closed }
        assertNull(controller.state.value.launch)
    }

    @Test fun capacityRecoveryShowsNamedConfirmationKeepsImportAndThenAllowsPlayAfterRemoval() = withImports { controller, services ->
        services.saved = (0 until 16).map { ImportEntry("saved-$it", "Saved video $it") }
        compose.runOnIdle { controller.refresh() }
        click("Open")
        compose.runOnIdle {
            services.sessions.single().result.complete(ImportResolution(
                "0123456789abcdef0123456789abcdef01234567", listOf(ImportFile(0, "Film.mp4", 1_500_000)), 0))
        }
        click("Play")
        compose.waitUntil(5_000) { controller.state.value.capacityReached }
        click("Manage saved imports")
        compose.onNodeWithText("Your imports").assertIsDisplayed()
        click("Remove Saved video 0")
        scrollTo("Remove saved import Saved video 0?").assertExists()
        assertEquals(16, services.saved.size)
        click("Keep import")
        assertEquals(16, services.saved.size)
        click("Remove Saved video 0")
        click("Remove saved import")
        compose.waitUntil(5_000) { controller.state.value.entries.size == 15 }
        click("Play")
        compose.waitUntil(5_000) { controller.state.value.launch != null }
        assertEquals(0, controller.state.value.selectedIndex)
    }

    /** Saved-import actions are icon buttons named by contentDescription; everything else is visible text. */
    private fun named(text: String) = hasText(text) or hasContentDescription(text)
    private fun scrollTo(text: String): SemanticsNodeInteraction {
        compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(named(text))
        return compose.onNode(named(text))
    }
    private fun click(text: String) = scrollTo(text).performClick()

    private fun withImports(remote: Boolean = false, test: (ImportController, Services) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val services = Services()
        // Keep the production tick so Espresso can observe idle gaps between Handler callbacks.
        val controller = ImportController(scope, services, metadataWaitMs = 0)
        compose.runOnUiThread { controller.pending(ImportInput.Magnet("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567")) }
        try {
            compose.setContent {
                val inputMode = LocalInputModeManager.current
                LaunchedEffect(remote) { if (remote) inputMode.requestInputMode(InputMode.Keyboard) }
                KleerTheme(remote) { ImportsScreen(controller, {}) }
            }
            test(controller, services)
        } finally { compose.runOnUiThread { controller.cancel(); scope.cancel() } }
    }

    private class Session : ImportSession {
        val result = CompletableDeferred<ImportResolution>()
        @Volatile var closed = false
        override suspend fun ready() = result.await()
        override fun cancel() { result.cancel() }
        override suspend fun close() { closed = true }
    }
    private class Services : ImportServices {
        val sessions = CopyOnWriteArrayList<Session>()
        var saved = emptyList<ImportEntry>()
        override suspend fun readDocument(uri: String): ImportedSource = error("Not a document fixture")
        override suspend fun open(source: ImportedSource) = Session().also(sessions::add)
        override suspend fun entries() = saved
        override suspend fun register(source: ImportedSource, result: ImportResolution, file: ImportFile): SelectedStream {
            if (saved.size >= 16) throw ImportCapacityException()
            return SelectedStream("other", "fixture", StreamDescriptor("private", JsonObject(emptyMap())), 0)
        }
        override suspend fun remove(id: String): CoreCommandResult {
            saved = saved.filterNot { it.id == id }
            return CoreCommandResult.Success
        }
        override suspend fun reopen(entry: ImportEntry): SelectedStream = error("Not a reopen fixture")
        override suspend fun awaitPlaybackStop() = CoreCommandResult.Success
    }
}
