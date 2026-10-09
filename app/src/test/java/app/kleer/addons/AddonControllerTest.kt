package app.kleer.addons

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class AddonControllerTest {
    @Test fun previewNeverInstallsAndCancelledConfirmationCannotInstall() = runBlocking<Unit> {
        var installs = 0
        val preview = AddonPreview("Fixture", "Synthetic addon", listOf("stream"), listOf("movie"), false, false) { installs++ }
        val controller = AddonController { preview }
        val result = controller.preview(InstallLinkParser().parse("https://example.test/secret/manifest.json"))
        assertSame(preview, result)
        assertEquals(0, installs)
        controller.cancelPreview()
        assertThrows(IllegalStateException::class.java) { runBlocking { controller.install(preview) } }
        assertEquals(0, installs)
    }
    @Test fun explicitConfirmationInstallsExactlyOnce() = runBlocking<Unit> {
        var installs = 0
        val preview = AddonPreview("Fixture", "", listOf("stream"), listOf("movie"), false, false) { installs++ }
        val controller = AddonController { preview }
        controller.preview(InstallLinkParser().parse("https://example.test/comet/manifest.json"))
        controller.install(preview)
        assertEquals(1, installs)
        assertNull(controller.state.value.preview)
        assertThrows(IllegalStateException::class.java) { runBlocking { controller.install(preview) } }
    }
    @Test fun cancelledSlowPreviewCannotReplaceNewerPreview() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val old = AddonPreview("Old", "", emptyList(), emptyList(), false, false) {}
        val recent = AddonPreview("Recent", "", emptyList(), emptyList(), false, false) {}
        val controller = AddonController { request ->
            if (request.transportUrl.contains("old")) { started.complete(Unit); release.await(); old } else recent
        }
        val slow = async { controller.preview(InstallLinkParser().parse("https://example.test/old/manifest.json")) }
        started.await()
        controller.cancelPreview()
        controller.preview(InstallLinkParser().parse("https://example.test/new/manifest.json"))
        release.complete(Unit)
        slow.await()
        assertSame(recent, controller.state.value.preview)
    }
    @Test fun delayedInstallSuccessCannotEraseNewerPreview() = runBlocking<Unit> {
        assertNewPreviewSurvivesInstallCompletion(failInstall = false)
    }
    @Test fun delayedInstallErrorCannotEraseNewerPreview() = runBlocking<Unit> {
        assertNewPreviewSurvivesInstallCompletion(failInstall = true)
    }
    @Test fun cancelledOldInstallCannotEraseNewerPreview() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val old = AddonPreview("Old", "", emptyList(), emptyList(), false, false) {
            started.complete(Unit); release.await()
        }
        val recent = AddonPreview("Recent", "", emptyList(), emptyList(), false, false) {}
        val controller = AddonController { request -> if (request.transportUrl.contains("old")) old else recent }
        controller.preview(InstallLinkParser().parse("https://example.test/old/manifest.json"))
        val installing = launch { controller.install(old) }
        started.await()
        controller.preview(InstallLinkParser().parse("https://example.test/new/manifest.json"))
        installing.cancelAndJoin()
        assertSame(recent, controller.state.value.preview)
        assertFalse(controller.state.value.loading)
        assertNull(controller.state.value.message)
    }
    private suspend fun assertNewPreviewSurvivesInstallCompletion(failInstall: Boolean) = coroutineScope {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var completed = false
        val old = AddonPreview("Old", "", emptyList(), emptyList(), false, false) {
            started.complete(Unit)
            release.await()
            completed = true
            if (failInstall) throw IllegalStateException("Private transport failure")
        }
        val recent = AddonPreview("Recent", "", emptyList(), emptyList(), false, false) {}
        val controller = AddonController { request -> if (request.transportUrl.contains("old")) old else recent }
        controller.preview(InstallLinkParser().parse("https://example.test/old/manifest.json"))
        val installing = launch { controller.install(old) }
        started.await()
        controller.preview(InstallLinkParser().parse("https://example.test/new/manifest.json"))
        release.complete(Unit)
        installing.join()
        assertTrue(completed)
        assertSame(recent, controller.state.value.preview)
        assertFalse(controller.state.value.loading)
        assertNull(controller.state.value.message)
    }
    @Test fun failedPreviewHasSafeMessage() = runBlocking<Unit> {
        val controller = AddonController { throw IllegalArgumentException("https://secret.test/token") }
        assertNull(controller.preview(InstallLinkParser().parse("https://example.test/manifest.json")))
        assertEquals("Could not preview this addon. Check the link or try again.", controller.state.value.message)
    }
}
