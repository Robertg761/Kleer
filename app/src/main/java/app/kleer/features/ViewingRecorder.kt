package app.kleer.features

import app.kleer.playback.NowPlaying
import app.kleer.playback.PlaybackPhase
import app.kleer.playback.PlaybackState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Writes the viewing log from the player's state: it only watches [state] and [nowPlaying], never sends anything to
 * the core, so playback and its progress reports are exactly as without it.
 *
 * While a title plays (not paused, buffering or a short clip standing in for it), the time it plays is counted on a
 * monotonic [clock]: every [checkpointMs] (memory only, so the day a viewing crosses midnight is split within that),
 * and when it stops playing. The log is written to disk off the main thread ([io]) when playing stops, and every
 * [persistEveryMs] while it goes on, so a killed process loses at most that much.
 */
internal class ViewingRecorder(private val scope: CoroutineScope, private val state: StateFlow<PlaybackState>,
    private val nowPlaying: StateFlow<NowPlaying?>, private val profile: () -> String, private val log: ViewingLog,
    private val clock: () -> Long, private val today: () -> Int, private val io: CoroutineDispatcher,
    private val checkpointMs: Long = 30_000, private val persistEveryMs: Long = 120_000) {
    private var playing: NowPlaying? = null
    private var since = 0L
    private var unsaved = 0L
    private var ticker: Job? = null

    fun start(): Job = scope.launch {
        combine(state, nowPlaying) { s, title -> title.takeIf { s.phase == PlaybackPhase.PLAYING && !s.shortSource } }
            .distinctUntilChanged()
            .collect { title ->
                credit()
                ticker?.cancel(); ticker = null
                val stopped = playing != null
                playing = title
                since = clock()
                if (title != null) ticker = scope.launch {
                    while (true) { delay(checkpointMs); credit(); if (unsaved >= persistEveryMs) persist() }
                } else if (stopped) persist()
            }
    }

    private fun credit() {
        val title = playing ?: return
        val now = clock()
        val ms = now - since
        since = now
        if (ms <= 0) return
        log.add(profile(), today(), title.type, title.metaId, ms)
        unsaved += ms
    }

    private fun persist() {
        unsaved = 0
        scope.launch { withContext(io) { log.flush() } }
    }
}
