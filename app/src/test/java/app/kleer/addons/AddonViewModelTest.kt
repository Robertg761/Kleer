package app.kleer.addons

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class AddonViewModelTest {
    @Test fun previewAndInstallRunOnViewModelScopeAndCancelOnClear() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var installs = 0
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val preview = AddonPreview("Fixture", "Synthetic", listOf("catalog"), listOf("movie"), false, false) { installs++ }
        val controller = AddonController { request ->
            if (request.transportUrl.contains("slow")) {
                started.complete(Unit)
                release.await()
            }
            preview
        }
        val model = AddonViewModel(controller, scope)
        model.startPreview(InstallLinkParser().parse("https://example.test/fast/manifest.json"))
        assertSame(preview, model.controller.state.value.preview)
        model.install(preview)
        assertEquals(1, installs)
        assertNull(model.controller.state.value.preview)

        model.startPreview(InstallLinkParser().parse("https://example.test/slow/manifest.json"))
        started.await()
        assertTrue(model.controller.state.value.loading)
        model.cancelPreview()
        release.complete(Unit)
        assertFalse(model.controller.state.value.loading)
        assertNull(model.controller.state.value.preview)
        scope.cancel()
    }
}
