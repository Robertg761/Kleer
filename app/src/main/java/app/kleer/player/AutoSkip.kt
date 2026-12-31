package app.kleer.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.kleer.playback.PlaybackPhase
import app.kleer.playback.PlaybackState
import app.kleer.playback.Seekability
import app.kleer.ui.CinemaColors
import app.kleer.ui.CinemaShapes
import app.kleer.ui.CinemaStyle
import app.kleer.ui.CinemaText
import app.kleer.ui.KleerIcons

/** A skip owns the remote's OK button only while it can actually jump. */
internal fun PlaybackState.canSkipSegment(): Boolean =
    !live && seekability != Seekability.UNSEEKABLE &&
        (phase == PlaybackPhase.PLAYING || phase == PlaybackPhase.PAUSED || phase == PlaybackPhase.BUFFERING)

/** Offer Next episode from the reported credits, or in the last half minute (2.5% for longer episodes). */
internal fun PlaybackState.inCredits(creditsStartMs: Long?, at: Long = positionMs): Boolean =
    !live && !shortSource && durationMs > 5 * 60_000L &&
        (phase == PlaybackPhase.PLAYING || phase == PlaybackPhase.PAUSED || phase == PlaybackPhase.BUFFERING) &&
        (durationMs - at <= maxOf(30_000L, durationMs / 40) || creditsStartMs != null && at >= creditsStartMs)

/**
 * Skipping intros and recaps by themselves ([IntroSkipMode.AUTOMATIC]), for one viewing of one episode.
 *
 * Each kind of part is jumped past at most once. A part the viewer reaches by playing into it (or that playback starts
 * or resumes inside) is skipped; a part the viewer seeks into is theirs to watch, and so is one they come back to after
 * it was skipped: there the usual Skip button is offered instead. Credits are never parts ([SkipSegments.creditsStartMs]
 * is not a [SkipSegment]), so they are never skipped by themselves.
 */
internal class AutoSkipper {
    /** Kinds already skipped, or left to the viewer. Snapshot state: the button reads it. */
    private val handled = mutableStateListOf<SkipKind>()
    private var lastMs: Long? = null

    /** While skipping by themselves, the Skip button is only offered for a part that has had its one jump. */
    fun offersButton(segment: SkipSegment): Boolean = segment.kind in handled

    /**
     * That part has been dealt with: skipped by itself, or the viewer pressed Skip. Playback lands on its end, and that
     * jump is not the viewer's seek: a part that starts there (a recap straight into the intro) counts as played into.
     */
    fun skipped(segment: SkipSegment) {
        if (segment.kind !in handled) handled += segment.kind
        lastMs = segment.endMs
        adopting = false
    }

    /**
     * The choice became "Skip by themselves" while this episode was already on screen. The part being played then is
     * the viewer's (they are watching it): it gets the button, not a jump. Settled at the first look that knows the
     * parts, since turning the choice on can ask the databases again.
     */
    fun switchedOn() { lastMs = null; adopting = true }
    private var adopting = false

    /**
     * The viewer deliberately went to [positionMs] (for example by choosing a chapter). A part that starts there, a
     * moment after it ([CHOSEN_LEAD_MS]), or that is playing there is theirs to watch: it gets the Skip button, never a
     * jump. Call it next to the seek. Without this, a chapter landing just before an intro would be "played into" a
     * tick later and skipped by itself.
     *
     */
    fun choseToWatch(positionMs: Long, segments: SkipSegments) {
        for (segment in segments.segments) {
            if (positionMs in segment.startMs - CHOSEN_LEAD_MS..segment.endMs && segment.kind !in handled) handled += segment.kind
        }
    }

    /** A new viewing of the same episode (Replay after the end): every part may be skipped once more. */
    fun reset() { handled.clear(); lastMs = null; adopting = false }

