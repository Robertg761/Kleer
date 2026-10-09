package app.kleer.playback

import androidx.media3.common.Player

/** Player signals remain separate from source readiness and requested transport intent. */
internal class Media3PlaybackSignals(
    private val desiredPlayWhenReady: () -> Boolean,
    private val synchronizeIntent: (Boolean) -> Unit,
) {
    private var prepared = false

    fun stateChanged(state: Int, isPlaying: Boolean, hasError: Boolean): EngineEvent? {
        if (state != Player.STATE_IDLE) prepared = true
        return when (state) {
            Player.STATE_IDLE -> if (prepared && !hasError) EngineEvent.Stopped else null
            Player.STATE_BUFFERING -> EngineEvent.Buffering
            Player.STATE_READY -> if (isPlaying) EngineEvent.Playing else EngineEvent.Paused
            Player.STATE_ENDED -> EngineEvent.Ended
            else -> null
        }
    }

    /** Called for requested intent, including while buffering; never calls back into Player. */
    fun intentChanged(playWhenReady: Boolean): EngineEvent.PlayIntent {
        if (desiredPlayWhenReady() != playWhenReady) synchronizeIntent(playWhenReady)
        return EngineEvent.PlayIntent(playWhenReady)
    }
}
