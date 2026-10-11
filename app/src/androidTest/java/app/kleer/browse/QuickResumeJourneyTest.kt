package app.kleer.browse

import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import app.kleer.addons.AddonRuntime
import app.kleer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

/** Real native catalog/progress commands; no claim of hardware decoding. */
class QuickResumeJourneyTest {
    @Test fun nativeResumeRefreshStartOverAndClearProgressKeepLibraryIdentity() = runBlocking {
        val core = AddonRuntime.core(ApplicationProvider.getApplicationContext()).await()
        val original = core.state.value.addons
        val enabled = original.filter { it.enabled }
        val base = InstrumentationRegistry.getArguments().getString("fixtureBase") ?: "http://10.0.2.2:8765"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val quick = QuickPlayController(core.state, core::dispatchWithResult, scope)
        val id = "kitsu:945842"
        val video = "$id:7"
        suspend fun resolve(over: Boolean = false): QuickPlayResult {
            val provider = core.state.value.addons.single { it.manifestId == "org.kleer.fixture.comet" && it.enabled }
            withContext(Dispatchers.Main) { quick.prepare("series", id, video, over, provider.key) }
            return withTimeout(20_000) { quick.state.first { it.result != null }.result!! }
        }
        try {
            enabled.forEach { core.dispatch(CoreCommand.SetAddonEnabled(it.key, false)) }
            core.dispatch(CoreCommand.InstallAddon("$base/catalog-addon/manifest.json"))
            core.dispatch(CoreCommand.InstallAddon("$base/comet/config-one/manifest.json"))
            val first = resolve()
            val selection = requireNotNull(first.selection)
            assertEquals(id, selection.metaId); assertEquals(video, selection.videoId)
            assertEquals(CoreCommandResult.Success, core.dispatchWithResult(CoreCommand.SetLibraryMembership("series", id, true)))
            assertEquals(CoreCommandResult.Success, core.dispatchWithResult(CoreCommand.StartPlayback(selection, id)))
            assertEquals(CoreCommandResult.Success, core.dispatchWithResult(CoreCommand.ReportPlayback(90_000, 125_000, paused = true)))
            assertEquals(CoreCommandResult.Success, core.dispatchWithResult(CoreCommand.StopPlayback))
            val resumed = resolve()
            assertEquals(90_000L, resumed.selection?.resumeMs)
            withContext(Dispatchers.Main) { assertTrue(quick.consume(resumed)); assertFalse(quick.consume(resumed)) }
            assertEquals(0L, resolve(over = true).selection?.resumeMs)
            assertEquals(CoreCommandResult.Success, core.dispatchWithResult(CoreCommand.ClearProgress("series", id)))
            val entry = core.state.value.library.single { it.id == id && it.type == "series" }
            assertTrue(entry.inLibrary); assertFalse(entry.canResume); assertEquals(0L, entry.positionMs)
            assertEquals(0L, resolve().selection?.resumeMs)
        } finally {
            withContext(Dispatchers.Main) { quick.cancel(); scope.cancel() }
            core.dispatch(CoreCommand.StopPlayback)
            core.dispatch(CoreCommand.ClearProgress("series", id))
            core.dispatch(CoreCommand.SetLibraryMembership("series", id, false))
            core.state.value.addons.filter { addon -> original.none { it.key == addon.key } }.forEach { core.dispatch(CoreCommand.RemoveAddon(it.key)) }
            enabled.forEach { core.dispatch(CoreCommand.SetAddonEnabled(it.key, true)) }
        }
    }
}
