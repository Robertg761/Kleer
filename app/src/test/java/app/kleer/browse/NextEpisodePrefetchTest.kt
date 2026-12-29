package app.kleer.browse

import app.kleer.core.*
import app.kleer.playback.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Issue #70: the next episode's source is found while the episode before it plays, and Next episode starts it at once. */
class NextEpisodePrefetchTest {
    private val e1 = "show:1:1"
    private val e2 = "show:1:2"
    private val media = MediaItem("show", "series", "Show", payload = buildJsonObject { put("id", "show") },
        videos = listOf(1, 2, 3).map { VideoInfo("show:1:$it", "Episode $it", 1, it, "2020-01-0${it}T00:00:00.000Z") })
    private val addons = listOf("a", "b").map { AddonInfo(it, "addon.$it", "Addon $it", listOf("series"), emptyList()) }
    private var links = 0
    /** One file of a debrid provider; [release] is its release group, kept from one episode to the next. */
    private fun file(provider: String, name: String, file: String, release: String = file) = StreamDescriptor(provider, buildJsonObject {
        put("name", name); put("description", "📄 $file"); put("url", "https://resolver.invalid/playback/${links++}")
        putJsonObject("behaviorHints") { put("filename", file); put("bingeGroup", "comet|$release") }
    })
    private fun group(provider: String, video: String, streams: List<StreamDescriptor>, loading: Boolean = false) =
        StreamGroup(provider, video, "series", streams, loading)
    private fun snapshot(video: String, groups: List<StreamGroup>, details: MediaItem? = media) =
        CoreSnapshot(addons = addons, details = details, selectedMetaId = "show", selectedVideoId = video, streams = groups)