    /**
     * Playback is playing at [positionMs]. Returns the part to jump past now, if any. [rewoundFromMs]: playback was
     * started a few seconds before the place the viewer left ([app.kleer.playback.PlaybackState.rewoundFromMs]). A part
     * that place was already past is being replayed on purpose: it is left to the viewer, so a rewind never loops
     * into a jump.
     */
    fun observe(positionMs: Long, segments: SkipSegments, rewoundFromMs: Long? = null): SkipSegment? {
        val previous = lastMs
        lastMs = positionMs
        if (adopting && segments.segments.isNotEmpty()) {
            adopting = false
            segments.at(positionMs)?.let { if (it.kind !in handled) handled += it.kind }
            return null
        }
        val segment = segments.at(positionMs) ?: return null
        if (segment.kind in handled) return null
        handled += segment.kind
        val played = previous == null || positionMs - previous in 0..NATURAL_STEP_MS
        val replaying = rewoundFromMs != null && positionMs < rewoundFromMs && segment.endMs - SkipSegments.SKIP_TAIL_MS <= rewoundFromMs
        return segment.takeIf { played && !replaying }
    }

    companion object {
        /**
         * The most the position moves between two looks while simply playing (it is read twice a second; this leaves
         * room for double speed and a slow frame). A bigger move, or any move back, is a seek.
         */
        const val NATURAL_STEP_MS = 3_000L
        /** A place chosen this close before a part counts as choosing the part ([choseToWatch]). */
        const val CHOSEN_LEAD_MS = 10_000L
        /** How long "Skipped intro" stays. */
        const val NOTE_MS = 3_000L
    }
}

/** One "Skipped …" note; a new one each time, so a second skip shows its note for the full time again. */
internal class SkipNote(val kind: SkipKind)

/**
 * Watches playback while [enabled] and calls [jump] (the Skip button's own path) when a part should be skipped by
 * itself. Reads the ticking position outside composition, so the screen does not recompose on every tick.
 */
@Composable internal fun AutoSkipEffect(enabled: Boolean, skipper: AutoSkipper, playback: State<PlaybackState>,
    segments: () -> SkipSegments, previewing: () -> Boolean, jump: (SkipSegment) -> Unit) {
    val latestJump by rememberUpdatedState(jump)
    // Whether this effect has run before for this episode: if so, being enabled now means the choice was switched on
    // while the episode was on screen, which is not a start inside a part (no jump for what is being watched).
    val ranBefore = remember(skipper) { booleanArrayOf(false) }
    LaunchedEffect(enabled, skipper) {
        val switchedOn = ranBefore[0]
        ranBefore[0] = true
        if (!enabled) return@LaunchedEffect
        if (switchedOn) skipper.switchedOn()
        // Also looks again when the databases answer, which can be a few seconds into playback.
        snapshotFlow {
            val now = playback.value
            // Follow playback even while seeking is unavailable. A gap in the ticks looks like a
            // deliberate seek, but observing the actual intro here would consume its one automatic skip.
            val available = if (now.canSkipSegment()) segments() else SkipSegments.NONE
            Look(now.positionMs, now.phase, available, now.rewoundFromMs)
        }.collect { look ->
            if (look.phase == PlaybackPhase.ENDED) skipper.reset()
            if (look.phase != PlaybackPhase.PLAYING || previewing()) return@collect
            skipper.observe(look.positionMs, look.segments, look.rewoundFromMs)?.let { latestJump(it) }
        }
    }
}

private data class Look(val positionMs: Long, val phase: PlaybackPhase, val segments: SkipSegments, val rewoundFromMs: Long?)

internal val SkipKind.skippedLabel: String get() = if (this == SkipKind.INTRO) "Skipped intro" else "Skipped recap"

/**
 * "Skipped intro": where the Skip button sits, in the same pill shape, but only words. It is never focusable or
 * clickable, so the remote's keys keep doing what they did.
 */
@Composable internal fun SkippedNote(kind: SkipKind, television: Boolean, modifier: Modifier = Modifier) {
    Row(modifier.height(if (television) 46.dp else 40.dp).clip(CinemaShapes.Pill).background(CinemaColors.Glass)
        .padding(horizontal = if (television) 22.dp else 14.dp).semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(KleerIcons.FastForward, null, Modifier.size(18.dp), tint = CinemaColors.TextSecondary)
        CinemaText(kind.skippedLabel, style = CinemaStyle.LabelM, maxLines = 1)
    }
}
