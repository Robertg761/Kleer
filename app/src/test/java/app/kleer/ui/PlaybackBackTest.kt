package app.kleer.ui

import app.kleer.browse.BrowseViewModel
import app.kleer.core.*
import app.kleer.playback.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class PlaybackBackTest {
    private class Engine : PlaybackEngine {
        override var positionMs = 0L
        override val durationMs = 180_000L
        var released = false
        var listener: (EngineEvent) -> Unit = {}
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
            positionMs = request.resumeMs
            this.listener = listener
        }
        override fun play() { }
        override fun pause() { }
        override fun seekTo(positionMs: Long) { this.positionMs = positionMs }
        override fun selectAudio(trackId: String) { }
        override fun selectSubtitle(trackId: String?) { }
        override fun addSubtitles(tracks: List<ExternalSubtitle>) { }
        override fun release() { released = true }
    }
    @Test fun failedPlaybackRefreshesSameEpisodeAndPreservesResumePosition() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val commands = mutableListOf<CoreCommand>()
            val source = MutableStateFlow(CoreSnapshot())
            val model = BrowseViewModel(source, { commands += it }, scope)
            val media = MediaItem("series", "series", "Fixture", payload = buildJsonObject { put("id", "series") })
            val stream = StreamDescriptor("a", buildJsonObject { put("url", "https://example.test/video") })
            model.openDetails("series", "series")
            source.value = CoreSnapshot(details = media, selectedMetaId = "series")
            model.openStreams("series", "series:7")
            source.value = CoreSnapshot(details = media, selectedMetaId = "series", selectedVideoId = "series:7",
                streams = listOf(StreamGroup("a", "series:7", "series", listOf(stream), false)))
            val engine = Engine()
            val player = PlaybackController(scope, { engine }, { CoreCommandResult.Success })
            player.play(model.selectStream(stream)!!)
            engine.positionMs = 60_000
            engine.listener(EngineEvent.Failed(PlaybackFailure.EXPIRED))
            commands.clear()
            stopPlaybackForSourcePicker(player, model)
            val refresh = commands.filterIsInstance<CoreCommand.LoadStreams>().single()
            assertEquals("series", refresh.metaId)
            assertEquals("series:7", refresh.videoId)
            assertTrue(refresh.forceReload)
            assertEquals(60_000L, model.selectStream(stream)!!.resumeMs)
        } finally { scope.cancel() }
    }
    @Test fun backAfterReplacementCapturesCurrentPositionBeforeReleasingPlayer() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val source = MutableStateFlow(CoreSnapshot())
            val model = BrowseViewModel(source, {}, scope)
            val media = MediaItem("kitsu:123", "series", "Fixture", payload = buildJsonObject { put("id", "kitsu:123") })
            val stream = StreamDescriptor("a", buildJsonObject { put("url", "https://example.test/video") })
            model.openDetails("series", "kitsu:123")
            source.value = CoreSnapshot(details = media, selectedMetaId = "kitsu:123")
            model.openStreams("series", "kitsu:123:7")
            source.value = CoreSnapshot(details = media, selectedMetaId = "kitsu:123", selectedVideoId = "kitsu:123:7",
                streams = listOf(StreamGroup("a", "kitsu:123:7", "series", listOf(stream), false)))
            val engines = mutableListOf<Engine>()
            val player = PlaybackController(scope, { Engine().also { engines += it } }, { CoreCommandResult.Success })
            player.play(model.selectStream(stream)!!)
            engines.last().positionMs = 60_000
            player.pause()
            model.resumeAt(player.state.value.positionMs)
            player.play(model.selectStream(stream)!!)
            assertEquals(60_000, engines.last().positionMs)
            // Position advances between the controller's periodic snapshots.
            engines.last().positionMs = 120_000
            stopPlaybackForSourcePicker(player, model)
            assertTrue(engines.last().released)
            assertEquals(PlaybackPhase.IDLE, player.state.value.phase)
            assertEquals(120_000, model.selectStream(stream)!!.resumeMs)
        } finally { scope.cancel() }
    }
    @Test fun backFromThePlayerReturnsToWherePlaybackStarted() {
        assertEquals("root", playerBackTarget("root", importPlayback = false, failed = false, hasDetails = true))
        assertEquals("details", playerBackTarget("details", importPlayback = false, failed = false, hasDetails = true))
        assertNull(playerBackTarget("details", importPlayback = false, failed = false, hasDetails = false))
        // Chosen in the picker, a failed stream, or an import: the existing routes apply.
        assertNull(playerBackTarget("streams", importPlayback = false, failed = false, hasDetails = true))
        assertNull(playerBackTarget("root", importPlayback = false, failed = true, hasDetails = true))
        assertNull(playerBackTarget("root", importPlayback = true, failed = false, hasDetails = true))
    }
}
