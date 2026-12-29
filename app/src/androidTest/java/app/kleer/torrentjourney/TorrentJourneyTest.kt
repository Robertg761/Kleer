package app.kleer.torrentjourney

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import androidx.test.platform.app.InstrumentationRegistry
import app.kleer.addons.*
import app.kleer.browse.*
import app.kleer.core.*
import app.kleer.playback.*
import app.kleer.playback.torrent.TorrentSessionCoordinator
import app.kleer.testfixture.LocalTorrentFixture
import app.kleer.ui.*
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Run one mode-specific method on its matching clean phone/TV device; never waive frame assertions. */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class TorrentJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    @Test fun phoneAddonTorrentSeekDirectTorrentAndStopRendersRealFrames() = journey(false)
    @Test fun televisionAddonTorrentSeekDirectTorrentAndStopRendersRealFrames() = journey(true)

    private fun journey(television: Boolean) = runBlocking {
        assertEquals("Runner must select the matching actual device UI mode", if (television) Configuration.UI_MODE_TYPE_TELEVISION else Configuration.UI_MODE_TYPE_NORMAL,
            context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK)
        val cache = File(context.cacheDir, "torrent-playback")
        assertTrue("Journey requires no preexisting torrent owners", cache.listFiles().orEmpty().isEmpty())
        val fixture = LocalTorrentFixture(context, instrumentation.context.assets.open("torrent-journey/test-pattern.mp4").use { it.readBytes() })
        val core = AddonRuntime.core(context).await()
        val originalAddons = core.state.value.addons.map { it.key }.toSet()
        val enabled = core.state.value.addons.filter { it.enabled }.map { it.key }
        val store = ViewModelStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val rendered = AtomicInteger()
        val engineInstances = AtomicInteger()
        var pane by mutableStateOf("catalog")
        var native: androidx.media3.exoplayer.ExoPlayer? = null
        var selected: SelectedStream? = null
        var sourceReturnPosition = 0L
        lateinit var model: BrowseViewModel
        lateinit var player: PlaybackController
        var playerCreated = false
        try {
            fixture.start()
            enabled.forEach { assertEquals(CoreCommandResult.Success, core.dispatchWithResult(CoreCommand.SetAddonEnabled(it, false))) }
            val installer = AddonController(core)
            val preview = requireNotNull(installer.preview(InstallLinkParser().parse(fixture.manifestUrl)))
            installer.install(preview)
            LocalTorrentFixture.await { core.state.value.addons.any { it.manifestId == fixture.addonId && it.enabled } }
            val addon = core.state.value.addons.single { it.manifestId == fixture.addonId }
            withContext(Dispatchers.Main) {
                model = BrowseViewModel(core); store.put("torrent-journey", model)
                player = PlaybackController(scope, {
                    engineInstances.incrementAndGet()
                    Media3Engine(context) { current ->
                        native = current
                        if (current != null) {
                            rendered.set(0)
                            current.addListener(object : Player.Listener {
                                override fun onRenderedFirstFrame() { if (native === current) rendered.incrementAndGet() }
                            })
                        }
                    }
                }, core::dispatchWithResult, CoreSubtitleResolver(core), runtimeErrors = core.state.map { it.errors })
                playerCreated = true
            }
            compose.setContent {
                val input = LocalInputModeManager.current
                LaunchedEffect(television) { if (television) input.requestInputMode(InputMode.Keyboard) }
                val state by model.state.collectAsState()
                KleerTheme(television) {
                    when (pane) {
                        "catalog" -> SearchScreen(state, model) { type, id -> model.openDetails(type, id); pane = "details" }
                        "details" -> DetailScreen(state, model, { pane = "catalog" }) { type, id -> model.openStreams(type, id); pane = "sources" }
                        "sources" -> StreamPickerScreen(state, model, { pane = "details" }) { choice ->
                            selected = choice; player.play(choice); pane = "player"
                        }
                        else -> Column(Modifier.fillMaxSize()) {
                            AndroidView(modifier = Modifier.weight(1f).fillMaxWidth(), factory = { PlayerView(it) },
                                update = player::attachVideo, onRelease = player::detachVideo)
                            CinemaAction("Choose source") {
                                sourceReturnPosition = player.stopForSourcePicker()
                                model.resumeAt(sourceReturnPosition); pane = "sources"
                            }
                        }
                    }
                }
            }
            withContext(Dispatchers.Main) { model.openCatalog(addon.key, "movie", "controlled", emptyMap()) }
            compose.waitUntil(15_000) { model.state.value.catalogRows.any { row -> row.items.any { it.id == fixture.id } } }
            compose.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(hasContentDescription("Controlled EOF video"))
            activate(compose.onNodeWithContentDescription("Controlled EOF video").performScrollTo(), television)
            compose.waitUntil(15_000) { model.state.value.details?.id == fixture.id }
            activate(compose.onNode(hasText("Play controlled movie") and hasClickAction()).performScrollTo(), television)
            compose.waitUntil(15_000) { model.state.value.streams.any { it.streams.size == 2 } }
            assertEquals(0, engineInstances.get()); assertEquals(0, fixture.announces.get()); assertEquals(0, fixture.httpReads.get())
            assertTrue(cache.listFiles().orEmpty().isEmpty())

            select("Controlled torrent", television)
            val first = requireNotNull(selected)
            assertEquals(fixture.id, first.metaId); assertEquals(fixture.id, first.videoId)
            assertEquals(fixture.hash, first.stream.payload.getValue("infoHash").jsonPrimitive.content)
            assertEquals(0, first.stream.payload.getValue("fileIdx").jsonPrimitive.int)
            assertEquals("tracker:${fixture.trackerUrl}", first.stream.payload.getValue("sources").jsonArray.single().jsonPrimitive.content)
            awaitRendered(player, rendered)
            assertTrue("Actual production tracker route was used", fixture.announces.get() > 0)
            assertTrue("Actual seeder uploaded media", fixture.seedHandle.status().totalPayloadUpload() > 0)
            assertEquals("Torrent route cannot silently use the direct URL", 0, fixture.httpReads.get())
            assertTrue(player.state.value.durationMs in 124_000..126_000)
            withContext(Dispatchers.Main) { rendered.set(0); player.seekTo(90_000) }
            awaitRendered(player, rendered)
            LocalTorrentFixture.await { player.state.value.positionMs >= 90_000 }
            withContext(Dispatchers.Main) { player.pause() }
            LocalTorrentFixture.await { core.state.value.library.any { it.id == fixture.id && it.positionMs >= 90_000 } }
            assertNull(player.state.value.progressFailure)

            activate(compose.onNodeWithText("Choose source"), television)
            assertTrue(sourceReturnPosition >= 90_000)
            LocalTorrentFixture.await { cache.listFiles().orEmpty().isEmpty() }
            select("Controlled direct", television)
            assertEquals(sourceReturnPosition, selected!!.resumeMs)
            awaitRendered(player, rendered)
            assertTrue(fixture.httpReads.get() > 0)
            assertTrue(player.state.value.positionMs >= 90_000)
            activate(compose.onNodeWithText("Choose source"), television)
            select("Controlled torrent", television)
            assertEquals(sourceReturnPosition, selected!!.resumeMs)
            awaitRendered(player, rendered)
            assertTrue(player.state.value.positionMs >= 90_000)
            assertEquals(3, engineInstances.get())
            withContext(Dispatchers.Main) { player.stop() }
            assertEquals(CoreCommandResult.Success, player.awaitStopped())
            LocalTorrentFixture.await { cache.listFiles().orEmpty().isEmpty() && fixture.seedHandle.status().numPeers() == 0 }
            assertEquals(PlaybackPhase.IDLE, player.state.value.phase)
            assertNull(player.state.value.progressFailure)
        } finally {
            withContext(NonCancellable + Dispatchers.Main) { if (playerCreated) player.stop(); store.clear() }
            // Cleanup after assertions only. This must never be used to make the shutdown assertion pass.
            withContext(NonCancellable) { TorrentSessionCoordinator.shared.closeCurrent() }
            scope.cancel()
            core.state.value.addons.filter { it.key !in originalAddons }.forEach { core.dispatch(CoreCommand.RemoveAddon(it.key)) }
            enabled.forEach { core.dispatch(CoreCommand.SetAddonEnabled(it, true)) }
            fixture.close()
        }
    }
    private fun select(name: String, television: Boolean) {
        compose.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(hasText("Select $name"))
        activate(compose.onNodeWithText("Select $name"), television)
    }
    private fun activate(node: SemanticsNodeInteraction, television: Boolean) {
        if (television) { node.performSemanticsAction(SemanticsActions.RequestFocus); node.assertIsFocused(); node.performKeyInput { pressKey(Key.DirectionCenter) } }
        else node.performClick()
    }
    private fun awaitRendered(player: PlaybackController, rendered: AtomicInteger) {
        // Let Compose commit the pane and attach the video surface while Media3 prepares it.
        compose.waitUntil(45_000) {
            assertNotEquals("Real Media3 failed", PlaybackPhase.FAILED, player.state.value.phase)
            player.state.value.phase == PlaybackPhase.PLAYING && rendered.get() > 0
        }
    }
}
