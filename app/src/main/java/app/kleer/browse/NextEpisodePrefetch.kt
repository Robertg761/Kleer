package app.kleer.browse

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import app.kleer.core.MediaItem
import app.kleer.core.SelectedStream
import app.kleer.playback.PlaybackController
import app.kleer.playback.PlaybackPhase
import app.kleer.playback.PlaybackState
import app.kleer.player.SkipLookup
import app.kleer.player.SkipSegmentRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map

/**
 * Finds the next episode's source while the episode before it is still playing (issue #70), so that Next episode (the
 * Up next countdown running out, the chip in the credits, the overlay's button, the picker) starts it at once instead
 * of first asking every provider. It is the source Play would choose ([choose] is Play's own choice, with the same
 * ranking, release group, languages and device checks), found once per episode during its last minutes.
 *
 * Only the listing is fetched ahead: nothing of the next episode is opened, buffered or resolved. A resolver link
 * (Comet, Torrentio and the like) asks the viewer's debrid service to unlock the file when it is followed, so it is
 * followed only once the episode is really started, as before.
 *
 * A choice older than [staleMs] (a long pause in the credits, a seek back to rewatch a scene) is not used: Next episode
 * then finds a source as it always did, and the next time the end comes near it is looked for again. So is a choice
 * still being made when it is asked for, and one made for another release group than the one playing then.
 *
 * Main thread only, apart from [choose], which runs on [work].
 */
class NextEpisodePrefetch internal constructor(private val scope: CoroutineScope,
    private val choose: suspend (type: String, metaId: String, videoId: String, bingeGroup: String?) -> SelectedStream?,
    private val work: CoroutineDispatcher = Dispatchers.Default,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val staleMs: Long = STALE_MS) {
    private class Target(val type: String, val metaId: String, val videoId: String, val bingeGroup: String?) {
        fun same(other: Target) = type == other.type && metaId == other.metaId && videoId == other.videoId && bingeGroup == other.bingeGroup
    }
    private class Entry(val target: Target, val startedAt: Long) {
        var job: Job? = null
        var done = false
        var selection: SelectedStream? = null
        var doneAt = 0L
    }
    private var entry: Entry? = null

    /** True while a choice is being made or one is ready for that video (tests, diagnostics). */
    internal fun holds(metaId: String, videoId: String) = entry?.target?.let { it.metaId == metaId && it.videoId == videoId } == true

    /**
     * Finds the source for [videoId] unless that has already been done for this episode and is still fresh. A choice
     * that came to nothing is not tried again until it is stale either: one listing per episode.
     */
    fun prepare(type: String, metaId: String, videoId: String, bingeGroup: String?) {
        val target = Target(type, metaId, videoId, bingeGroup)
        entry?.let { current ->
            if (current.target.same(target) && !stale(current)) return
            current.job?.cancel()
        }
        val fresh = Entry(target, clock())
        entry = fresh
        fresh.job = scope.launch {
            val chosen = try { withContext(work) { choose(type, metaId, videoId, bingeGroup) } }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            if (entry !== fresh) return@launch
            fresh.selection = chosen?.takeIf { it.metaId == metaId && it.videoId == videoId && it.type == type }
            fresh.done = true
            fresh.doneAt = clock()
            fresh.job = null
        }
    }

    /**
     * The source to start for [videoId] in place of finding one, taken once; null when there is none to use and Play
     * finds one as before. Only for an episode started from its beginning, as Next episode does, and only when the
     * release playing is still the one the choice was made for. Any other Play forgets the choice and stops one
     * still being made.
     */
    internal fun claim(type: String, metaId: String, videoId: String, startOver: Boolean, bingeGroup: String?): SelectedStream? {
        val current = entry ?: return null
        // Any Play ends the look ahead: what it was for is now started, or something else is.
        clear()
        if (!current.target.same(Target(type, metaId, videoId, bingeGroup))) return null
        if (!startOver || !current.done || stale(current)) return null
        return current.selection?.withResume(0)
    }

    /** Forgets every choice and stops one being made. */
    fun clear() {
        entry?.job?.cancel()
        entry = null
    }

    private fun stale(entry: Entry) = clock() - (if (entry.done) entry.doneAt else entry.startedAt) > staleMs

    companion object {
        /**
         * How long a chosen source is started without asking again. Long enough for the credits, the countdown and a
         * short pause; short enough that a debrid link listed then has not expired and the cache flags still hold.
         */
        const val STALE_MS = 15 * 60_000L
        /** How close to its end an episode is when the next one is looked for. */
        const val WINDOW_MS = 3 * 60_000L
    }
}

/**
 * Whether the next episode's source should be found now: the episode is in its last [NextEpisodePrefetch.WINDOW_MS]
 * (its last half, for one shorter than twice that) or its credits have begun, and it is playing or has ended. Not
 * while it buffers: the episode on screen has the connection to itself then. Not for live streams or a short clip
 * that is not the episode (nothing follows those by itself).
 */
internal fun nextEpisodeDue(state: PlaybackState, creditsStartMs: Long?): Boolean {
    if (state.live || state.shortSource) return false
    if (state.phase == PlaybackPhase.ENDED) return true
    if (state.phase != PlaybackPhase.PLAYING && state.phase != PlaybackPhase.PAUSED) return false
    val length = state.durationMs.takeIf { it > 0 } ?: return false
    return length - state.positionMs <= minOf(NextEpisodePrefetch.WINDOW_MS, length / 2) ||
        creditsStartMs != null && state.positionMs >= creditsStartMs
}

/**
 * Watches the episode playing and, as its end nears, has [prefetch] find the next one's source. [videoId] is the
 * episode playing, of [details]; nothing happens for a film, the last episode, or an episode not out yet (the same
 * rule as the Next episode button). Where the credits begin is taken from the skip-segment answer the player already
 * has, never asked for here.
 */
@Composable internal fun NextEpisodePrefetchEffect(prefetch: NextEpisodePrefetch, player: PlaybackController,
    details: MediaItem?, videoId: String?, enabled: Boolean) {
    val next = remember(details, videoId) { nextEpisode(details, videoId) }
    val lookup = remember(details, videoId) {
        details?.videos?.firstOrNull { it.id == videoId }?.let { SkipLookup.of(details.type, details.id, it.season, it.episode) }
    }
    LaunchedEffect(prefetch, player, enabled, details?.type, details?.id, videoId, next?.id, lookup) {
        if (!enabled || details == null || next == null) return@LaunchedEffect
        player.state
            .map { state -> nextEpisodeDue(state, lookup?.let { SkipSegmentRepository.cached(it, state.durationMs.takeIf { d -> d > 0 }) }?.creditsStartMs) }
            .distinctUntilChanged()
            .filter { it }
            .collect { prefetch.prepare(details.type, details.id, next.id, player.currentBingeGroup) }
    }
}
