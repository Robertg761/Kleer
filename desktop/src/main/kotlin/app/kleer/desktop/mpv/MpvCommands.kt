package app.kleer.desktop.mpv

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * Synchronous libmpv calls can wait for the next frame. Keep them off
 * the event dispatch thread, in input order. Only replace consecutive, still-pending samples:
 * a button, wheel or key must see the pointer and seek position from before that action.
 */
internal class MpvCommands(scope: CoroutineScope, onFailure: (Exception) -> Unit) {
    enum class Sample { POINTER, SEEK }
    private class Call(val sample: Sample?, var run: () -> Unit)
    private val pending = Channel<Call>(Channel.UNLIMITED)
    private var last: Call? = null
    private val worker = scope.launch(Dispatchers.IO) {
        for (call in pending) {
            val action = synchronized(this@MpvCommands) {
                if (last === call) last = null
                call.run
            }
            ensureActive()
            try {
                action()
            } catch (error: Exception) {
                // A native surface can be waiting for this worker to return on Swing.
                scope.launch { onFailure(error) }
            }
        }
    }

    @Synchronized fun submit(sample: Sample? = null, action: () -> Unit) {
        val previous = last
        if (sample != null && previous?.sample == sample) {
            previous.run = action
        } else {
            val call = Call(sample, action)
            if (pending.trySend(call).isSuccess) last = call
        }
    }

    @Synchronized fun cancel() {
        last = null
        worker.cancel()
        pending.cancel()
    }

    suspend fun join() = worker.join()
}
