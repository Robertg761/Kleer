package app.kleer.playback

import app.kleer.core.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PlaybackCapabilityKnowledgeTest {
    private class Engine : PlaybackEngine {
        var listener: (EngineEvent) -> Unit = {}
        override val positionMs = 0L
        override val durationMs = 0L
        override val progressReady = false
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) { this.listener = listener }
        override fun play() {}
        override fun pause() {}
        override fun seekTo(positionMs: Long) {}
        override fun selectAudio(trackId: String) {}
        override fun selectSubtitle(trackId: String?) {}
        override fun release() {}
    }

    @Test fun resolvingCapabilitySnapshotIsKnownEvenWhenUnavailableAndReplacementRejectsStaleKnowledge() = runTest {
        val engines = mutableListOf<Engine>()
        val owner = PlaybackController(backgroundScope, { Engine().also(engines::add) }, { CoreCommandResult.Success })
        val selected = SelectedStream("movie", "capabilities", StreamDescriptor("fixture", buildJsonObject {
            put("url", "https://media.test/private")
        }), 0)
        assertFalse(owner.state.value.capabilitiesKnown)
        owner.play(selected); runCurrent()
        assertEquals(PlaybackPhase.RESOLVING, owner.state.value.phase)
        assertFalse(owner.state.value.capabilitiesKnown)
        engines.first().listener(EngineEvent.Capabilities(false, Seekability.UNKNOWN))
        assertEquals(PlaybackPhase.RESOLVING, owner.state.value.phase)
        assertFalse(owner.state.value.canSetSpeed)
        assertEquals(Seekability.UNKNOWN, owner.state.value.seekability)
        assertTrue(owner.state.value.capabilitiesKnown)

        owner.play(selected.withResume(90_000)); runCurrent()
        assertEquals(PlaybackPhase.RESOLVING, owner.state.value.phase)
        assertFalse(owner.state.value.capabilitiesKnown)
        engines.first().listener(EngineEvent.Capabilities(true, Seekability.SEEKABLE))
        assertFalse(owner.state.value.capabilitiesKnown)
        assertFalse(owner.state.value.canSetSpeed)
        assertEquals(Seekability.UNKNOWN, owner.state.value.seekability)
        engines.last().listener(EngineEvent.Capabilities(false, Seekability.UNKNOWN))
        assertTrue(owner.state.value.capabilitiesKnown)
        assertFalse(owner.state.value.canSetSpeed)
        owner.stop()
        assertFalse(owner.state.value.capabilitiesKnown)
    }
}
