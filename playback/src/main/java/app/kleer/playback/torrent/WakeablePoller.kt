package app.kleer.playback.torrent

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs a step every [periodMs], and as soon as possible after [wake]. Wakes never postpone the
 * periodic deadline, and a burst of wakes before a step starts is satisfied by that one step.
 */
internal class WakeablePoller(private val periodMs: Long, private val nowMs: () -> Long) {
    private val signal = Channel<Unit>(Channel.CONFLATED)

    /** Non-blocking and lock-free: safe from the alert thread, reader threads and under monitors. */
    fun wake() { signal.trySend(Unit) }

    /** Exceptions from [step] propagate; callers that must keep polling catch them inside it. */
    suspend fun run(step: (periodic: Boolean) -> Unit) {
        var next = nowMs()
        while (currentCoroutineContext().isActive) {
            signal.tryReceive() // This step observes everything a pending wake asked for.
            val now = nowMs()
            val periodic = now >= next
            if (periodic) next = now + periodMs
            step(periodic)
            withTimeoutOrNull((next - nowMs()).coerceAtLeast(1)) { signal.receive() }
        }
    }
}
