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
        instantGraceMs: Long = providerWaitMs, savedWaitMs: Long = providerWaitMs) : AutoCloseable {
        val job = SupervisorJob()
        val source = MutableStateFlow(CoreSnapshot())
        val commands = mutableListOf<CoreCommand>()
        var reject = false
        val controller = QuickPlayController(source, {
            commands += it
            if (reject) CoreCommandResult.Failure(CoreError(CoreOperation.STREAMS, "command", CoreErrorCategory.NETWORK)) else CoreCommandResult.Success
        }, CoroutineScope(job + Dispatchers.Unconfined), timeoutMs = timeoutMs, providerWaitMs = providerWaitMs,
            instantGraceMs = instantGraceMs, savedWaitMs = savedWaitMs)
        var addons = listOf("a", "b").map { AddonInfo(it, "addon.$it", "Addon $it", listOf("series"), emptyList()) }
        private var remembered = emptyList<RememberedStream>()
        private fun library(id: String, position: Long) = listOf(LibraryEntry(id, "series", "Show", null, true, true, "$id:1:2", position, 120_000))
        /** The core's record that this video was last played from [stream]; there before Play is pressed. */
        fun played(stream: StreamDescriptor, position: Long = 90_000) {
            remembered = listOf(RememberedStream("series", "show", "show:1:2", stream))
            source.value = CoreSnapshot(addons = addons, library = library("show", position), rememberedStreams = remembered)
        }
        fun ready(groups: List<StreamGroup>, position: Long = 90_000, id: String = "show") {
            source.value = CoreSnapshot(addons = addons, selectedMetaId = id, selectedVideoId = "$id:1:2",
                details = MediaItem(id, "series", "Show", payload = buildJsonObject {}), streams = groups,
                library = library(id, position), rememberedStreams = remembered)
        }
        fun start(over: Boolean = false, binge: String? = null) = controller.prepare("series", "show", "show:1:2", over, binge)
        override fun close() { job.cancel() }
    }
    private fun stream(provider: String, name: String = "Video", url: String? = "https://fixture.invalid/video") = StreamDescriptor(provider, buildJsonObject {
        put("name", name); if (url != null) put("url", url)
    })
    private fun group(key: String, streams: List<StreamDescriptor>, loading: Boolean = false) = StreamGroup(key, "show:1:2", "series", streams, loading)
    /** One file of a debrid provider: every listing of it carries a new link. */
    private var links = 0
    private fun file(provider: String, name: String, file: String, flags: String? = null) = StreamDescriptor(provider, buildJsonObject {
        put("name", name); put("description", listOfNotNull("📄 $file", flags).joinToString("\n")); put("url", "https://resolver.invalid/playback/${links++}")
        putJsonObject("behaviorHints") { put("filename", file); put("bingeGroup", "comet|" + file.hashCode()) }
    })

    @Test fun continuingStartsTheSourcePlayedLastUnderItsNewLink() = Harness().use { h ->
        h.played(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv"))
        h.start()
        val sharper = file("a", "[RD⚡] Comet 2160p", "Show.S01E02.2160p.WEB-DL.mkv")
        val again = file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv")
        h.ready(listOf(group("a", listOf(sharper, again))))
        val selection = h.controller.state.value.result!!.selection!!
        assertSame("the same file, with the link its provider made now", again, selection.stream)
        assertEquals(90_000, selection.resumeMs)
    }
    @Test fun theSourcePlayedLastIsNotKeptWaitingForOtherProviders() = runBlocking {
        Harness(timeoutMs = 30_000, providerWaitMs = 20_000, instantGraceMs = 20_000).use { h ->
            h.played(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv"))
            h.start()
            val again = file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv")
            h.ready(listOf(group("a", listOf(again)), group("b", emptyList(), loading = true)))
            assertSame(again, h.controller.state.value.result?.selection?.stream)
        }
    }
    @Test fun providersThatDoNotAnswerInTimeStartTheSavedSourceInsteadOfTheSourceList() = runBlocking {
        Harness(timeoutMs = 30_000, providerWaitMs = 20_000, savedWaitMs = 50).use { h ->
            val saved = file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv")
            h.played(saved, position = 61_000)
            h.start()
            // Metadata is back; the provider has still not answered.
            h.ready(listOf(group("a", emptyList(), loading = true)), position = 61_000)
            assertNull(h.controller.state.value.result)
            val result = withTimeout(5_000) { h.controller.state.first { it.result != null } }.result!!
            assertSame(saved, result.selection?.stream)
            assertEquals(61_000L, result.selection?.resumeMs)
            assertNull(result.message)
        }
        // Not even the metadata came back.
        Harness(timeoutMs = 30_000, providerWaitMs = 20_000, savedWaitMs = 50).use { h ->
            val saved = file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv")
            h.played(saved)
            h.start()
            val result = withTimeout(5_000) { h.controller.state.first { it.result != null } }.result!!
            assertSame(saved, result.selection?.stream)
            assertEquals(90_000L, result.selection?.resumeMs)
        }
    }
    @Test fun whenNothingIsVouchedForAnyMoreWhatPlayedLastIsStartedAgain() = Harness().use { h ->
        val saved = file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv")
        h.played(saved)
        h.start()
        // The provider no longer marks anything as cached: this used to end in the source list.
        val again = file("a", "[RD⬇️] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv")
        h.ready(listOf(group("a", listOf(file("a", "[RD⬇️] Comet 2160p", "Show.S01E02.2160p.WEB-DL.mkv"), again))))
        assertSame(again, h.controller.state.value.result?.selection?.stream)
        assertNull(h.controller.state.value.result?.message)
        // And when the provider does not list it at all, the saved copy is tried before the viewer is asked.
        assertTrue(h.controller.consume(h.controller.state.value.result!!))
        h.played(saved)
        h.start()
        h.ready(listOf(group("a", listOf(file("a", "[RD⬇️] Comet 2160p", "Show.S01E02.2160p.WEB-DL.mkv")))))
        assertSame(saved, h.controller.state.value.result?.selection?.stream)
    }
    @Test fun somethingReadyReplacesASavedSourceThatHasToBeDownloadedAgain() = Harness().use { h ->
        h.played(file("a", "[RD⚡] Comet 2160p", "Show.S01E02.2160p.WEB-DL.mkv"))
        h.start()
        val ready = file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv")
        h.ready(listOf(group("a", listOf(file("a", "[RD⬇️] Comet 2160p", "Show.S01E02.2160p.WEB-DL.mkv"), ready))))
        assertSame(ready, h.controller.state.value.result?.selection?.stream)
    }
    @Test fun aRefreshThatIsRefusedStillContinuesOnTheSavedSource() = Harness().use { h ->
        val saved = file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv")
        h.played(saved)
        h.reject = true; h.start()
        assertSame(saved, h.controller.state.value.result?.selection?.stream)
    }
    @Test fun aSavedSourceWhoseProviderHasNotAnsweredIsStartedRatherThanAnotherRelease() = runBlocking {
        Harness(timeoutMs = 30_000, providerWaitMs = 20_000, instantGraceMs = 50).use { h ->
            val saved = file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv")
            h.played(saved)
            h.start()
            h.ready(listOf(group("a", emptyList(), loading = true), group("b", listOf(file("b", "[RD⚡] Other 2160p", "Show.S01E02.2160p.WEB-DL.mkv")))))
            val result = withTimeout(5_000) { h.controller.state.first { it.result != null } }.result!!
            assertSame(saved, result.selection?.stream)
        }
    }
    @Test fun aSavedReleaseForAnotherMarketGivesWayToOneInTheViewersLanguage() {
        val chosen = app.kleer.playback.ViewerLanguages.chosenAudio
        app.kleer.playback.ViewerLanguages.chosenAudio = "en"
        try {
            Harness().use { h ->
                h.played(file("a", "[RD⚡] Comet 2160p", "Show.S01E02.2160p.BluRay.JPN.mkv", "🇯🇵"))
                h.start()
                val japanese = file("a", "[RD⚡] Comet 2160p", "Show.S01E02.2160p.BluRay.JPN.mkv", "🇯🇵")
                val plain = file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv")
                h.ready(listOf(group("a", listOf(japanese, plain))))
                assertSame(plain, h.controller.state.value.result?.selection?.stream)
            }
            // It is still continued when it is all that can start.
            Harness().use { h ->
                h.played(file("a", "[RD⚡] Comet 2160p", "Show.S01E02.2160p.BluRay.JPN.mkv", "🇯🇵"))
                h.start()
                val japanese = file("a", "[RD⚡] Comet 2160p", "Show.S01E02.2160p.BluRay.JPN.mkv", "🇯🇵")
                h.ready(listOf(group("a", listOf(japanese, file("a", "[RD⬇️] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv")))))
                assertSame(japanese, h.controller.state.value.result?.selection?.stream)
            }
        } finally { app.kleer.playback.ViewerLanguages.chosenAudio = chosen }
    }
    @Test fun aSourceSavedFromAnAddonThatIsGoneIsNotUsed() = Harness().use { h ->
        h.addons = h.addons.filter { it.key == "b" }
        h.played(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv"))
        h.reject = true; h.start()
        assertNull(h.controller.state.value.result?.selection)
        assertNotNull(h.controller.state.value.result?.message)
    }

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

    // Source preferences (SourcePreferences): Play, the next episode and the alternative after a failure honour them;
    // the source played last and a source picked by hand do not.
    private fun withPreferences(prefs: SourcePreferences, block: () -> Unit) {
        SourcePreferencesRuntime.bind(app.kleer.settings.AppSettings.inMemory().also { SourcePreferences.store(it, prefs) })
        try { block() } finally { SourcePreferencesRuntime.bind(null) }
    }
    private val sharp get() = file("a", "[RD⚡] Comet 2160p", "Show.S01E02.2160p.WEB-DL.mkv")
    private val plain get() = file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv")

    @Test fun playHonoursTheQualityCeiling() = withPreferences(SourcePreferences(ceiling = QualityCeiling.FHD)) {
        Harness().use { h ->
            h.start()
            val wanted = plain
            h.ready(listOf(group("a", listOf(sharp, wanted))))
            assertSame(wanted, h.controller.state.value.result!!.selection!!.stream)
        }
    }

    @Test fun theNextEpisodeHonoursTheSizeLimitAndKeepsTheSameRelease() = withPreferences(SourcePreferences(size = SizeLimit.MEDIUM)) {
        Harness().use { h ->
            val big = file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.BluRay.mkv", "💾 9 GB")
            val small = file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.HDR.mkv", "💾 3 GB")
            h.start(over = true, binge = "comet|gone")
            h.ready(listOf(group("a", listOf(big, small))))
            assertSame(small, h.controller.state.value.result!!.selection!!.stream)
            // The previous episode's release is kept, though it is over the limit: the viewer's own earlier choice.
            h.start(over = true, binge = "comet|" + "Show.S01E02.1080p.BluRay.mkv".hashCode())
            h.ready(listOf(group("a", listOf(small, big))))
            assertEquals(big.payload, h.controller.state.value.result!!.selection!!.stream.payload)
        }
    }

    @Test fun theSourcePlayedLastIsStartedAgainWhateverTheLimits() = withPreferences(SourcePreferences(ceiling = QualityCeiling.HD)) {
        Harness().use { h ->
            h.played(sharp)
            h.start()
            val again = sharp
            h.ready(listOf(group("a", listOf(plain, again))))
            assertSame(again, h.controller.state.value.result!!.selection!!.stream)
        }
    }

    @Test fun theAlternativeAfterAFailureAndTheListFollowThePreferencesButAHandPickIsNotChanged() =
        withPreferences(SourcePreferences(ceiling = QualityCeiling.FHD)) {
            val uhd = sharp; val fhd = plain
            val hd = file("a", "[RD⚡] Comet 720p", "Show.S01E02.720p.WEB-DL.mkv")
            val groups = listOf(group("a", listOf(uhd, fhd, hd)))
            // The list shows everything, in Play's order, the sharper one marked.
            val listed = rankedSources(groups, emptySet())
            assertEquals(listOf(fhd, hd, uhd), listed.map { it.stream })
            assertEquals(listOf(false, false, true), listed.map { it.outsideLimits })
            // After Play's choice fails, the next within the ceiling; never the 4K one first.
            assertSame(hd, alternativeSource(groups, fhd, emptyList(), null, wanted = emptySet())!!.stream)
            // A 4K source the viewer picked by hand is how it was picked: what is started is exactly that stream.
            assertEquals(SourceChoicePicked, pickedChoice(uhd))
        }
    private val SourceChoicePicked = app.kleer.playback.SourceChoice.PICKED
}
