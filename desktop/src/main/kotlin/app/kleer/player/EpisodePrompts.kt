package app.kleer.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import app.kleer.desktop.mpv.DesktopVideo
import app.kleer.playback.IntroSkipMode
import app.kleer.playback.PlaybackController
import app.kleer.playback.PlaybackPhase
import app.kleer.playback.PlaybackState

internal sealed class EpisodePrompt(val label: String) {
    data class Skip(val segment: SkipSegment) : EpisodePrompt(segment.label)
    data object Next : EpisodePrompt("Next episode")
}

private fun PlaybackState.hasEpisodeTimeline() = !live && !shortSource && !parked && failure == null && durationMs > 0 &&
    (phase == PlaybackPhase.PLAYING || phase == PlaybackPhase.PAUSED || phase == PlaybackPhase.BUFFERING)

internal fun PlaybackState.episodePrompt(skips: SkipSegments, skipper: AutoSkipper, hasNext: Boolean,
    at: Long = positionMs): EpisodePrompt? {
    if (!hasEpisodeTimeline() || at !in 0 until durationMs) return null
    val mode = preferences.skipIntros
    val parts = if (mode == IntroSkipMode.OFF) SkipSegments.NONE else skips
    if (hasNext && inCredits(parts.creditsStartMs, at)) return EpisodePrompt.Next
    if (!canSkipSegment()) return null
    val segment = parts.at(at) ?: return null
    if (mode == IntroSkipMode.AUTOMATIC && !skipper.offersButton(segment)) return null
    return EpisodePrompt.Skip(segment)
}

/** Compose owns the episode and its actions. Only a change of button crosses the native video surface. */
@Composable internal fun EpisodePrompts(controller: PlaybackController, playback: State<PlaybackState>, videoVisible: Boolean,
    skipLookup: SkipLookup?, findSkips: suspend (SkipLookup, Long?) -> SkipSegments, onNextEpisode: (() -> Unit)?,
    showPrompt: (String, (Long) -> Unit) -> (() -> Unit)? = DesktopVideo::showPrompt) {
    val state = playback.value
    val source = state.sourceGeneration
    // mpv reports the file's duration with its capabilities. Never look up a placeholder or reuse a previous
    // release's timestamps while waiting for a replacement source, even if the episode is the same.
    val lookup = skipLookup?.takeIf { state.hasEpisodeTimeline() && state.preferences.skipIntros != IntroSkipMode.OFF }
    val result = remember(source, lookup) { mutableStateOf(SkipSegments.NONE) }
    LaunchedEffect(result) {
        if (lookup != null) result.value = findSkips(lookup, state.durationMs)
    }
    val skips by rememberUpdatedState(result.value)
    val visible by rememberUpdatedState(videoVisible)
    val next by rememberUpdatedState(onNextEpisode)
    val skipper = remember(controller, skipLookup) { AutoSkipper() }
    fun skip(segment: SkipSegment) {
        skipper.skipped(segment)
        controller.seekTo(segment.endMs)
    }
    AutoSkipEffect(state.preferences.skipIntros == IntroSkipMode.AUTOMATIC, skipper, playback, { skips }, { !visible }) { segment ->
        val now = controller.state.value
        if (now.sourceGeneration == source && now.phase == PlaybackPhase.PLAYING &&
            now.preferences.skipIntros == IntroSkipMode.AUTOMATIC && now.canSkipSegment() && skips.at(now.positionMs) == segment) {
            skip(segment)
            DesktopVideo.notice(segment.kind.skippedLabel)
        }
    }
    val prompt = if (videoVisible) state.episodePrompt(skips, skipper, next != null) else null
    if (prompt != null) DisposableEffect(controller, source, skipLookup, prompt) {
        val hide = showPrompt(prompt.label) { at ->
            // mpv may have sought since the controller's last half-second tick. Recheck at the actual playhead.
            val now = controller.state.value
            if (visible && now.sourceGeneration == source && now.episodePrompt(skips, skipper, next != null, at) == prompt) {
                when (prompt) {
                    is EpisodePrompt.Skip -> skip(prompt.segment)
                    EpisodePrompt.Next -> next?.invoke()
                }
            }
        }
        onDispose { hide?.invoke() }
    }
}
