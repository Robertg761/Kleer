package app.kleer.playback

import androidx.media3.common.C
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/** One engine-owned system-control boundary; rendering and preparation retain the raw player. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PlaybackSessionPlayer(
    private val raw: Player,
    private var stepMs: Long,
    private val active: () -> Boolean,
    private val seekTo: (Long) -> Unit,
    private val seekBy: (Long) -> Unit,
    /** True when the engine is holding the player's start and has taken this play (true) or pause itself. */
    private val heldStart: (Boolean) -> Boolean = { false },
) : ForwardingSimpleBasePlayer(LoadingNormalizedPlayer(raw)) {
    private var releasedState: SimpleBasePlayer.State? = null

    fun updateStep(stepMs: Long) {
        if (this.stepMs == stepMs) return
        this.stepMs = stepMs
        invalidateState()
    }

    override fun getState(): SimpleBasePlayer.State {
        releasedState?.let { return it }
        val state = super.getState()
        val commands = state.availableCommands.buildUpon().removeAll(
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_TO_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SET_MEDIA_ITEM,
            Player.COMMAND_CHANGE_MEDIA_ITEMS,
        ).build()
        return state.buildUpon().setAvailableCommands(commands)
            .setSeekBackIncrementMs(stepMs).setSeekForwardIncrementMs(stepMs).build()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        // BasePlayer's public dispatch can bypass filtered convenience methods; guard here too.
        if (active() && positionMs != C.TIME_UNSET && mediaItemIndex == raw.currentMediaItemIndex) {
            when (seekCommand) {
                Player.COMMAND_SEEK_BACK -> seekBy.invoke(-stepMs)
                Player.COMMAND_SEEK_FORWARD -> seekBy.invoke(stepMs)
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM -> seekTo.invoke(positionMs)
            }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> =
        if (active() && heldStart(playWhenReady)) Futures.immediateVoidFuture() else super.handleSetPlayWhenReady(playWhenReady)

    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
        if (!playbackParameters.speed.isFinite() || playbackParameters.speed <= 0f ||
            !playbackParameters.pitch.isFinite() || playbackParameters.pitch <= 0f) return Futures.immediateVoidFuture()
        return if (active()) super.handleSetPlaybackParameters(playbackParameters) else Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        // SimpleBasePlayer samples once more after this completed operation. ExoPlayer 1.5.1
        // sets IDLE on release without clearing isLoading, which is invalid for a new State.
        releasedState = getState().buildUpon().setPlaybackState(Player.STATE_IDLE).setIsLoading(false).build()
        return super.handleRelease()
    }
}

/** Normalize the raw stop/release snapshot before ForwardingSimpleBasePlayer builds its State. */
@androidx.annotation.OptIn(UnstableApi::class)
private class LoadingNormalizedPlayer(raw: Player) : ForwardingPlayer(raw) {
    override fun isLoading(): Boolean {
        // ExoPlayer 1.5.1 can publish IDLE synchronously before its loading flag is cleared.
        val state = playbackState
        return state != Player.STATE_IDLE && state != Player.STATE_ENDED && super.isLoading()
    }
}
