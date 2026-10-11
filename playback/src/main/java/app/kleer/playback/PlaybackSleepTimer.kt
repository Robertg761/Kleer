package app.kleer.playback

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Application-owned countdown, independent of Activity recreation. */
class PlaybackSleepTimer(private val scope: CoroutineScope, private val onExpire: () -> Unit,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val mutableRemaining = MutableStateFlow<Long?>(null)
    val remainingMs = mutableRemaining.asStateFlow()
    private var work: Job? = null
    fun schedule(durationMs: Long?) {
        require(durationMs == null || durationMs in 1..86_400_000L)
        work?.cancel(); work = null
        mutableRemaining.value = durationMs
        if (durationMs == null) return
        val deadline = nowMs() + durationMs
        work = scope.launch {
            while (true) {
                val remaining = (deadline - nowMs()).coerceAtLeast(0)
                if (remaining == 0L) break
                mutableRemaining.value = remaining
                delay(minOf(remaining, 1_000))
            }
            mutableRemaining.value = null
            onExpire()
        }
    }
}
