package app.kleer

import android.os.Process
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import androidx.test.platform.app.InstrumentationRegistry
import app.kleer.addons.AddonController
import app.kleer.addons.AddonRuntime
import app.kleer.addons.InstallLinkParser
import app.kleer.browse.BrowseViewModel
import app.kleer.core.*
import app.kleer.playback.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Run ONLY through scripts/verify-foundation.py: seed and resume run in separate
 * Android processes with am force-stop between them. Reopening a facade is not
 * process-death evidence. The runner owns a fresh installation and its cleanup.
 * This integrates production controllers; separate Compose tests cover input/UI.
 */
class FoundationJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val args get() = InstrumentationRegistry.getArguments()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val base get() = requireNotNull(args.getString("fixtureBase"))
    private val prefix = "/comet/s/fixture-secret-token/eyJrZXkiOiJhL2I9In0%3D"
    private val checkpoint get() = File(context.noBackupFilesDir, "foundation-checkpoint.json")

    @Test fun configuredAddonCatalogPlaybackAcrossProcessRestart() = runBlocking {
        val phase = requireNotNull(args.getString("foundationPhase")) { "Use scripts/android-build.sh verify-foundation" }
        val token = requireNotNull(args.getString("foundationRun"))
        require(phase == "seed" || phase == "resume")
        val core = AddonRuntime.core(context).await()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val models = ViewModelStore()
        val renderedFrame = AtomicBoolean(false)
        lateinit var video: PlayerView
        lateinit var model: BrowseViewModel
        lateinit var player: PlaybackController
        compose.setContent {
            AndroidView(modifier = Modifier.fillMaxSize(), factory = { PlayerView(it).also { view -> video = view; view.useController = false } })
        }
        compose.waitForIdle()
        withContext(Dispatchers.Main) {
            model = BrowseViewModel(core)
            models.put("foundation", model)
            player = PlaybackController(scope, {
                Media3Engine(context) { native ->
                    native?.addListener(object : Player.Listener {
                        override fun onRenderedFirstFrame() { renderedFrame.set(true) }
                    })
                    video.player = native
                }
            }, core::dispatchWithResult, CoreSubtitleResolver(core))
        }
        try {
            val saved = if (phase == "seed") {
                assertFalse("Seed requires a fresh installation", checkpoint.exists())
                core.state.value.addons.filter { it.enabled }.forEach {
                    assertEquals(CoreCommandResult.Success, core.dispatchWithResult(CoreCommand.SetAddonEnabled(it.key, false)))
                }
                val installer = AddonController(core)
                for (path in listOf("$prefix/manifest.json", "/catalog-addon/manifest.json")) {
                    val preview = requireNotNull(installer.preview(InstallLinkParser().parse(base + path)))
                    installer.install(preview)
                }
                await { core.state.value.addons.count { it.enabled } == 2 }
                null
            } else {
                assertTrue("Seed checkpoint missing; do not clear app data between phases", checkpoint.isFile)
                Json.parseToJsonElement(checkpoint.readText()).jsonObject.also {
                    assertEquals("Checkpoint belongs to another run", token, it.getValue("run").jsonPrimitive.content)
                    assertNotEquals("Resume must run in a new OS process", it.getValue("process").jsonPrimitive.content, processIdentity())
                }
            }
            val provider = core.state.value.addons.single { it.manifestId == "org.kleer.fixture.comet" && it.enabled }
            val catalog = core.state.value.addons.single { addon -> addon.enabled && addon.catalogs.any { it.type == "series" && it.id == "featured" } }
            assertTrue("Stream provider must remain separate from catalog", provider.key != catalog.key)
            assertTrue(provider.catalogs.isEmpty())
            assertEquals("Configured/protected prefix changed", "$base$prefix/configure", core.configurationUrl(provider.key))
            if (saved != null) {
                assertEquals(saved.getValue("provider").jsonPrimitive.content, provider.key)
                val entry = core.state.value.library.single { it.id == "kitsu:123" && it.type == "series" }
                assertTrue(entry.inLibrary)
                assertEquals("kitsu:123:7", entry.videoId)
                assertEquals(saved.getValue("positionMs").jsonPrimitive.long, entry.positionMs)
            }

            val firstRequest = requests().size
            withContext(Dispatchers.Main) { model.openCatalog(catalog.key, "series", "featured", emptyMap()) }
            await { model.state.value.catalogRows.any { row -> row.items.any { it.id == "kitsu:123" } } }
            withContext(Dispatchers.Main) { model.openDetails("series", "kitsu:123") }
            await { model.state.value.details?.videos?.any { it.id == "kitsu:123:7" } == true }
            withContext(Dispatchers.Main) { model.openStreams("series", "kitsu:123:7") }
            await { model.state.value.streams.any { it.addonKey == provider.key && it.streams.size == 5 } }
            val descriptor = model.state.value.streams.single { it.addonKey == provider.key }.streams
                .single { it.payload["name"]?.jsonPrimitive?.content == "Fixture Direct A" }
            val selection = withContext(Dispatchers.Main) { requireNotNull(model.selectStream(descriptor)) }
            assertEquals("kitsu:123", selection.metaId)
            assertEquals("kitsu:123:7", selection.videoId)
            assertEquals(saved?.getValue("positionMs")?.jsonPrimitive?.long ?: 0, selection.resumeMs)
            assertFalse("Browsing must not fetch media", requests().drop(firstRequest).any { request ->
                request.jsonObject.getValue("path").jsonPrimitive.content.let { it.startsWith("/playback/") || it.startsWith("/media/") }
            })
            assertEquals(CoreCommandResult.Success, core.dispatchWithResult(CoreCommand.SetLibraryMembership("series", "kitsu:123", true)))
            withContext(Dispatchers.Main) { player.play(selection) }
            withTimeout(30_000) {
                player.state.first { it.phase == PlaybackPhase.PLAYING || it.phase == PlaybackPhase.FAILED }
            }
            assertEquals("Real Media3 playback failed", PlaybackPhase.PLAYING, player.state.value.phase)
            await { renderedFrame.get() }
            if (saved == null) {
                withContext(Dispatchers.Main) { player.seekTo(90_000) }
                await { player.state.value.positionMs >= 90_000 }
            } else {
                assertTrue("Player did not resume saved position", player.state.value.positionMs >= selection.resumeMs)
            }
            withContext(Dispatchers.Main) { player.pause() }
            await { core.state.value.library.any { it.id == "kitsu:123" && it.positionMs >= 90_000 } }
            assertNull("Progress failed to persist", player.state.value.progressFailure)
            val position = core.state.value.library.single { it.id == "kitsu:123" }.positionMs
            assertTrue("Fixture duration was not decoded", player.state.value.durationMs in 124_000..126_000)
            withContext(Dispatchers.Main) { player.stop() }
            // Read the actual encrypted production storage, without closing the native owner.
            // A snapshot or sleep alone cannot prove durability before force-stop.
            var storedPosition = 0L
            await {
                val bytes = CoreStorage(context).read("library_recent")
                val item = bytes?.let { Json.parseToJsonElement(it.toString(Charsets.UTF_8)).jsonObject }
                    ?.get("items")?.jsonObject?.get("kitsu:123")?.jsonObject
                storedPosition = item?.get("state")?.jsonObject?.get("timeOffset")?.jsonPrimitive?.longOrNull ?: 0
                storedPosition >= position && storedPosition == core.state.value.library.single { it.id == "kitsu:123" }.positionMs &&
                    item?.get("state")?.jsonObject?.get("video_id")?.jsonPrimitive?.content == "kitsu:123:7" &&
                    CoreStorage(context).read("profile")?.toString(Charsets.UTF_8)?.contains(prefix) == true
            }
            assertNull("Final progress failed to persist", player.state.value.progressFailure)
            assertTrue(storedPosition >= position)
            if (saved == null) {
                val record = buildJsonObject {
                    put("run", token); put("process", processIdentity()); put("provider", provider.key)
                    put("positionMs", storedPosition)
                }
                FileOutputStream(checkpoint).use { it.write(record.toString().toByteArray()); it.fd.sync() }
            } else assertTrue(checkpoint.delete())

            val journey = requests().drop(firstRequest).map { it.jsonObject }
            assertTrue("Configured stream request was not sent", journey.any {
                it.getValue("path").jsonPrimitive.content == "$prefix/stream/series/kitsu%3A123%3A7.json"
            })
            assertTrue("Playback did not follow the redirect", journey.any {
                it.getValue("path").jsonPrimitive.content.startsWith("/media/test-pattern.mp4?")
            })
            assertTrue("Declared request header was not applied", journey.any {
                it.getValue("path").jsonPrimitive.content == "/playback/direct" &&
                    it["fixtureToken"]?.jsonPrimitive?.content == "fixture-request-secret"
            })
        } finally {
            withContext(Dispatchers.Main) { player.stop(); models.clear() }
            // Let queued cleanup complete, but never close/reopen the process-owned facade.
            delay(300)
            scope.cancel()
        }
    }

    private suspend fun await(predicate: () -> Boolean) = withTimeout(15_000) { while (!predicate()) delay(50) }
    private suspend fun requests() = withContext(Dispatchers.IO) {
        Json.parseToJsonElement(URL("$base/__requests").readText()).jsonObject.getValue("requests").jsonArray
    }
    private fun processIdentity(): String {
        // pid + Linux start time protects against PID reuse between instrumentation invocations.
        val fields = File("/proc/self/stat").readText().substringAfterLast(") ").split(' ')
        return "${Process.myPid()}:${fields[19]}"
    }
}
