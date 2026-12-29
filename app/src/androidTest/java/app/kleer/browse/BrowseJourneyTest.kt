package app.kleer.browse

import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import app.kleer.addons.AddonRuntime
import app.kleer.core.*
import app.kleer.ui.KleerTheme
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.net.URL
import java.net.ServerSocket
import java.io.Closeable

/** Fixture journey; requires installed native libraries, device and the README fixture server. */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class BrowseJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val base get() = InstrumentationRegistry.getArguments().getString("fixtureBase") ?: "http://10.0.2.2:8765"
    @Test fun phoneCatalogEpisodeSourceJourney() = journey(false, false)
    @Test fun televisionCatalogEpisodeSourceJourneyWithDelayedAddonAndFailedInstall() = journey(true, true)

    private fun journey(television: Boolean, delayed: Boolean) = runBlocking {
        val core = AddonRuntime.core(ApplicationProvider.getApplicationContext()).await()
        val previouslyEnabled = core.state.value.addons.filter { it.enabled }.map { it.key }
        val originalKeys = core.state.value.addons.map { it.key }.toSet()
        val store = ViewModelStore()
        try {
            previouslyEnabled.forEach { core.dispatch(CoreCommand.SetAddonEnabled(it, false)) }
            core.dispatch(CoreCommand.InstallAddon("$base/catalog-addon/manifest.json"))
            core.dispatch(CoreCommand.InstallAddon("$base/comet/config-one/manifest.json"))
            if (delayed) {
                core.dispatch(CoreCommand.InstallAddon("$base/slow/comet/config-two/manifest.json"))
                core.dispatch(CoreCommand.InstallAddon("$base/broken/manifest.json"))
                assertTrue(core.state.value.errors.any { it.operation == CoreOperation.INSTALL })
                // Install a real local provider, then take it offline before requesting sources.
                OfflineStreamAddon().use { unavailable -> core.dispatch(CoreCommand.InstallAddon(unavailable.manifestUrl)) }

            }
            val catalog = core.state.value.addons.first { it.catalogs.any { c -> c.type == "series" && c.id == "featured" } }
            val firstRequest = fixtureRequests().size
            val model = BrowseViewModel(core)
            store.put("browse", model)
            var pane by mutableStateOf("catalog")
            var chosen: SelectedStream? = null
            compose.setContent {
                val inputMode = LocalInputModeManager.current
                LaunchedEffect(television) {
                    if (television) inputMode.requestInputMode(InputMode.Keyboard)
                }
                val state by model.state.collectAsState()
                KleerTheme(television) {
                    when (pane) {
                        // Opening a specific catalog switches the shell to Search. Home retains its original shelves.
                        "catalog" -> SearchScreen(state, model) { type, id -> model.openDetails(type, id); pane = "details" }
                        "details" -> DetailScreen(state, model, { pane = "catalog" }) { type, id -> model.openStreams(type, id); pane = "sources" }
                        else -> StreamPickerScreen(state, model, { pane = "details" }) { chosen = it }
                    }
                }
            }
            withContext(Dispatchers.Main) { model.openCatalog(catalog.key, "series", "featured", emptyMap()) }
            compose.waitUntil(15_000) { model.state.value.catalogRows.any { row -> row.items.any { it.id == "kitsu:123" } } }
            // Scroll to the result in the opened catalog before activating it.
            compose.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(hasContentDescription("Synthetic kitsu:123"))
            activate(compose.onNodeWithContentDescription("Synthetic kitsu:123").performScrollTo(), television)
            compose.waitUntil(15_000) { model.state.value.details?.id == "kitsu:123" }
            compose.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(hasText("S1 · E7 · Synthetic episode"))
            activate(compose.onNodeWithText("S1 · E7 · Synthetic episode"), television)
            compose.waitUntil(15_000) { model.state.value.streams.any { it.streams.size == 5 } }
            compose.onNodeWithText("Choose your source").assertExists()
            if (delayed) compose.waitUntil(15_000) { model.state.value.streams.any { it.error != null } }

            compose.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(hasText("Select Fixture Direct A"))
            activate(compose.onAllNodesWithText("Select Fixture Direct A").onFirst(), television)
            assertEquals("kitsu:123:7", chosen?.videoId)
            assertEquals("kitsu:123", chosen?.metaId)
            val requests = fixtureRequests().drop(firstRequest)
            assertTrue("Opaque episode ID must reach the configured provider without decoding", requests.any {
                it.jsonObject["path"]?.jsonPrimitive?.content == "/comet/config-one/stream/series/kitsu%3A123%3A7.json"
            })
            assertFalse(requests.any { request -> request.jsonObject["path"]?.jsonPrimitive?.content.orEmpty().let { it.startsWith("/playback/") || it.startsWith("/media/") } })
            // UI has selected a descriptor only; test intentionally never creates the player.
        } finally {
            compose.runOnIdle { store.clear() }
            core.state.value.addons.filter { it.key !in originalKeys }.forEach { core.dispatch(CoreCommand.RemoveAddon(it.key)) }
            previouslyEnabled.forEach { core.dispatch(CoreCommand.SetAddonEnabled(it, true)) }
        }
    }
    private class OfflineStreamAddon : Closeable {
        private val socket = ServerSocket(0)
        val manifestUrl = "http://127.0.0.1:${socket.localPort}/manifest.json"
        private val thread = Thread {
            try {
                while (!socket.isClosed) socket.accept().use { connection ->
                    val input = connection.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrEmpty()) { }
                    val body = """{"id":"org.kleer.fixture.offline","version":"1.0.0","name":"Offline fixture","resources":["stream"],"types":["series"],"idPrefixes":["kitsu:"],"catalogs":[]}""".toByteArray()
                    connection.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(body); flush()
                    }
                }
            } catch (_: java.io.IOException) { /* Closing the listener intentionally makes this addon unavailable. */ }
        }.apply { isDaemon = true; start() }
        override fun close() { socket.close(); thread.join(1000) }
    }
    private suspend fun fixtureRequests() = withContext(Dispatchers.IO) { Json.parseToJsonElement(URL("$base/__requests").readText()).jsonObject.getValue("requests").jsonArray }
    private fun activate(node: SemanticsNodeInteraction, television: Boolean) {
        if (television) {
            node.performSemanticsAction(SemanticsActions.RequestFocus)
            node.assertIsFocused()
            node.performKeyInput { pressKey(Key.DirectionCenter) }
        } else node.performClick()
    }
}
