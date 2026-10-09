package app.kleer.playback

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow

/** Main-dispatcher source subscription, including synchronous StateFlow initial emissions. */
internal class PlaybackSourceObserver(private val scope: CoroutineScope) {
    private var job: Job? = null

    fun <T> observe(states: Flow<T>, changed: (T) -> Unit) {
        close()
        val next = scope.launch(start = CoroutineStart.LAZY) { states.collect { changed(it) } }
        job = next // Publish before an immediate initial value can release/reenter this owner.
        next.start()
    }

    fun close() { job?.cancel(); job = null }
}
