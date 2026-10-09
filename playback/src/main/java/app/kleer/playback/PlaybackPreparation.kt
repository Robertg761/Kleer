package app.kleer.playback

import kotlinx.coroutines.*

/** Main-dispatcher owner of async preparation, pending controls, and captured-resource cleanup. */
internal class PlaybackPreparation<T : Any, R>(
    private val scope: CoroutineScope,
    private val cancel: (T) -> Unit,
    private val close: suspend (T) -> Unit,
) {
    private class Lease<T>(val value: T, var disposed: Boolean = false)
    private var generation = 0L
    private var job: Job? = null
    private var owned: Lease<T>? = null
    var positionMs: Long = 0; private set
    var playWhenReady: Boolean = true; private set

    fun seekTo(position: Long) { positionMs = position.coerceAtLeast(0) }
    fun pause() { playWhenReady = false }
    fun play() { playWhenReady = true }
    fun reset(position: Long, initialPlayWhenReady: Boolean) {
        release()
        seekTo(position)
        playWhenReady = initialPlayWhenReady
    }

    fun start(
        position: Long,
        acquire: suspend () -> T,
        resolve: suspend (T) -> R,
        opened: (T) -> Unit = {},
        ready: (T, R) -> Unit,
        failure: (Throwable) -> Unit,
        initialPlayWhenReady: Boolean = true,
    ) {
        reset(position, initialPlayWhenReady)
        val token = generation
        val next = scope.launch(start = CoroutineStart.LAZY) {
            var lease: Lease<T>? = null
            var retained = false
            try {
                lease = Lease(acquire())
                currentCoroutineContext().ensureActive()
                if (token != generation) return@launch
                owned = lease
                opened(lease.value)
                currentCoroutineContext().ensureActive()
                val resolved = resolve(lease.value)
                currentCoroutineContext().ensureActive()
                if (token != generation) return@launch
                ready(lease.value, resolved)
                retained = token == generation
            } catch (_: CancellationException) {
                // Replacement/release owns the UI result; no stale failure escapes.
            } catch (error: Exception) {
                if (token == generation) failure(error)
            } finally {
                if (!retained) lease?.let(::dispose)
            }
        }
        job = next // opened/ready may release synchronously on Main.immediate.
        next.start()
    }

    fun release() {
        generation++
        job?.cancel(); job = null
        owned?.let(::dispose)
        owned = null
    }

    private fun dispose(lease: Lease<T>) {
        if (lease.disposed) return
        lease.disposed = true
        if (owned === lease) owned = null
        cancel(lease.value)
        // The resource owns its blocking dispatcher (TorrentSession.close uses NonCancellable IO).
        // Cleanup outlives the preparation job and touches only the captured old resource.
        scope.launch(NonCancellable) {
            try { close(lease.value) }
            catch (_: Exception) {
                // Coordinator retains failed-release ownership; a subsequent open reports RELEASE.
            }
        }
    }
}
