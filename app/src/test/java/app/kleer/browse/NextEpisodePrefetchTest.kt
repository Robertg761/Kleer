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
            instantGraceMs = 66, prefetchWork = Dispatchers.Unconfined, clock = { now })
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
        // Stale, and the end comes near again: looked for again.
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
        // Still being looked for: Play looks as before, and the look ahead stops.
        Harness().use { h ->
            h.playingEpisodeOne(emptyList())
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
}
