package app.kleer.playback

import androidx.media3.common.Player
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class Media3PlaybackSignalsTest {
    @Test fun setupIdleIsIgnoredButPreparedSystemStopReachesOwner() {
        val signals = Media3PlaybackSignals({ true }, { fail("state is not intent") })
        assertNull(signals.stateChanged(Player.STATE_IDLE, false, false))
        assertEquals(EngineEvent.Buffering, signals.stateChanged(Player.STATE_BUFFERING, false, false))
        assertEquals(EngineEvent.Stopped, signals.stateChanged(Player.STATE_IDLE, false, false))
    }
    @Test fun errorIdleAndSubtitleBufferingDoNotEmitStop() {
        val signals = Media3PlaybackSignals({ true }, { fail("state is not intent") })
        signals.stateChanged(Player.STATE_BUFFERING, false, false)
        signals.stateChanged(Player.STATE_READY, true, false)
        assertEquals(EngineEvent.Buffering, signals.stateChanged(Player.STATE_BUFFERING, false, false))
        assertNull(signals.stateChanged(Player.STATE_IDLE, false, true))
    }
    @Test fun systemResumeAfterAppPauseResumesSourceBeforeDecoderReadiness() = runTest {
        val preparation = PlaybackPreparation<Any, Unit>(this, {}, {})
        preparation.pause()
        var nativePaused = true
        val signals = Media3PlaybackSignals({ preparation.playWhenReady }) { playing ->
            if (playing) preparation.play() else preparation.pause()
            nativePaused = !playing
        }
        signals.stateChanged(Player.STATE_BUFFERING, false, false)
        val intent = signals.intentChanged(true)
        assertFalse(nativePaused)
        assertTrue(preparation.playWhenReady)
        assertEquals(true, intent?.playWhenReady)
    }
    @Test fun systemPauseThenAppResumeSyncsOnceWithoutRecursivePlayerCalls() = runTest {
        val preparation = PlaybackPreparation<Any, Unit>(this, {}, {})
        var nativePaused = false
        var syncCalls = 0
        val signals = Media3PlaybackSignals({ preparation.playWhenReady }) { playing ->
            syncCalls++
            if (playing) preparation.play() else preparation.pause()
            nativePaused = !playing
        }
        val paused = signals.intentChanged(false)
        assertTrue(nativePaused); assertFalse(preparation.playWhenReady)
        assertEquals(false, paused?.playWhenReady)
        // The app already synchronized preparation/source before it asks ExoPlayer to play.
        preparation.play(); nativePaused = false
        val resumed = signals.intentChanged(true)
        assertEquals(1, syncCalls); assertFalse(nativePaused)
        assertEquals(true, resumed?.playWhenReady)
    }
    @Test fun decoderReadyBeforePlayingDoesNotOverwriteRequestedIntent() {
        var desired = true
        val signals = Media3PlaybackSignals({ desired }, { desired = it })
        assertEquals(EngineEvent.Paused, signals.stateChanged(Player.STATE_READY, false, false))
        assertTrue(desired)
    }
}
