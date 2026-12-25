package app.kleer.playback

import app.kleer.core.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Direct playback: a link or a file on this device played outside the catalog, with nothing sent to the core. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DirectPlaybackTest {
    private class Engine : PlaybackEngine {
        var listener: (EngineEvent) -> Unit = {}
        var request: PlaybackRequest? = null
        var released = false
        override var positionMs = 0L
        override var durationMs = 7_200_000L
        override var progressReady = true
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
            this.listener = listener; this.request = request; positionMs = request.resumeMs
        }
        override fun play() {}
        override fun pause() {}
        override fun seekTo(positionMs: Long) { this.positionMs = positionMs }
        override fun selectAudio(trackId: String) {}
        override fun selectSubtitle(trackId: String?) {}
        override fun release() { released = true }
        fun playing() { listener(EngineEvent.Capabilities(true, Seekability.SEEKABLE)); listener(EngineEvent.Playing) }
    }
    private class Rig(scope: TestScope) {
        val engines = mutableListOf<Engine>()
        val commands = mutableListOf<CoreCommand>()
        var subtitleAsks = 0
        val controller = PlaybackController(scope.backgroundScope, { Engine().also(engines::add) },
            { commands += it; CoreCommandResult.Success },
            subtitleResolver = { _, _, _ -> subtitleAsks++; emptyList() },
            healing = HealingPolicy(), connectivity = object : Connectivity {
                override val online = true
                override suspend fun reachable(url: String) = true
            })
        val state get() = controller.state.value
        val last get() = engines.last()
    }
    private val progress = mutableListOf<DirectProgress>()
    /** Only the hand-over stop that every start sends first (nothing was loaded): no start, no report, no parameters. */
    private fun assertNothingReachedTheCore(rig: Rig) {
        assertTrue(rig.commands.toString(), rig.commands.all { it is CoreCommand.StopPlayback })
        assertTrue(rig.commands.size <= 1)
    }
    private fun source(uri: String = "https://dl.test/abc/Film.2021.mkv", resume: Long = 0, refresh: (suspend () -> String?)? = null) =
        DirectSource(uri, "Film (2021)", subtitle = "1080p", resumeMs = resume, stableId = "rd:1", fileName = "Film.2021.mkv",
            onProgress = { progress += it }, refresh = refresh)

    @Test fun aDirectSourcePlaysReportsToItsOwnerAndSendsNothingToTheCore() = runTest {
        val rig = Rig(this)
        val direct = source(resume = 60_000)
        rig.controller.playDirect(direct); runCurrent()
        assertSame(direct, rig.controller.directSource.value)
        val request = rig.last.request!!
        assertEquals("https://dl.test/abc/Film.2021.mkv", directUrlOf(request.selection))
        assertEquals(60_000L, request.resumeMs)
        assertFalse(request.localFile)
        assertEquals("Film (2021)", rig.controller.currentMetadata?.title)
        rig.last.playing()
        rig.last.positionMs = 65_000
        advanceTimeBy(5_100); runCurrent()
        assertEquals(DirectProgress("rd:1", 65_000, 7_200_000, false), progress.last())
        rig.controller.pause(); rig.controller.seekTo(120_000)
        assertEquals(120_000L, progress.last().positionMs)
        rig.controller.stop(); runCurrent()
        assertNull(rig.controller.directSource.value)
        assertNothingReachedTheCore(rig)
        assertEquals("no addon was asked for subtitles", 0, rig.subtitleAsks)
        assertFalse("the link is never in a toString", direct.toString().contains("dl.test") || request.toString().contains("dl.test"))
    }

    /**
     * Final review: what plays is named for observers (the viewing log). A download knows its catalog title and is named
     * by it; a file with no title is named by its own id under [DIRECT_ID_PREFIX], never as a catalog film.
     */
    @Test fun aDirectSourceIsNamedByItsCatalogTitleWhenItHasOne() = runTest {
        val rig = Rig(this)
        rig.controller.playDirect(source()); runCurrent()
        assertEquals(NowPlaying("movie", DIRECT_ID_PREFIX + "rd:1", DIRECT_ID_PREFIX + "rd:1"), rig.controller.nowPlaying.value)
        val episode = NowPlaying("series", "tt0903747", "tt0903747:1:2")
        rig.controller.playDirect(DirectSource("file:///data/dl/show.mkv", "Show", stableId = "tt0903747/tt0903747:1:2", catalog = episode))
        runCurrent()
        assertEquals(episode, rig.controller.nowPlaying.value)
        rig.controller.stop(); runCurrent()
        assertNothingReachedTheCore(rig)
    }

    @Test fun theEndIsReportedAsEnded() = runTest {
        val rig = Rig(this)
        rig.controller.playDirect(source()); runCurrent()
        rig.last.playing()
        rig.last.positionMs = 7_200_000
        rig.last.listener(EngineEvent.Ended); runCurrent()
        assertEquals(PlaybackPhase.ENDED, rig.state.phase)
        assertTrue(progress.last().ended)
        assertNothingReachedTheCore(rig)
    }

    @Test fun aFileOnThisDeviceIsMarkedLocal() = runTest {
        val rig = Rig(this)
        rig.controller.playDirect(source(uri = "file:///data/user/0/app.kleer/files/downloads/a.mkv")); runCurrent()
        assertTrue(rig.last.request!!.localFile)
        assertNull(rig.state.failure)
        assertNothingReachedTheCore(rig)
    }

    @Test fun aFailureRetriesTheSameLink() = runTest {
        val rig = Rig(this)
        val direct = source()
        rig.controller.playDirect(direct); runCurrent()
        rig.last.playing(); rig.last.positionMs = 1_000_000
        val first = rig.last.request!!.selection.stream
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.NETWORK)); runCurrent()
        advanceTimeBy(1_001); runCurrent()
        assertEquals(2, rig.engines.size)
        assertSame(first, rig.last.request!!.selection.stream)
        assertEquals(1_000_000L, rig.last.request!!.resumeMs)
        assertSame("still direct after the restart", direct, rig.controller.directSource.value)
        assertNothingReachedTheCore(rig)
    }

    @Test fun anExpiredLinkIsRefreshedOncePerFailure() = runTest {
        val rig = Rig(this)
        var asked = 0
        val fresh = CompletableDeferred<String?>()
        rig.controller.playDirect(source(refresh = { asked++; fresh.await() })); runCurrent()
        rig.last.playing(); rig.last.positionMs = 2_000_000
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.EXPIRED)); runCurrent()
        assertEquals(1, asked)
        assertEquals(PlaybackPhase.RESOLVING, rig.state.phase)
        fresh.complete("https://dl.test/new/Film.2021.mkv"); runCurrent()
        assertEquals("https://dl.test/new/Film.2021.mkv", directUrlOf(rig.last.request!!.selection))
        assertEquals(2_000_000L, rig.last.request!!.resumeMs)
        // The fresh link fails the same way before playing: no second refresh (the usual restart of the same link).
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.EXPIRED)); runCurrent()
        advanceTimeBy(60_000); runCurrent()
        assertEquals(1, asked)
        assertEquals("https://dl.test/new/Film.2021.mkv", directUrlOf(rig.last.request!!.selection))
        assertNothingReachedTheCore(rig)
    }

    @Test fun tryAgainAfterARefreshedLinkFailedStaysDirectOnTheFreshLink() = runTest {
        val rig = Rig(this)
        val direct = source(refresh = { "https://dl.test/new/Film.2021.mkv" })
        rig.controller.playDirect(direct); runCurrent()
        rig.last.playing(); rig.last.positionMs = 2_000_000
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.EXPIRED)); runCurrent()
        assertEquals("https://dl.test/new/Film.2021.mkv", directUrlOf(rig.last.request!!.selection))
        // The fresh link never plays: every automatic restart fails until the failure is shown.
        repeat(10) { rig.last.listener(EngineEvent.Failed(PlaybackFailure.NETWORK)); runCurrent(); advanceTimeBy(60_000); runCurrent() }
        assertEquals(PlaybackPhase.FAILED, rig.state.phase)
        // "Try again": the fresh link, still a direct source, still nothing sent to the core.
        rig.controller.retry(); runCurrent()
        assertSame(direct, rig.controller.directSource.value)
        assertEquals("https://dl.test/new/Film.2021.mkv", directUrlOf(rig.last.request!!.selection))
        assertNothingReachedTheCore(rig)
        assertEquals("no addon was asked for subtitles", 0, rig.subtitleAsks)
    }

    @Test fun retryAllowsAnotherRefreshAfterATransientFailure() = runTest {
        val rig = Rig(this)
        var attempts = 0
        rig.controller.playDirect(source(refresh = { if (++attempts == 1) null else "https://dl.test/fresh.mkv" }))
        runCurrent()
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.EXPIRED)); runCurrent()
        assertEquals(PlaybackPhase.FAILED, rig.state.phase)
        rig.controller.retry(); runCurrent()
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.EXPIRED)); runCurrent()
        assertEquals(2, attempts)
        assertEquals("https://dl.test/fresh.mkv", directUrlOf(rig.last.request!!.selection))
        assertNothingReachedTheCore(rig)
    }

    @Test fun aRefreshAfterPlayingAgainIsAllowed() = runTest {
        val rig = Rig(this)
        var asked = 0
        rig.controller.playDirect(source(refresh = { asked++; "https://dl.test/n$asked/Film.2021.mkv" })); runCurrent()
        rig.last.playing()
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.EXPIRED)); runCurrent()
        rig.last.playing()
        rig.last.listener(EngineEvent.Failed(PlaybackFailure.EXPIRED)); runCurrent()
        assertEquals(2, asked)
        assertEquals("https://dl.test/n2/Film.2021.mkv", directUrlOf(rig.last.request!!.selection))
    }

    @Test fun aParkedDirectSourceResumesDirect() = runTest {
        val rig = Rig(this)
        val direct = source()
        rig.controller.playDirect(direct); runCurrent()
        rig.last.playing(); rig.last.positionMs = 300_000
        rig.controller.park(); runCurrent()
        assertTrue(rig.state.parked)
        assertSame(direct, rig.controller.directSource.value)
        rig.controller.resume(); runCurrent()
        assertEquals(300_000L, rig.last.request!!.resumeMs)
        assertSame(direct, rig.controller.directSource.value)
        assertNothingReachedTheCore(rig)
    }

    @Test fun catalogPlaybackAfterADirectSourceTalksToTheCoreAsBefore() = runTest {
        val rig = Rig(this)
        rig.controller.playDirect(source()); runCurrent()
        rig.last.playing()
        val catalog = SelectedStream("movie", "tt1", StreamDescriptor("addon",
            Json.parseToJsonElement("""{"url":"https://media.test/a.mkv"}""").jsonObject), 0, "tt1")
        rig.controller.play(catalog); runCurrent()
        assertNull(rig.controller.directSource.value)
        // The one stop is the usual hand-over before any start (nothing was loaded); the direct source sent none.
        assertEquals(1, rig.commands.takeWhile { it !is CoreCommand.StartPlayback }.size)
        assertTrue(rig.commands.any { it is CoreCommand.StartPlayback })
        rig.controller.stop(); runCurrent()
        assertTrue(rig.commands.any { it is CoreCommand.StopPlayback })
        assertEquals(1, rig.subtitleAsks)
    }

    @Test fun aDirectSourceAfterCatalogPlaybackStopsTheCorePlayerFirst() = runTest {
        val rig = Rig(this)
        val catalog = SelectedStream("movie", "tt1", StreamDescriptor("addon",
            Json.parseToJsonElement("""{"url":"https://media.test/a.mkv"}""").jsonObject), 0, "tt1")
        rig.controller.play(catalog); runCurrent()
        rig.last.playing()
        val before = rig.commands.size
        rig.controller.playDirect(source()); runCurrent()
        val after = rig.commands.drop(before)
        assertTrue(after.any { it is CoreCommand.StopPlayback })
        assertTrue(after.none { it is CoreCommand.StartPlayback })
    }
}
