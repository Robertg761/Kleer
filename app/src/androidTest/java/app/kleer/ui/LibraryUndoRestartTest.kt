package app.kleer.ui

import android.os.Process
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import app.kleer.addons.AddonRuntime
import app.kleer.browse.BrowseViewModel
import app.kleer.core.*
import java.io.File
import java.io.FileOutputStream
import java.net.URL
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Run seed/resume in distinct instrumented processes with force-stop between them. */
class LibraryUndoRestartTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val args get() = InstrumentationRegistry.getArguments()
    private val base get() = requireNotNull(args.getString("fixtureBase"))
    private val checkpoint get() = File(context.noBackupFilesDir, "library-undo-checkpoint.json")
    private val metaId = "kitsu:123"
    private val videoId = "kitsu:123:7"

    @Test fun savedLibraryRemovalAndUndoSurviveFreshProcessWithoutBrowseMetadata() = runBlocking {
        val phase = requireNotNull(args.getString("undoPhase")) { "Run with -e undoPhase seed or resume, and force-stop between phases" }
        val token = requireNotNull(args.getString("undoRun"))
        require(phase == "seed" || phase == "resume")
        val core = AddonRuntime.core(context).await()
        if (phase == "seed") seed(core, token) else resume(core, token)
    }

    private suspend fun seed(core: CoreFacade, token: String) {
        assertFalse("Seed checkpoint already exists; use a fresh disposable target package", checkpoint.exists())
        core.state.value.addons.filter { it.enabled }.forEach { acknowledged(core, CoreCommand.SetAddonEnabled(it.key, false)) }
        acknowledged(core, CoreCommand.InstallAddon("$base/catalog-addon/manifest.json"))
        acknowledged(core, CoreCommand.InstallAddon("$base/comet/config-one/manifest.json"))
        await { core.state.value.addons.any { addon -> addon.enabled && addon.catalogs.any { it.type == "series" && it.id == "featured" } } }
        acknowledged(core, CoreCommand.LoadDetails("series", metaId))
        await { core.state.value.details?.id == metaId && core.state.value.details?.videos?.any { it.id == videoId } == true }
        acknowledged(core, CoreCommand.SetLibraryMembership("series", metaId, true))
        acknowledged(core, CoreCommand.LoadStreams("series", metaId, videoId))
        await { core.state.value.streams.any { group -> group.streams.any { it.payload["name"]?.jsonPrimitive?.content == "Fixture Direct A" } } }
        val stream = core.state.value.streams.flatMap { it.streams }
            .first { it.payload["name"]?.jsonPrimitive?.content == "Fixture Direct A" }
        // The real native player model records progress; no media engine or rendered-frame claim.
        acknowledged(core, CoreCommand.StartPlayback(SelectedStream("series", videoId, stream, 0, metaId), metaId))
        acknowledged(core, CoreCommand.ReportPlayback(45_000, 125_000, paused = true))
        acknowledged(core, CoreCommand.StopPlayback)
        acknowledged(core, CoreCommand.SetWatched("series", metaId, true))
        await { core.state.value.library.any { it.id == metaId && it.inLibrary && it.watched && it.positionMs == 45_000L } }
        val entry = core.state.value.library.single { it.id == metaId }
        assertEquals(125_000L, entry.durationMs)
        assertEquals(videoId, entry.videoId)
        await { durableItem()?.let { item ->
            val state = item.getValue("state").jsonObject
            item["removed"]?.jsonPrimitive?.booleanOrNull != true &&
                state["timeOffset"]?.jsonPrimitive?.longOrNull == 45_000L &&
                state["duration"]?.jsonPrimitive?.longOrNull == 125_000L &&
                state["timesWatched"]?.jsonPrimitive?.longOrNull == 1L &&
                state["video_id"]?.jsonPrimitive?.content == videoId
        } == true }
        val record = buildJsonObject {
            put("run", token); put("process", processIdentity()); put("name", entry.name)
            put("positionMs", 45_000); put("durationMs", 125_000); put("timesWatched", 1)
        }
        FileOutputStream(checkpoint).use { it.write(record.toString().toByteArray()); it.fd.sync() }
    }

    private suspend fun resume(core: CoreFacade, token: String) {
        assertTrue("Seed checkpoint missing; preserve app data between phases", checkpoint.isFile)
        val saved = Json.parseToJsonElement(checkpoint.readText()).jsonObject
        assertEquals(token, saved.getValue("run").jsonPrimitive.content)
        assertNotEquals("A reopened facade is not process-death evidence", saved.getValue("process").jsonPrimitive.content, processIdentity())
        await { core.state.value.library.any { it.id == metaId && it.inLibrary } }
        val before = core.state.value.library.single { it.id == metaId }
        assertEquals(saved.getValue("name").jsonPrimitive.content, before.name)
        assertEquals(45_000L, before.positionMs)
        assertEquals(125_000L, before.durationMs)
        assertTrue(before.watched)
        assertEquals(videoId, before.videoId)
        // PhoneShell opens Home on composition. Keep its catalog request from populating a cache
        // that would hide the original Undo bug. No detail or catalog is opened in this process.
        core.state.value.addons.filter { it.enabled }.forEach { acknowledged(core, CoreCommand.SetAddonEnabled(it.key, false)) }
        val firstRequest = requests().size
        compose.setContent { KleerTheme(false) { PhoneShell(core, null, {}) } }
        compose.onNodeWithText("Library").performClick()
        compose.onNodeWithText("Your library").assertExists()
        lateinit var model: BrowseViewModel
        compose.runOnIdle { model = ViewModelProvider(compose.activity)[BrowseViewModel::class.java] }
        await { model.state.value.library.any { it.id == metaId && it.inLibrary } }
        assertEmptyBrowse(core, model)
        // The title appears in both Continue watching and the grid. Use the first visible card.
        compose.onAllNodesWithContentDescription("More actions for ${before.name}").onFirst().assertIsDisplayed().performClick()
        compose.onNodeWithText("Remove from library").performClick()
        await { core.state.value.library.any { it.id == metaId && !it.inLibrary } }
        compose.onNodeWithText("Removed ${before.name}").assertExists()
        compose.onNodeWithText("Undo").performClick()
        await { core.state.value.library.any { it.id == metaId && it.inLibrary } && model.state.value.removedFromLibrary == null }
        // An in-progress title appears in the Continue watching row and in the grid.
        compose.onAllNodesWithText(before.name).onFirst().assertExists()
        val restored = core.state.value.library.single { it.id == metaId }
        // Undo is itself a synced library change. Only its modification time should move.
        assertTrue(restored.modifiedAt > before.modifiedAt)
        assertEquals(before.copy(modifiedAt = restored.modifiedAt), restored)
        assertEmptyBrowse(core, model)
        await { durableItem()?.let { item ->
            val state = item.getValue("state").jsonObject
            item["removed"]?.jsonPrimitive?.booleanOrNull != true &&
                state["timeOffset"]?.jsonPrimitive?.longOrNull == 45_000L &&
                state["duration"]?.jsonPrimitive?.longOrNull == 125_000L &&
                state["timesWatched"]?.jsonPrimitive?.longOrNull == 1L &&
                state["video_id"]?.jsonPrimitive?.content == videoId
        } == true }
        val resumeRequests = requests().drop(firstRequest).map { it.jsonObject.getValue("path").jsonPrimitive.content }
        assertFalse("Undo must use stored library metadata without fetching browse resources", resumeRequests.any {
            it.contains("/meta/") || it.contains("/catalog/") || it.contains("/stream/")
        })
        assertTrue(checkpoint.delete())
    }

    private fun assertEmptyBrowse(core: CoreFacade, model: BrowseViewModel) {
        assertNull(core.state.value.details)
        assertTrue(core.state.value.catalogRows.all { it.items.isEmpty() })
        assertTrue(core.state.value.searchRows.all { it.items.isEmpty() })
        assertNull(model.state.value.metaId)
        assertNull(model.state.value.details)
        assertNull(model.state.value.videoId)
    }
    private fun click(label: String) {
        compose.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(hasText(label))
        compose.onNodeWithText(label).performClick()
    }
    private suspend fun acknowledged(core: CoreFacade, command: CoreCommand) {
        assertEquals(CoreCommandResult.Success, core.dispatchWithResult(command))
    }
    private fun durableItem(): JsonObject? = CoreStorage(context).read("library_recent")
        ?.let { Json.parseToJsonElement(it.toString(Charsets.UTF_8)).jsonObject["items"]?.jsonObject?.get(metaId)?.jsonObject }
    private suspend fun await(predicate: () -> Boolean) = withTimeout(15_000) { while (!predicate()) delay(50) }
    private suspend fun requests() = withContext(Dispatchers.IO) {
        Json.parseToJsonElement(URL("$base/__requests").readText()).jsonObject.getValue("requests").jsonArray
    }
    private fun processIdentity(): String {
        val fields = File("/proc/self/stat").readText().substringAfterLast(") ").split(' ')
        return "${Process.myPid()}:${fields[19]}"
    }
}
