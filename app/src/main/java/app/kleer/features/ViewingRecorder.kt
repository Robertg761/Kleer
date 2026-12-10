package app.kleer.features

import app.kleer.playback.NowPlaying
import app.kleer.playback.PlaybackPhase
import app.kleer.playback.PlaybackState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Writes the viewing log from the player's state: it only watches [state] and [nowPlaying], never sends anything to
 * the core, so playback and its progress reports are exactly as without it.
 *
 * While a title plays (not paused, buffering or a short clip standing in for it), the time it plays is counted on a
 * monotonic [clock]: every [checkpointMs] (so the day a viewing crosses midnight is split within that), and when it
 * stops playing. One credit is at most twice [checkpointMs] (a process suspended while the phase still said PLAYING
 * does not count the gap). Credits and writes go through [io] (one at a time, in order): the log's file is never read
 * or written on the main thread. The file is written when [persistEveryMs] of playing time is unsaved, and when
 * playback reaches IDLE, ENDED or FAILED; not on every pause or rebuffer. A killed process loses at most that much.
 *
 * [nowPlaying] is never cleared by the player: it is read only while the phase is PLAYING.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ViewingRecorder(private val scope: CoroutineScope, private val state: StateFlow<PlaybackState>,
    private val nowPlaying: StateFlow<NowPlaying?>, private val profile: () -> String, private val log: ViewingLog,
    private val clock: () -> Long, private val today: () -> Int, io: CoroutineDispatcher,
    private val checkpointMs: Long = 30_000, private val persistEveryMs: Long = 120_000) {
    private val disk = io.limitedParallelism(1)
    private var playing: NowPlaying? = null
    private var phase = PlaybackPhase.IDLE
    private var since = 0L
    private var unsaved = 0L
    private var ticker: Job? = null

    /** Collects [state] directly: per player tick it compares a phase and a reference, and allocates nothing. */
    fun start(): Job = scope.launch {
        state.collect { s ->
            val title = if (s.phase == PlaybackPhase.PLAYING && !s.shortSource) nowPlaying.value else null
            val ended = s.phase != phase && (s.phase == PlaybackPhase.IDLE || s.phase == PlaybackPhase.ENDED || s.phase == PlaybackPhase.FAILED)
            phase = s.phase
            if (title === playing) { if (ended) persist(); return@collect }
            credit()
            ticker?.cancel(); ticker = null
            playing = title
            since = clock()
            if (title != null) ticker = scope.launch {
                while (true) { delay(checkpointMs); credit(); if (unsaved >= persistEveryMs) persist() }
            }
            if (ended || unsaved >= persistEveryMs) persist()
        }
    }

    private fun credit() {
        val title = playing ?: return
        val now = clock()
        val ms = (now - since).coerceAtMost(2 * checkpointMs)
        since = now
        if (ms <= 0) return
        val who = profile()
        val day = today()
        unsaved += ms
        scope.launch(disk) { log.add(who, day, title.type, title.metaId, ms) }
    }

    private fun persist() {
        if (unsaved <= 0) return
        unsaved = 0
        scope.launch(disk) { log.flush() }
    }
}
