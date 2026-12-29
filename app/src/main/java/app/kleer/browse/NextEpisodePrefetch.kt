package app.kleer.browse

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import app.kleer.core.CoreSnapshot
import app.kleer.core.MediaItem
import app.kleer.core.SelectedStream
import app.kleer.playback.PlaybackController
import app.kleer.playback.PlaybackPhase
import app.kleer.playback.PlaybackState
import app.kleer.player.SkipLookup
import app.kleer.player.SkipSegmentRepository
import app.kleer.player.SkipSegments
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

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
 * Asking for the next episode's listing moves the core's page away from the episode playing, whose own list the title's
 * page then keeps as it was ([BrowseViewModel]). So that list is complete first: the look waits up to [settleMs] for
 * every provider of the episode playing to have answered. Once playback ends the countdown gets the whole window
 * to find the next episode, even if a provider of the old one never answers. While still playing, a timeout leaves
 * the page alone and the next trigger tries again. When the core already holds the next episode's listing, it is
 * ranked again rather than asked for, while it is younger than [staleMs] counted from when it was loaded (or first
 * seen by a look); an older one is loaded again by the look, never by Next episode at the last second.
 *
 * A choice older than [staleMs] (a long pause in the credits, a seek back to rewatch a scene) is not used: Next episode
 * then finds a source as it always did, and the next trigger (the player still in the episode's last minutes) looks
 * again. So is one made for another release group than the one playing then, one made under other ranking inputs
 * ([rankingFingerprint]: the viewer's languages, the addons on), and a look still waiting for the episode playing's
 * providers. A look already asking for the next episode's listing is joined: Next episode waits for its answer rather
 * than asking from zero. A choice taken stays until its Play is done ([release]), so a second press finds it again.
 * Leaving the player without starting it forgets it ([QuickPlayController.cancel], [NextEpisodePrefetchEffect]).
 *
 * Main thread only, apart from [choose] and the wait for the listing to settle, which run on [work].
 */
class NextEpisodePrefetch internal constructor(private val scope: CoroutineScope,
    private val source: StateFlow<CoreSnapshot>,
    /**
     * [reuse]: the core already holds [videoId]'s listing and it is fresh; rank it without asking for it again.
     * [reload]: the core holds it but it is older than [staleMs]; ask every provider again.
     */
    private val choose: suspend (type: String, metaId: String, videoId: String, bingeGroup: String?, reuse: Boolean,
        reload: Boolean) -> SelectedStream?,
    private val work: CoroutineDispatcher = Dispatchers.Default,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val staleMs: Long = STALE_MS,
    private val settleMs: Long = SETTLE_MS,
    private val fingerprint: () -> Any? = { rankingFingerprint(source.value) }) {
    private class Target(val type: String, val metaId: String, val videoId: String, val bingeGroup: String?) {
        fun same(type: String, metaId: String, videoId: String, bingeGroup: String?) =
            this.type == type && this.metaId == metaId && this.videoId == videoId && this.bingeGroup == bingeGroup
    }
    private class Entry(val target: Target, val startedAt: Long, val inputs: Any?) {
        var job: Job? = null
        var claimed = false
        /** Past the wait for the episode playing's providers: the next episode's listing is being asked for. */
        var asking = false
        var done = false
        var selection: SelectedStream? = null
        var doneAt = 0L
        /** When the listing the choice is ranked from was loaded (or first seen by a look). */
        @Volatile var listedAt: Long? = null
    }
    private var entry: Entry? = null
    private class Listed(val metaId: String, val videoId: String, val at: Long)
    /** When the core's listing of a next episode was last asked for by a look, or first seen by one. Kept by [clear]. */
    @Volatile private var listed: Listed? = null
    private fun listedAt(metaId: String, videoId: String): Long =
        listed?.takeIf { it.metaId == metaId && it.videoId == videoId }?.at ?: clock().also { listed = Listed(metaId, videoId, it) }
    /** True while a choice is being made or one is ready for that video (tests, diagnostics). */
    internal fun holds(metaId: String, videoId: String) = entry?.target?.let { it.metaId == metaId && it.videoId == videoId } == true

    /**
     * Finds the source for [videoId] unless that has already been done for this episode and is still fresh. A choice
     * that came to nothing is not tried again until it is stale either: one listing per episode. Cheap when there is
     * nothing to do: it is called on every player update in the episode's last minutes.
     */
    fun prepare(type: String, metaId: String, videoId: String, bingeGroup: String?, ended: Boolean = false) {
        entry?.let { current ->
            if (current.target.same(type, metaId, videoId, bingeGroup) && !stale(current)) {
                // End only interrupts the wait for the previous listing. Keep a request already in flight.
                if (!ended || current.asking || current.done || current.claimed) return
            }
            current.job?.cancel()
        }
        val fresh = Entry(Target(type, metaId, videoId, bingeGroup), clock(), fingerprint())
        entry = fresh
        fresh.job = scope.launch {
            val chosen = try {
                val before = source.value
                if (!ended && !(before.selectedMetaId == metaId && before.selectedVideoId == videoId) && !settled(before)) {
                    val ready = withContext(work) { withTimeoutOrNull(settleMs) { source.first(::settled) } }
                    if (entry !== fresh) return@launch
                    if (ready == null) { entry = null; return@launch }
                }
                // Set on the same dispatcher as prepare/claim, before dispatching any provider request.
                fresh.asking = true
                withContext(work) {
                    val holds = source.value.let { it.selectedMetaId == metaId && it.selectedVideoId == videoId }
                    // A listing the core already holds is ranked again only while it is fresh, counted from when it
                    // was loaded (or first seen here); an older one is loaded again (its links may have expired).
                    val seen = if (holds) listedAt(metaId, videoId) else null
                    val reuse = seen != null && clock() - seen <= staleMs
                    val askedAt = clock()
                    if (!reuse) listed = Listed(metaId, videoId, askedAt)
                    fresh.listedAt = if (reuse) seen!! else askedAt
                    choose(type, metaId, videoId, bingeGroup, reuse, holds && !reuse)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            if (entry !== fresh) return@launch
            fresh.selection = chosen?.takeIf { it.metaId == metaId && it.videoId == videoId && it.type == type }
            fresh.done = true
            // Its age is the listing's: a choice ranked again from an old listing is not fresh.
            fresh.doneAt = fresh.listedAt ?: clock()
            fresh.job = null
        }
    }

    /**
     * What [claim] hands Play: [ready] when the choice is made (Play shows it is loading, not finding a source);
     * otherwise [await] waits for the look being made. [await] answers null when there is nothing to use, and Play
     * then finds a source as before.
     */
    internal class Claimed(val ready: Boolean, private val take: suspend () -> SelectedStream?) {
        suspend fun await(): SelectedStream? = take()
    }

    /**
     * The source to start for [videoId] in place of finding one; null when there is none to use and Play finds one as
     * before. Only for an episode started from its beginning, as Next episode does, only when the release playing is
     * still the one the choice was made for, and only when nothing Play ranks by has changed since. A look already
     * asking for [videoId]'s listing is joined; one still waiting for the episode playing's providers is stopped. A
     * choice handed over stays until [release] (its Play is done) or [clear], so the same Play pressed again gets it
     * again. Any other Play forgets the choice and stops one still being made.
     */
    internal fun claim(type: String, metaId: String, videoId: String, startOver: Boolean, bingeGroup: String?): Claimed? {
        val current = entry ?: return null
        // Any other Play ends the look ahead: something else is started.
        if (!current.target.same(type, metaId, videoId, bingeGroup) || !startOver || stale(current) ||
            current.inputs != fingerprint() || !current.done && !current.asking) {
            clear()
            return null
        }
        current.claimed = true
        if (current.done) return current.selection?.let { chosen -> Claimed(ready = true) { chosen.withResume(0) } }
            ?: run { clear(); null }
        val job = current.job
        return Claimed(ready = false) {
            job?.join()
            // Still the same look, finished, and nothing Play ranks by changed while it ran.
            current.takeIf { entry === it && it.done && it.inputs == fingerprint() }?.selection?.withResume(0)
        }
    }

    /** The Play [claim] handed a choice to for [videoId] is done (started or failed): the choice is forgotten. */
    internal fun release(metaId: String, videoId: String) { if (holds(metaId, videoId)) clear() }

    /** QuickPlay owns a claimed lookup until it consumes the result or cancels preparation. */
    internal fun playerLeft() { if (entry?.claimed != true) clear() }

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
        /** How long a look waits for the episode playing's own providers to have answered before it moves the core on. */
        const val SETTLE_MS = 30_000L

        /** No provider of the listing the core holds is still loading. */
        private fun settled(snapshot: CoreSnapshot) = !snapshot.streamsLoading && snapshot.streams.none { it.loading }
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
 * Where [lookup]'s credits begin, from the skip-segment answer the player already has, never asked for here. Read
 * once per length (the answer is kept per minute of length) and, while there is none yet, again every
 * [RECHECK_MS] of playback: the player's own lookup may answer later. Nothing is built on the other player updates.
 */
internal class CreditsStart(private val lookup: SkipLookup,
    private val read: (SkipLookup, Long?) -> SkipSegments? = SkipSegmentRepository::cached) {
    private var minute = Long.MIN_VALUE
    private var readAt = Long.MIN_VALUE
    private var found: SkipSegments? = null
    fun at(state: PlaybackState): Long? {
        val duration = state.durationMs.takeIf { it > 0 }
        val lengthMinute = duration?.div(60_000) ?: -1
        val due = lengthMinute != minute || found == null && (state.positionMs - readAt >= RECHECK_MS || state.positionMs < readAt)
        if (due) {
            minute = lengthMinute
            readAt = state.positionMs
            found = read(lookup, duration)
        }
        return found?.creditsStartMs
    }
    companion object { const val RECHECK_MS = 10_000L }
}

/**
 * Watches the episode playing and, as its end nears, has [prefetch] find the next one's source. [videoId] is the
 * episode playing, of [details]; nothing happens for a film, the last episode, or an episode not out yet (the same
 * rule as the Next episode button). Every player update in the window asks again, which costs nothing while the choice
 * is fresh: a look that was skipped, went stale in a long pause or was made for another release is then made anew.
 * Leaving the player without starting the next episode forgets the choice. Nothing is looked for while the player holds a
 * direct source (a Real-Debrid file, a download): [details] is then whatever title page was open before, not what plays.
 */
@Composable internal fun NextEpisodePrefetchEffect(prefetch: NextEpisodePrefetch, player: PlaybackController,
    details: MediaItem?, videoId: String?, enabled: Boolean) {
    val next = remember(details, videoId) { nextEpisode(details, videoId) }
    val credits = remember(details, videoId) {
        details?.videos?.firstOrNull { it.id == videoId }?.let { SkipLookup.of(details.type, details.id, it.season, it.episode) }
            ?.let { CreditsStart(it) }
    }
    val direct by player.directSource.collectAsState()
    DisposableEffect(prefetch) { onDispose { prefetch.playerLeft() } }
    LaunchedEffect(prefetch, player, enabled, direct, details?.type, details?.id, videoId, next?.id, credits) {
        if (!enabled || direct != null || details == null || next == null) return@LaunchedEffect
        lookAheadWhileDue(player.state, credits) { ended ->
            prefetch.prepare(details.type, details.id, next.id, player.currentBingeGroup, ended)
        }
    }
}

/** Calls [prepare] on every player update while [nextEpisodeDue]; [NextEpisodePrefetch.prepare] makes that cheap. */
internal suspend fun lookAheadWhileDue(states: Flow<PlaybackState>, credits: CreditsStart?, prepare: (ended: Boolean) -> Unit) =
    states.collect { state -> if (nextEpisodeDue(state, credits?.at(state))) prepare(state.phase == PlaybackPhase.ENDED) }
