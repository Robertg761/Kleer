package app.kleer.browse

import app.kleer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class QuickPlayControllerTest {
    // The grace defaults to the whole provider wait here, so the tests below that hand answers over one by one
    // never race it; the tests about the grace itself set it.
    private class Harness(timeoutMs: Long = 100, providerWaitMs: Long = timeoutMs * 2 / 3,
        instantGraceMs: Long = providerWaitMs) : AutoCloseable {
        val job = SupervisorJob()
        val source = MutableStateFlow(CoreSnapshot())
        val commands = mutableListOf<CoreCommand>()
        var reject = false
        val controller = QuickPlayController(source, {
            commands += it
            if (reject) CoreCommandResult.Failure(CoreError(CoreOperation.STREAMS, "command", CoreErrorCategory.NETWORK)) else CoreCommandResult.Success
        }, CoroutineScope(job + Dispatchers.Unconfined), timeoutMs = timeoutMs, providerWaitMs = providerWaitMs,
            instantGraceMs = instantGraceMs)
        fun ready(groups: List<StreamGroup>, position: Long = 90_000, id: String = "show") {
            source.value = CoreSnapshot(selectedMetaId = id, selectedVideoId = "$id:1:2",
                details = MediaItem(id, "series", "Show", payload = buildJsonObject {}), streams = groups,
                library = listOf(LibraryEntry(id, "series", "Show", null, true, true, "$id:1:2", position, 120_000)))
        }
        fun start(over: Boolean = false, binge: String? = null) = controller.prepare("series", "show", "show:1:2", over, binge)
        override fun close() { job.cancel() }
    }
    private fun stream(provider: String, name: String = "Video", url: String? = "https://fixture.invalid/video") = StreamDescriptor(provider, buildJsonObject {
        put("name", name); if (url != null) put("url", url)
    })
    private fun group(key: String, streams: List<StreamDescriptor>, loading: Boolean = false) = StreamGroup(key, "show:1:2", "series", streams, loading)

    @Test fun resumeResolvesFreshAndWaitsForEveryProviderBeforeChoosingTheBest() = Harness().use { h ->
        val old = stream("a", "Old")
        h.ready(listOf(group("a", listOf(old))))
        h.start()
        assertTrue(h.controller.state.value.loading)
        assertTrue((h.commands.single() as CoreCommand.LoadStreams).forceReload)
        assertNull(h.controller.state.value.result)
        val a = stream("a", "[RD⚡] Comet 2160p"); val b = stream("b", "[RD⚡] Comet 1080p")
        h.ready(listOf(group("b", listOf(b)), group("a", emptyList(), true)))
        assertNull(h.controller.state.value.result)
        h.ready(listOf(group("b", listOf(b)), group("a", listOf(a))))
        val result = h.controller.state.value.result!!
        assertSame(a, result.selection!!.stream)
        assertEquals(90_000, result.selection.resumeMs)
        assertTrue(h.controller.consume(result)); assertFalse(h.controller.consume(result))
    }
    @Test fun startOverDoesNotReuseSavedPosition() = Harness().use { h ->
        h.start(over = true); h.ready(listOf(group("a", listOf(stream("a")))))
        assertEquals(0L, h.controller.state.value.result?.selection?.resumeMs)
    }
    @Test fun instantSourceBeatsAHigherResolutionThatMustDownload() = Harness().use { h ->
        h.start()
        val instant = stream("a", "[RD⚡] Comet 1080p")
        h.ready(listOf(group("a", listOf(stream("a", "[RD⬇️] Comet 2160p"), instant)), group("b", listOf(stream("b", "Plain 720p")))))
        assertSame(instant, h.controller.state.value.result?.selection?.stream)
    }
    @Test fun onlyDownloadSourcesOpenThePickerInsteadOfPlaying() = Harness().use { h ->
        h.start(); h.ready(listOf(group("a", listOf(stream("a", "[RD⬇️] Comet 2160p")))))
        val result = h.controller.state.value.result!!
        assertNull(result.selection)
        assertEquals("show:1:2", result.videoId)
        assertTrue(result.message!!.contains("download"))
    }
    @Test fun statusVideosAndUnsupportedSourcesAreNotAutomaticallyPlayed() = Harness().use { h ->
        h.start(); h.ready(listOf(group("a", listOf(stream("a", "Provider status"), stream("a", url = null)))))
        assertNotNull(h.controller.state.value.result)
        assertNull(h.controller.state.value.result!!.selection)
    }
    @Test fun cancellationRejectsLateSourceAndNewRequestRejectsOldIdentity() = Harness().use { h ->
        h.start(); h.controller.cancel(); h.ready(listOf(group("a", listOf(stream("a")))))
        assertNull(h.controller.state.value.result)
        h.controller.prepare("series", "another", "another:1:2", false)
        h.ready(listOf(group("a", listOf(stream("a")))))
        assertTrue(h.controller.state.value.loading); assertNull(h.controller.state.value.result)
        h.controller.cancel()
    }
    @Test fun aProviderThatNeverAnswersOnlyDelaysPlayUntilTheWaitEnds() = runBlocking {
        Harness().use { h ->
            h.start()
            val chosen = stream("a")
            h.ready(listOf(group("a", listOf(chosen)), group("b", emptyList(), loading = true)))
            assertNull(h.controller.state.value.result)
            withTimeout(2_000) { h.controller.state.first { it.result != null } }
            assertSame(chosen, h.controller.state.value.result?.selection?.stream)
        }
    }
    @Test fun anInstantSourceWaitsOnlyAMomentForAProviderThatNeverAnswers() = runBlocking {
        Harness(timeoutMs = 30_000, providerWaitMs = 20_000, instantGraceMs = 50).use { h ->
            h.start()
            val instant = stream("a", "[RD⚡] Comet 2160p")
            h.ready(listOf(group("a", listOf(instant)), group("b", emptyList(), loading = true)))
            assertNull("the other provider still gets its moment", h.controller.state.value.result)
            withTimeout(5_000) { h.controller.state.first { it.result != null } }
            assertSame(instant, h.controller.state.value.result?.selection?.stream)
        }
    }
    @Test fun aProviderThatDidNotAnswerLastTimeIsNotWaitedForAgainOnceSomethingIsInstant() = runBlocking {
        Harness(timeoutMs = 30_000, providerWaitMs = 20_000, instantGraceMs = 100).use { h ->
            val instant = stream("a", "[RD⚡] Comet 2160p")
            val answers = listOf(group("a", listOf(instant)), group("b", emptyList(), loading = true))
            h.start(); h.ready(answers)
            val first = withTimeout(5_000) { h.controller.state.first { it.result != null } }.result!!
            assertTrue(h.controller.consume(first))
            // The next Play starts the moment the instant source is back: no grace for the provider that stayed out.
            h.source.value = CoreSnapshot()
            h.start(); h.ready(answers)
            assertSame(instant, h.controller.state.value.result?.selection?.stream)
            // Without an instant source it is still waited for like any other.
            assertTrue(h.controller.consume(h.controller.state.value.result!!))
            h.source.value = CoreSnapshot()
            h.start(); h.ready(listOf(group("a", listOf(stream("a", "Plain 1080p"))), group("b", emptyList(), loading = true)))
            assertNull(h.controller.state.value.result)
        }
    }
    @Test fun aSharperInstantSourceThatArrivesWithinTheGraceIsTheOnePlayed() = runBlocking {
        Harness(timeoutMs = 30_000, providerWaitMs = 20_000, instantGraceMs = 5_000).use { h ->
            h.start()
            val first = stream("a", "[RD⚡] Comet 1080p")
            h.ready(listOf(group("a", listOf(first)), group("b", emptyList(), loading = true)))
            assertNull(h.controller.state.value.result)
            val sharper = stream("b", "[RD⚡] Comet 2160p")
            h.ready(listOf(group("a", listOf(first)), group("b", listOf(sharper))))
            assertSame(sharper, h.controller.state.value.result?.selection?.stream)
        }
    }
    @Test fun aSourceThatIsNotInstantStillWaitsOutEveryProvider() = runBlocking {
        Harness(timeoutMs = 30_000, providerWaitMs = 20_000, instantGraceMs = 20).use { h ->
            h.start()
            h.ready(listOf(group("a", listOf(stream("a", "Plain 1080p"))), group("b", emptyList(), loading = true)))
            delay(300)
            assertNull("a plain link is no reason to stop waiting for a debrid provider", h.controller.state.value.result)
            val instant = stream("b", "[RD⚡] Comet 1080p")
            h.ready(listOf(group("a", listOf(stream("a", "Plain 1080p"))), group("b", listOf(instant))))
            assertSame(instant, h.controller.state.value.result?.selection?.stream)
        }
    }
    @Test fun aSlowProviderIsStillPlayedWhenTheFastOnesHaveNothingToStart() = runBlocking {
        Harness(timeoutMs = 5_000, providerWaitMs = 50).use { h ->
            h.start()
            val download = group("a", listOf(stream("a", "[RD⬇️] Comet 2160p")))
            val never = group("c", emptyList(), loading = true)
            h.ready(listOf(download, group("b", emptyList(), loading = true), never))
            delay(200)
            assertNull("Play waits for the slow provider after the fair wait", h.controller.state.value.result)
            val late = stream("b", "[RD⚡] Comet 1080p")
            h.ready(listOf(download, group("b", listOf(late)), never))
            assertSame(late, h.controller.state.value.result?.selection?.stream)
        }
    }
    @Test fun aProviderThatNeverAnswersWithNothingToStartStillExplainsWhatTheOthersFound() = runBlocking {
        Harness(timeoutMs = 1_500, providerWaitMs = 50).use { h ->
            h.start()
            h.ready(listOf(group("a", listOf(stream("a", "[RD⬇️] Comet 2160p"))), group("b", emptyList(), loading = true)))
            withTimeout(5_000) { h.controller.state.first { it.result != null } }
            val result = h.controller.state.value.result!!
            assertNull(result.selection)
            assertTrue(result.message!!.contains("download"))
        }
    }
    @Test fun metadataMustSettleBeforeReadyStreamsCanLaunch() = Harness().use { h ->
        h.start()
        val groups = listOf(group("a", listOf(stream("a"))))
        h.source.value = CoreSnapshot(selectedMetaId = "show", selectedVideoId = "show:1:2", streams = groups,
            details = MediaItem("show", "series", "Show", payload = buildJsonObject {}), detailsLoading = true)
        assertNull(h.controller.state.value.result)
        h.ready(groups)
        assertNotNull(h.controller.state.value.result?.selection)
    }
    @Test fun failedFinalProgressPreventsSourceRefreshAndNewPlayback() = Harness().use { h ->
        h.controller.prepare("series", "show", "show:1:2", false, beforeResolve = { false })
        assertTrue(h.commands.isEmpty())
        assertNull(h.controller.state.value.result?.selection)
        assertNotNull(h.controller.state.value.result?.message)
    }
    @Test fun synchronousRejectionAndTimeoutOfferRecovery() = runBlocking {
        Harness().use { h ->
            h.reject = true; h.start()
            assertNotNull(h.controller.state.value.result?.message)
            assertFalse(h.controller.state.value.loading)
        }
        Harness().use { h ->
            h.start()
            withTimeout(2_000) { h.controller.state.first { it.result != null } }
            assertNull(h.controller.state.value.result!!.selection)
        }
    }
}
