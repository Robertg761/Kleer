package app.kleer.player

import app.kleer.playback.PlaybackPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Settings storage health is independent of native playback-history storage health. */
internal data class PlaybackSettingsState(
    val ready: Boolean = false,
    val reading: Boolean = false,
    val saving: Boolean = false,
    val readFailure: Throwable? = null,
    val saveFailure: Throwable? = null,
)

/** Call on the application owner's dispatcher; callers may cancel their await independently. */
internal class PlaybackSettingsCoordinator(
    private val scope: CoroutineScope,
    private val preferences: Flow<PlaybackPreferences>,
    private val currentPreferences: () -> PlaybackPreferences,
    private val applyPreferences: (PlaybackPreferences) -> Unit,
    private val load: suspend () -> Result<PlaybackPreferences>,
    private val save: suspend (PlaybackPreferences) -> Result<Unit>,
) {
    private val mutableState = MutableStateFlow(PlaybackSettingsState())
    val state: StateFlow<PlaybackSettingsState> = mutableState.asStateFlow()
    private var initialization: Deferred<Unit>? = null
    private var readRetry: Job? = null
    private var accepted = currentPreferences()
    private var acceptedRevision = 0L
    private var latestWriteId = 0L
    private var latestQueued: PlaybackPreferences? = null
    private data class Write(val id: Long, val preferences: PlaybackPreferences)
    private val writes = Channel<Write>(Channel.CONFLATED)

    fun initialize(): Deferred<Unit> {
        initialization?.let { return it }
        // Subscribe before loading so a decision during a suspended read cannot be overwritten.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            // Emissions are notifications: their payload may lag the synchronous controller value.
            preferences.collect { accept(currentPreferences()) }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            // Never cancel an in-flight DataStore transaction to save a newer snapshot.
            for (write in writes) {
                val result = storageResult { save(write.preferences) }
                val latest = write.id == latestWriteId
                mutableState.value = mutableState.value.copy(
                    saving = !latest,
                    saveFailure = if (result.isFailure) result.exceptionOrNull()
                        else if (latest) null else mutableState.value.saveFailure,
                )
            }
        }
        val initial = scope.async(start = CoroutineStart.LAZY) {
            readPreferences()
            mutableState.value = mutableState.value.copy(ready = true)
        }
        initialization = initial
        initial.start()
        return initial
    }

    fun retryRead(): Job? {
        val initial = initialize()
        if (!initial.isCompleted) return initial
        readRetry?.takeIf { it.isActive }?.let { return it }
        if (mutableState.value.readFailure == null) return null
        return scope.launch(start = CoroutineStart.LAZY) { readPreferences() }.also {
            readRetry = it
            it.start()
        }
    }

    fun retrySave() {
        if (mutableState.value.saveFailure == null) return
        // Read the actual controller value even if its change notification has not resumed yet.
        accept(currentPreferences())
        if (mutableState.value.saving && latestQueued == accepted) return
        enqueue(accepted)
    }

    private fun accept(next: PlaybackPreferences) {
        if (next == accepted) return
        accepted = next
        acceptedRevision++
        enqueue(next)
    }

    private fun enqueue(next: PlaybackPreferences) {
        latestQueued = next
        mutableState.value = mutableState.value.copy(saving = true)
        writes.trySend(Write(++latestWriteId, next))
    }

    private suspend fun readPreferences() {
        mutableState.value = mutableState.value.copy(reading = true)
        val result = storageResult(load)
        // An accepted decision anywhere since startup also wins over a later retry's old disk value.
        accept(currentPreferences())
        result.getOrNull()?.let { loaded ->
            if (acceptedRevision == 0L) {
                // Suppress only the loaded echo. An immediate actual-speed correction differs and saves.
                accepted = loaded
                applyPreferences(loaded)
                // Feedback can return to the original value and be conflated out of the flow.
                accept(currentPreferences())
            }
        }
        mutableState.value = mutableState.value.copy(
            reading = false,
            readFailure = result.exceptionOrNull(),
        )
    }

    private suspend fun <T> storageResult(operation: suspend () -> Result<T>): Result<T> = try {
        operation().also { result ->
            (result.exceptionOrNull() as? CancellationException)?.let { throw it }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }
}