    private class Harness : AutoCloseable {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Unconfined)
        val source = MutableStateFlow(CoreSnapshot())
        val commands = mutableListOf<CoreCommand>()
        var now = 0L
        val quick = QuickPlayController(source, { commands += it; CoreCommandResult.Success }, scope, timeoutMs = 100,
            instantGraceMs = 66, prefetchWork = Dispatchers.Unconfined, prefetchSettleMs = 150, clock = { now })
        val loads get() = commands.filterIsInstance<CoreCommand.LoadStreams>()
        override fun close() { job.cancel() }
    }

    /** Episode 1 plays from the page that listed it; [release] is the release group it plays. */
    private fun Harness.playingEpisodeOne(e1Sources: List<StreamDescriptor>) {
        source.value = snapshot(e1, listOf(group("a", e1, e1Sources)))
        commands.clear()
    }

    @Test fun itIsLookedForInTheLastMinutesOrOnceTheCreditsBegin() {
        fun at(position: Long, length: Long = 2_700_000, phase: PlaybackPhase = PlaybackPhase.PLAYING) =
            PlaybackState(phase, position, length)
        assertFalse(nextEpisodeDue(at(1_000_000), null))
        assertFalse("not yet three minutes from the end", nextEpisodeDue(at(2_700_000 - 181_000), null))
        assertTrue(nextEpisodeDue(at(2_700_000 - 180_000), null))
        assertTrue("paused in the last minutes", nextEpisodeDue(at(2_600_000, phase = PlaybackPhase.PAUSED), null))
        assertTrue("the credits begin earlier than that", nextEpisodeDue(at(2_400_000), creditsStartMs = 2_400_000))
        assertFalse(nextEpisodeDue(at(2_399_000), creditsStartMs = 2_400_000))
        assertTrue("an episode that ended before it was looked for", nextEpisodeDue(at(0, phase = PlaybackPhase.ENDED), null))
        assertFalse("not while the episode on screen buffers", nextEpisodeDue(at(2_650_000, phase = PlaybackPhase.BUFFERING), null))
        assertFalse("not while it starts", nextEpisodeDue(at(2_650_000, phase = PlaybackPhase.RESOLVING), null))
        assertFalse("length not known yet", nextEpisodeDue(at(2_650_000, length = 0), null))
        assertFalse(nextEpisodeDue(PlaybackState(PlaybackPhase.PLAYING, 2_650_000, 2_700_000, live = true), null))
        // A five-minute short: its second half, not all of it.
        assertFalse(nextEpisodeDue(at(140_000, length = 300_000), null))
        assertTrue(nextEpisodeDue(at(150_000, length = 300_000), null))
        // The last episode has no next one: nothing is looked for (the Next episode button's own rule).
        assertNull(nextEpisode(media, "show:1:3"))
        assertEquals(e2, nextEpisode(media, e1)?.id)
    }

    @Test fun itPicksWhatPlayWouldAndNextEpisodeStartsItWithoutLookingAgain() = Harness().use { h ->
        val playing = file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.mkv", release = "web1080")
        h.playingEpisodeOne(listOf(playing))
        val e2Sources = listOf(group("a", e2, listOf(file("a", "[RD⚡] Comet 2160p", "Show.S01E02.2160p.WEB-DL.mkv"),
            file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv", release = "web1080"))),
            group("b", e2, listOf(file("b", "[RD⚡] Other 2160p", "Show.S01E02.2160p.BluRay.mkv"))))
        val binge = "comet|web1080"
        h.quick.nextEpisode.prepare("series", "show", e2, binge)
        // The next episode's sources are asked for beside the page: no reload, which would empty the page under the
        // episode playing.
        val asked = h.loads.single()
        assertEquals(e2, asked.videoId)
        assertFalse(asked.forceReload)
        assertTrue("nothing but a listing is asked of the core", h.commands.all { it is CoreCommand.LoadStreams })
        h.source.value = snapshot(e2, e2Sources)
        // Asked again (seeked back, came to the end again): the choice is kept, nothing is listed again.
        h.quick.nextEpisode.prepare("series", "show", e2, binge)
        assertEquals(1, h.loads.size)

        // What Play itself picks from the same listing.
        val play = Harness().use { other ->
            other.quick.prepare("series", "show", e2, startOver = true, bingeGroup = binge)
            other.source.value = snapshot(e2, e2Sources)
            other.quick.state.value.result!!.selection!!.stream
        }
        assertEquals("the same release as the episode before", "Show.S01E02.1080p.WEB-DL.mkv",
            (play.payload["behaviorHints"] as JsonObject)["filename"]!!.jsonPrimitive.content)

        // The countdown ends (or the button is pressed): episode 1 is stopped and episode 2 starts from that source.
        h.now += 200_000
        h.commands.clear()
        var stopped = false
        h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = binge) { stopped = true; true }
        val result = h.quick.state.value.result!!
        assertTrue(stopped)
        assertTrue("the shell shows it is loading, not finding a source", h.quick.state.value.prepared)
        assertSame(play.payload, result.selection!!.stream.payload)
        assertEquals(0L, result.selection!!.resumeMs)
        assertEquals(e2, result.videoId)
        assertNull(result.message)
        assertTrue("nothing is looked for again", h.commands.isEmpty())
        // Taken once: the next Play of that episode looks as before.
        h.quick.consume(result)
        h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = binge)
        assertTrue(h.loads.single().forceReload)
    }

    @Test fun aStaleFailedUnfinishedOrOtherReleasesChoiceIsNotUsed() {
        val e2Sources = listOf(group("a", e2, listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv", release = "x"))))
        fun Harness.prepared(binge: String? = "comet|x") {
            playingEpisodeOne(listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.mkv", release = "x")))
            quick.nextEpisode.prepare("series", "show", e2, binge)
            source.value = snapshot(e2, e2Sources)
            commands.clear()
        }
        fun Harness.playsAsBefore(binge: String? = "comet|x") {
            quick.prepare("series", "show", e2, startOver = true, bingeGroup = binge)
            assertFalse(quick.state.value.prepared)
            assertTrue("Play refreshes the listing as it always did", loads.single().forceReload)
        }
        // Stale: a long pause in the credits.
        Harness().use { h ->
            h.prepared()
            h.now += NextEpisodePrefetch.STALE_MS + 1
            h.playsAsBefore()
            h.source.value = snapshot(e2, e2Sources)
            assertNotNull("and still finds a source", h.quick.state.value.result?.selection)
        }
        // Stale, and the end comes near again after the page was refreshed: looked for again.
        Harness().use { h ->
            h.prepared()
            h.now += NextEpisodePrefetch.STALE_MS + 1
            h.source.value = snapshot(e1, listOf(group("a", e1, emptyList()))) // the page was refreshed meanwhile
            h.quick.nextEpisode.prepare("series", "show", e2, "comet|x")
            assertEquals(1, h.loads.size)
        }
        // Another release plays now (the first one failed and another took over): its group decides, as in Play.
        Harness().use { h ->
            h.prepared()
            h.playsAsBefore(binge = "comet|y")
        }
        // Nothing playable was found.
        Harness().use { h ->
            h.playingEpisodeOne(emptyList())
            h.quick.nextEpisode.prepare("series", "show", e2, null)
            h.source.value = snapshot(e2, listOf(group("a", e2, emptyList())))
            h.commands.clear()
            h.playsAsBefore(binge = null)
        }
        // Still waiting for episode 1's providers: Play looks as before, and the look ahead stops. (A look already
        // asking for episode 2's listing is joined instead: see aNextPressWhileTheLookIsAskingJoinsIt.)
        Harness().use { h ->
            h.source.value = snapshot(e1, listOf(group("b", e1, emptyList(), loading = true)))
            h.quick.nextEpisode.prepare("series", "show", e2, null)
            h.commands.clear()
            h.playsAsBefore(binge = null)
            assertFalse(h.quick.nextEpisode.holds("show", e2))
        }
        // Another title is played (Back from the player during the credits, then Play elsewhere): the look ahead stops.
        Harness().use { h ->
            h.playingEpisodeOne(emptyList())
            h.quick.nextEpisode.prepare("series", "show", e2, null)
            h.commands.clear()
            h.quick.prepare("movie", "film", "film", startOver = true)
            assertFalse(h.quick.state.value.prepared)
            assertFalse(h.quick.nextEpisode.holds("show", e2))
        }
        // An episode resumed rather than started over (Continue watching) is not what was looked for.
        Harness().use { h ->
            h.prepared()
            h.quick.prepare("series", "show", e2, startOver = false, bingeGroup = "comet|x")
            assertFalse(h.quick.state.value.prepared)
        }
        // Saving episode 1's place failed: nothing starts, as before.
        Harness().use { h ->
            h.prepared()
            h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = "comet|x") { false }
            assertNull(h.quick.state.value.result!!.selection)
            assertNotNull(h.quick.state.value.result!!.message)
        }
    }

    // Review finding 6: Next pressed while the look is asking for the next episode's listing waits for that answer.
    @Test fun aNextPressWhileTheLookIsAskingJoinsIt() = Harness().use { h ->
        val e2Sources = listOf(group("a", e2, listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv", release = "x"))))
        h.playingEpisodeOne(listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.mkv", release = "x")))
        h.quick.nextEpisode.prepare("series", "show", e2, "comet|x")
        assertEquals("the look is asking", e2, h.loads.single().videoId)
        h.commands.clear()
        var stopped = false
        h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = "comet|x") { stopped = true; true }
        assertTrue(stopped)
        assertTrue("still finding a source", h.quick.state.value.loading)
        h.quick.nextEpisode.playerLeft() // The player effect leaves composition as preparation starts.
        assertFalse(h.quick.state.value.prepared)
        assertTrue("nothing is asked again, no reload from zero", h.commands.isEmpty())
        assertTrue(h.quick.nextEpisode.holds("show", e2))
        h.source.value = snapshot(e2, e2Sources)
        val result = h.quick.state.value.result!!
        assertEquals("Show.S01E02.1080p.WEB-DL.mkv", (result.selection!!.stream.payload["behaviorHints"] as JsonObject)["filename"]!!.jsonPrimitive.content)
        assertEquals(0L, result.selection!!.resumeMs)
        assertTrue(h.quick.state.value.prepared)
        assertTrue(h.commands.isEmpty())
        // Pressed twice while it was asking: the second press joins it too.
        Harness().use { g ->
            g.playingEpisodeOne(listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.mkv", release = "x")))
            g.quick.nextEpisode.prepare("series", "show", e2, "comet|x")
            g.commands.clear()
            g.quick.prepare("series", "show", e2, startOver = true, bingeGroup = "comet|x")
            g.quick.prepare("series", "show", e2, startOver = true, bingeGroup = "comet|x")
            assertTrue(g.commands.isEmpty())
            g.source.value = snapshot(e2, e2Sources)
            assertNotNull(g.quick.state.value.result!!.selection)
            assertTrue(g.quick.state.value.prepared)
            assertTrue(g.commands.isEmpty())
        }
    }

    @Test fun aJoinedLookWhoseInputsChangedMeanwhileIsNotUsed() {
        val audio = ViewerLanguages.chosenAudio
        try {
            Harness().use { h ->
                h.playingEpisodeOne(listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.mkv", release = "x")))
                h.quick.nextEpisode.prepare("series", "show", e2, "comet|x")
                h.commands.clear()
                h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = "comet|x")
                assertTrue(h.commands.isEmpty())
                ViewerLanguages.chosenAudio = if (ViewerLanguages.current().firstOrNull() == "fr") "de" else "fr"
                h.source.value = snapshot(e2, listOf(group("a", e2, listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv", release = "x")))))
                assertFalse(h.quick.state.value.prepared)
                assertTrue("Play looks as before", h.loads.single().forceReload)
            }
        } finally { ViewerLanguages.chosenAudio = audio }
    }

    // Review finding 6: the same Play pressed twice (double OK) gets the prepared choice both times.
    @Test fun aSecondPressBeforeTheFirstIsDoneGetsThePreparedChoiceToo() = Harness().use { h ->
        h.playingEpisodeOne(listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.mkv", release = "x")))
        h.quick.nextEpisode.prepare("series", "show", e2, "comet|x")
        h.source.value = snapshot(e2, listOf(group("a", e2, listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv", release = "x")))))
        h.commands.clear()
        val gate = CompletableDeferred<Boolean>()
        h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = "comet|x") { gate.await() }
        assertTrue(h.quick.state.value.prepared)
        // OK again while the first is still stopping episode 1.
        h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = "comet|x")
        assertTrue("the second press does not do the full wait", h.quick.state.value.prepared)
        val result = h.quick.state.value.result!!
        assertNotNull(result.selection)
        assertTrue(h.commands.isEmpty())
        // Once its Play is done, the choice is not handed over again.
        h.quick.consume(result)
        assertFalse(h.quick.nextEpisode.holds("show", e2))
        h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = "comet|x")
        assertTrue(h.loads.single().forceReload)
    }

    @Test fun whenThePageWasRefreshedSinceTheNextEpisodesListingIsAskedForAgainForItsFallbacks() = Harness().use { h ->
        h.playingEpisodeOne(listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.mkv")))
        h.quick.nextEpisode.prepare("series", "show", e2, null)
        h.source.value = snapshot(e2, listOf(group("a", e2, listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv")))))
        // Refresh sources in the player puts the page back on episode 1.
        h.source.value = snapshot(e1, listOf(group("a", e1, emptyList())))
        h.commands.clear()
        h.quick.prepare("series", "show", e2, startOver = true)
        assertNotNull(h.quick.state.value.result?.selection)
        val asked = h.loads.single()
        assertEquals(e2, asked.videoId)
        assertFalse("not waited for, and not a reload", asked.forceReload)
    }

    private class Engine : PlaybackEngine {
        override var positionMs = 0L
        override val durationMs = 2_700_000L
        var listener: (EngineEvent) -> Unit = {}
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) { positionMs = request.resumeMs; this.listener = listener }
        override fun play() { }
        override fun pause() { }
        override fun seekTo(positionMs: Long) { this.positionMs = positionMs }
        override fun selectAudio(trackId: String) { }
        override fun selectSubtitle(trackId: String?) { }
        override fun addSubtitles(tracks: List<ExternalSubtitle>) { }
        override fun release() { }
    }

    @Test fun theEpisodePlayingKeepsItsPageItsFallbacksAndItsProgress() = Harness().use { h ->
        // Two copies of one release (the same group), so Next episode still follows the release once the second plays.
        val first = file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.mkv", release = "web")
        val second = file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.proper.mkv", release = "web")
        val model = BrowseViewModel(h.source, { h.commands += it }, h.scope)
        model.openDetails("series", "show")
        h.source.value = CoreSnapshot(addons = addons, details = media, selectedMetaId = "show")
        model.openStreams("series", e1)
        h.source.value = snapshot(e1, listOf(group("a", e1, listOf(first, second))))
        val engines = mutableListOf<Engine>()
        val player = PlaybackController(h.scope, { Engine().also { engines += it } }, { h.commands += it; CoreCommandResult.Success },
            healing = HealingPolicy())
        player.alternativeSource = { request -> nextSource(model.state.value, request) }
        player.play(model.selectStream(first)!!, choice = SourceChoice.AUTOMATIC)
        engines.last().listener(EngineEvent.Playing)
        h.commands.clear()

        // Three minutes from the end, episode 2 is looked for and the core's page moves to it.
        h.quick.nextEpisode.prepare("series", "show", e2, player.currentBingeGroup)
        h.source.value = snapshot(e2, listOf(group("a", e2, listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv")))))
        assertEquals(listOf(CoreCommand.LoadStreams::class), h.commands.map { it::class })
        // The page behind the player still shows episode 1, with its sources and the title's details.
        assertEquals(e1, model.state.value.videoId)
        assertSame(media, model.state.value.details)
        assertEquals(listOf(first, second), model.state.value.streams.flatMap { it.streams })

        // Episode 1's source fails: the next of its own sources takes over, as episode 1.
        assertSame(second, nextSource(model.state.value, AlternativeRequest(model.selectStream(first)!!, emptyList(),
            PlaybackFailure.PROTECTED, SourceChoice.AUTOMATIC))?.stream)
        h.commands.clear()
        engines.last().listener(EngineEvent.Failed(PlaybackFailure.PROTECTED))
        val restarted = h.commands.filterIsInstance<CoreCommand.StartPlayback>().single()
        assertEquals(e1, restarted.selection.videoId)
        assertSame(second, restarted.selection.stream)
        // And its progress is reported against it.
        engines.last().listener(EngineEvent.Playing)
        engines.last().positionMs = 2_650_000
        h.commands.clear()
        player.pause()
        assertTrue(h.commands.filterIsInstance<CoreCommand.ReportPlayback>().any { it.positionMs == 2_650_000L })

        // Next episode: the page moves to episode 2 with the listing fetched ahead, for episode 2's own fallbacks.
        h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = player.currentBingeGroup)
        val result = h.quick.state.value.result!!
        assertTrue(h.quick.state.value.prepared)
        model.adoptPlaybackTarget(result)
        assertEquals(e2, model.state.value.videoId)
        assertEquals(1, model.state.value.streams.flatMap { it.streams }.size)
        assertSame(media, model.state.value.details)
        player.stop()
    }

    // Review B2: the list the page kept for episode 1 is shown at once only while it is fresh; an older one is asked for again.
    @Test fun theListKeptForTheEpisodePlayingIsShownOnlyWhileFresh() = Harness().use { h ->
        val model = BrowseViewModel(h.source, { h.commands += it }, h.scope, clock = { h.now })
        model.openDetails("series", "show")
        h.source.value = CoreSnapshot(addons = addons, details = media, selectedMetaId = "show")
        model.openStreams("series", e1)
        val first = file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.mkv")
        h.source.value = snapshot(e1, listOf(group("a", e1, listOf(first))))
        h.quick.nextEpisode.prepare("series", "show", e2, null)
        h.source.value = snapshot(e2, listOf(group("a", e2, listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv")))))
        h.commands.clear()
        h.now += 10 * 60_000L
        model.openStreams("series", e1)
        assertTrue("fresh: shown as kept, nothing asked", h.loads.isEmpty())
        assertEquals(listOf(first), model.state.value.streams.flatMap { it.streams })
        h.now += 6 * 60_000L
        model.openStreams("series", e1)
        assertEquals("16 minutes old: asked for again", e1, h.loads.single().videoId)
        assertTrue(model.state.value.streamsLoading)
    }

    // Review finding 1: the page keeps episode 1's list as it is when the core moves on, so it must be complete first.
    @Test fun theLookWaitsForTheEpisodePlayingsOwnProvidersBeforeMovingTheCoreOn() = Harness().use { h ->
        val slow = group("b", e1, emptyList(), loading = true)
        h.source.value = snapshot(e1, listOf(group("a", e1, listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.mkv"))), slow))
        h.commands.clear()
        h.quick.nextEpisode.prepare("series", "show", e2, null)
        assertTrue("nothing is asked while episode 1's provider is still out", h.loads.isEmpty())
        assertTrue(h.quick.nextEpisode.holds("show", e2))
        // Its provider answers: now the next episode is asked for.
        val late = file("b", "[RD⚡] Other 1080p", "Show.S01E01.1080p.BluRay.mkv")
        h.source.value = snapshot(e1, listOf(group("a", e1, emptyList()), group("b", e1, listOf(late))))
        assertEquals(e2, h.loads.single().videoId)
    }

    @Test fun countdownStartsTheNextListingEvenIfThePreviousEpisodeHasASilentProvider() = Harness().use { h ->
        h.source.value = snapshot(e1, listOf(group("b", e1, emptyList(), loading = true)))
        val states = MutableStateFlow(PlaybackState(PlaybackPhase.PLAYING, 2_690_000, 2_700_000))
        val watching = h.scope.launch {
            lookAheadWhileDue(states, null) { ended -> h.quick.nextEpisode.prepare("series", "show", e2, "comet|x", ended) }
        }
        assertTrue(h.loads.isEmpty())
        states.value = PlaybackState(PlaybackPhase.ENDED, 2_700_000, 2_700_000)
        assertEquals(e2, h.loads.single().videoId)
        assertFalse(h.loads.single().forceReload)
        // More end-of-playback updates must leave the same request in flight.
        states.value = PlaybackState(PlaybackPhase.ENDED, 2_699_999, 2_700_000)
        val next = file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv", release = "x")
        h.source.value = snapshot(e2, listOf(group("a", e2, listOf(next))))
        h.now += 10_000
        var stopped = false
        h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = "comet|x") { stopped = true; true }
        watching.cancel()
        assertTrue(stopped)
        assertTrue(h.quick.state.value.prepared)
        assertSame(next.payload, h.quick.state.value.result!!.selection!!.stream.payload)
        assertEquals(1, h.commands.size)
    }

    @Test fun backingOutOfTheCountdownReopensAnInterruptedSourceList() = Harness().use { h ->
        val model = BrowseViewModel(h.source, { h.commands += it }, h.scope)
        model.openDetails("series", "show")
        h.source.value = CoreSnapshot(addons = addons, details = media, selectedMetaId = "show")
        model.openStreams("series", e1)
        val playing = file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.mkv")
        h.source.value = snapshot(e1, listOf(group("a", e1, listOf(playing)), group("b", e1, emptyList(), loading = true)))
        h.commands.clear()
        model.resumeSourcePicker(1_000, refresh = false)
        assertTrue("the old list is still loading in the core", h.loads.isEmpty())
        h.quick.nextEpisode.prepare("series", "show", e2, null, ended = true)
        h.source.value = snapshot(e2, listOf(group("a", e2, emptyList())))
        h.quick.cancel()
        model.resumeSourcePicker(0, refresh = false)
        assertEquals(listOf(e2, e1), h.loads.map { it.videoId })
        assertTrue(h.loads.last().forceReload)
        assertSame(playing, model.selectStream(playing)!!.stream)
    }

    @Test fun reachingTheEndWithoutACreditsLookupStillUsesTheCountdown() = Harness().use { h ->
        h.source.value = snapshot(e1, listOf(group("b", e1, emptyList(), loading = true)))
        h.quick.nextEpisode.prepare("series", "show", e2, null, ended = true)
        assertEquals(e2, h.loads.single().videoId)
        h.quick.prepare("series", "show", e2, startOver = true)
        h.quick.nextEpisode.playerLeft()
        h.source.value = snapshot(e2, listOf(group("a", e2, listOf(
            file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv")))))
        assertTrue(h.quick.state.value.prepared)
        assertEquals(1, h.loads.size)
    }

    @Test fun whenTheEpisodePlayingsListingDoesNotSettleThisLookIsSkippedAndALaterOneTriesAgain() = Harness().use { h ->
        val model = BrowseViewModel(h.source, { h.commands += it }, h.scope)
        model.openDetails("series", "show")
        h.source.value = CoreSnapshot(addons = addons, details = media, selectedMetaId = "show")
        model.openStreams("series", e1)
        h.source.value = snapshot(e1, listOf(group("a", e1, emptyList()), group("b", e1, emptyList(), loading = true)))
        h.commands.clear()
        h.quick.nextEpisode.prepare("series", "show", e2, null)
        runBlocking { delay(400) } // past the (shortened) settle wait
        assertTrue("the core was not moved on", h.loads.isEmpty())
        assertFalse("nothing is kept: a later trigger looks again", h.quick.nextEpisode.holds("show", e2))
        // The page still follows episode 1's listing, so its slow provider still reaches it.
        val late = file("b", "[RD⚡] Other 1080p", "Show.S01E01.1080p.BluRay.mkv")
        h.source.value = snapshot(e1, listOf(group("a", e1, emptyList()), group("b", e1, listOf(late))))
        assertFalse(model.state.value.streamsLoading)
        assertEquals(listOf(late), model.state.value.streams.flatMap { it.streams })
        // The next trigger (the next player update) makes the look.
        h.quick.nextEpisode.prepare("series", "show", e2, null)
        assertEquals(e2, h.loads.single().videoId)
    }

    // Review finding 3: when the core already holds the next episode's listing, it is ranked again rather than given up on.
    // Review B1: a listing the core holds is fresh for STALE_MS from when it was loaded, not from when it was ranked again.
    @Test fun aSeekBackReachingTheEndAgainAfterTheChoiceWentStaleLoadsTheListingAgainInTheLook() = Harness().use { h ->
        h.playingEpisodeOne(listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.mkv", release = "x")))
        h.quick.nextEpisode.prepare("series", "show", e2, "comet|x")
        h.source.value = snapshot(e2, listOf(group("a", e2, listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv", release = "x")))))
        h.commands.clear()
        h.now += NextEpisodePrefetch.STALE_MS + 1
        h.quick.nextEpisode.prepare("series", "show", e2, "comet|x")
        assertTrue("the old listing is loaded again by the look", h.loads.single().forceReload)
        assertEquals(e2, h.loads.single().videoId)
        h.source.value = snapshot(e2, listOf(group("a", e2, listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv", release = "x")))))
        h.commands.clear()
        h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = "comet|x")
        assertTrue(h.quick.state.value.prepared)
        assertNotNull(h.quick.state.value.result!!.selection)
        assertTrue("Next episode itself asks nothing", h.loads.isEmpty())
    }

    @Test fun aListingRankedAgainIsFreshOnlyUntilFifteenMinutesAfterItWasLoaded() = Harness().use { h ->
        h.playingEpisodeOne(listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.mkv", release = "x")))
        h.quick.nextEpisode.prepare("series", "show", e2, "comet|x")
        h.source.value = snapshot(e2, listOf(group("a", e2, listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv", release = "x")))))
        h.now += 10 * 60_000L
        // Another release took over: the choice is made again, from the 10 minute old listing, nothing asked.
        h.commands.clear()
        h.quick.nextEpisode.prepare("series", "show", e2, "comet|y")
        assertTrue(h.loads.isEmpty())
        h.now += 6 * 60_000L
        // 16 minutes after the listing was loaded, 6 after it was ranked again: not used, Play finds a source as before.
        h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = "comet|y")
        assertFalse(h.quick.state.value.prepared)
        assertTrue(h.loads.single().forceReload)
    }

    @Test fun aListingTheCoreAlreadyHeldCountsFromWhenALookFirstSawIt() = Harness().use { h ->
        h.playingEpisodeOne(listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.mkv", release = "x")))
        // The core moved to episode 2 for another reason before any look; how old that listing is, is not known.
        h.source.value = snapshot(e2, listOf(group("a", e2, listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv", release = "x")))))
        h.commands.clear()
        h.quick.nextEpisode.prepare("series", "show", e2, "comet|x")
        assertTrue("first seen now: ranked as it is", h.loads.isEmpty())
        h.quick.nextEpisode.clear()
        h.now += NextEpisodePrefetch.STALE_MS + 1
        h.quick.nextEpisode.prepare("series", "show", e2, "comet|x")
        assertTrue("forgetting the choice does not make the listing young again", h.loads.single().forceReload)
    }

    @Test fun aSwitchToAnotherReleaseAfterTheLookIsPreparedForThatRelease() = Harness().use { h ->
        h.playingEpisodeOne(listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.mkv", release = "x")))
        h.quick.nextEpisode.prepare("series", "show", e2, "comet|x")
        val y = file("a", "[RD⚡] Comet 720p", "Show.S01E02.720p.HDTV.mkv", release = "y")
        h.source.value = snapshot(e2, listOf(group("a", e2, listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv", release = "x"), y))))
        h.commands.clear()
        // Episode 1's source failed and a copy from release group y took over.
        h.quick.nextEpisode.prepare("series", "show", e2, "comet|y")
        h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = "comet|y")
        assertTrue(h.quick.state.value.prepared)
        assertSame(y.payload, h.quick.state.value.result!!.selection!!.stream.payload)
        assertTrue("nothing was asked again", h.loads.isEmpty())
    }

    @Test fun afterALongPauseInTheCreditsPlayingOnLooksAgain() = Harness().use { h ->
        h.playingEpisodeOne(listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.mkv", release = "x")))
        val states = MutableStateFlow(PlaybackState(PlaybackPhase.PLAYING, 1_000_000, 2_700_000))
        var asks = 0
        val watching = h.scope.launch { lookAheadWhileDue(states, null) { asks++; h.quick.nextEpisode.prepare("series", "show", e2, "comet|x") } }
        assertEquals("not yet in the last minutes", 0, asks)
        states.value = PlaybackState(PlaybackPhase.PLAYING, 2_600_000, 2_700_000)
        h.source.value = snapshot(e2, listOf(group("a", e2, listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv", release = "x")))))
        states.value = PlaybackState(PlaybackPhase.PAUSED, 2_601_000, 2_700_000)
        h.now += NextEpisodePrefetch.STALE_MS + 1
        // Playing on after the pause is a new player update: the stale choice is made again, from a listing loaded again.
        h.commands.clear()
        states.value = PlaybackState(PlaybackPhase.PLAYING, 2_601_000, 2_700_000)
        assertEquals(3, asks)
        assertTrue(h.loads.single().forceReload)
        h.source.value = snapshot(e2, listOf(group("a", e2, listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv", release = "x")))))
        h.commands.clear()
        h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = "comet|x")
        assertTrue(h.quick.state.value.prepared)
        assertTrue(h.loads.isEmpty())
        watching.cancel()
    }

    // Review finding 4: the choice belongs to the playback it was made for and to what Play ranked by then.
    @Test fun leavingThePlayerForgetsTheChoice() = Harness().use { h ->
        h.playingEpisodeOne(listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.mkv", release = "x")))
        h.quick.nextEpisode.prepare("series", "show", e2, "comet|x")
        h.source.value = snapshot(e2, listOf(group("a", e2, listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv", release = "x")))))
        // Back, Stop, a profile switch: the shell cancels quick play.
        h.quick.cancel()
        assertFalse(h.quick.nextEpisode.holds("show", e2))
        h.commands.clear()
        h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = "comet|x")
        assertFalse(h.quick.state.value.prepared)
        assertTrue(h.loads.single().forceReload)
    }

    @Test fun aChoiceMadeUnderOtherLanguagesOrAddonsIsNotUsed() {
        val e2Sources = listOf(group("a", e2, listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv", release = "x"))))
        fun Harness.prepared() {
            playingEpisodeOne(listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.mkv", release = "x")))
            quick.nextEpisode.prepare("series", "show", e2, "comet|x")
            source.value = snapshot(e2, e2Sources)
            commands.clear()
        }
        val audio = ViewerLanguages.chosenAudio
        try {
            Harness().use { h ->
                h.prepared()
                ViewerLanguages.chosenAudio = if (ViewerLanguages.current().firstOrNull() == "fr") "de" else "fr"
                h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = "comet|x")
                assertFalse("the viewer switched audio language since", h.quick.state.value.prepared)
                assertTrue(h.loads.single().forceReload)
            }
        } finally { ViewerLanguages.chosenAudio = audio }
        Harness().use { h ->
            h.prepared()
            h.source.value = CoreSnapshot(addons = addons.map { if (it.key == "b") it.copy(enabled = false) else it }, details = media,
                selectedMetaId = "show", selectedVideoId = e2, streams = e2Sources)
            h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = "comet|x")
            assertFalse("an addon was turned off since", h.quick.state.value.prepared)
        }
        Harness().use { h ->
            h.prepared()
            h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = "comet|x")
            assertTrue("nothing changed: used", h.quick.state.value.prepared)
        }
        // One function holds every input; equal inputs, equal fingerprints.
        val snapshot = CoreSnapshot(addons = addons)
        assertEquals(rankingFingerprint(snapshot, listOf("en")), rankingFingerprint(CoreSnapshot(addons = addons.reversed()), listOf("en")))
        assertNotEquals(rankingFingerprint(snapshot, listOf("en")), rankingFingerprint(snapshot, listOf("fr")))
    }

    // Source preferences are a ranking input: a choice made before the viewer changed one is not used.
    @Test fun aChoiceMadeBeforeTheViewerChangedASourcePreferenceIsNotUsed() {
        val e2Sources = listOf(group("a", e2, listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv", release = "x"))))
        fun Harness.prepared() {
            playingEpisodeOne(listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.mkv", release = "x")))
            quick.nextEpisode.prepare("series", "show", e2, "comet|x")
            source.value = snapshot(e2, e2Sources)
            commands.clear()
        }
        val settings = app.kleer.settings.AppSettings.inMemory()
        SourcePreferencesRuntime.bind(settings)
        try {
            Harness().use { h ->
                h.prepared()
                SourcePreferences.store(settings, SourcePreferences(ceiling = QualityCeiling.HD))
                h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = "comet|x")
                assertFalse("the viewer lowered the quality ceiling since", h.quick.state.value.prepared)
                assertTrue(h.loads.single().forceReload)
            }
            Harness().use { h ->
                // Made under the 720p ceiling, used under it.
                h.prepared()
                h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = "comet|x")
                assertTrue("the same preferences: used", h.quick.state.value.prepared)
            }
            Harness().use { h ->
                h.prepared()
                SourcePreferences.store(settings, SourcePreferences(ceiling = QualityCeiling.HD, kind = ReleaseKind.REMUX))
                h.quick.prepare("series", "show", e2, startOver = true, bingeGroup = "comet|x")
                assertFalse("the viewer chose a preferred kind of release since", h.quick.state.value.prepared)
            }
        } finally { SourcePreferencesRuntime.bind(null) }
        val snapshot = CoreSnapshot(addons = addons)
        assertEquals(rankingFingerprint(snapshot, listOf("en"), SourcePreferences()),
            rankingFingerprint(snapshot, listOf("en"), SourcePreferences.Default))
        assertNotEquals(rankingFingerprint(snapshot, listOf("en"), SourcePreferences.Default),
            rankingFingerprint(snapshot, listOf("en"), SourcePreferences(size = SizeLimit.SMALL)))
    }

    // Review finding 7: the credits start is not looked up on every player update.
    @Test fun theCreditsStartIsReadOncePerLengthAndRarelyWhileThereIsNone() {
        var reads = 0
        var answer: app.kleer.player.SkipSegments? = null
        val credits = CreditsStart(app.kleer.player.SkipLookup("tt1234567", 1, 1)) { _, _ -> reads++; answer }
        fun at(position: Long) = credits.at(PlaybackState(PlaybackPhase.PLAYING, position, 2_700_000))
        for (position in 0L until 9_000L step 250) assertNull(at(position))
        assertEquals(1, reads)
        answer = app.kleer.player.SkipSegments(emptyList(), creditsStartMs = 2_500_000)
        assertEquals(2_500_000L, at(10_000))
        for (position in 10_000L until 60_000L step 250) assertEquals(2_500_000L, at(position))
        assertEquals(2, reads)
    }

    // Review finding 2: Back from the player in the last minutes, then Sources for the episode: its list at once.
    @Test fun theSourceListOfTheEpisodeJustLeftIsShownAtOnce() = Harness().use { h ->
        val model = BrowseViewModel(h.source, { h.commands += it }, h.scope)
        model.openDetails("series", "show")
        h.source.value = CoreSnapshot(addons = addons, details = media, selectedMetaId = "show")
        model.openStreams("series", e1)
        val e1Sources = listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E01.1080p.WEB-DL.mkv"))
        h.source.value = snapshot(e1, listOf(group("a", e1, e1Sources)))
        // The look ahead moves the core to episode 2.
        h.quick.nextEpisode.prepare("series", "show", e2, null)
        h.source.value = snapshot(e2, listOf(group("a", e2, listOf(file("a", "[RD⚡] Comet 1080p", "Show.S01E02.1080p.WEB-DL.mkv")))))
        h.commands.clear()
        model.openStreams("series", e1)
        assertEquals(e1Sources, model.state.value.streams.flatMap { it.streams })
        assertFalse(model.state.value.streamsLoading)
        assertFalse(model.state.value.loading)
        assertTrue("not fetched again", h.loads.isEmpty())
        // Another episode's sources are asked for as always.
        model.openStreams("series", "show:1:3")
        assertEquals("show:1:3", h.loads.single().videoId)
        assertTrue(model.state.value.streamsLoading)
    }
}
