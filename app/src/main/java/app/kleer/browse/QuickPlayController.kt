package app.kleer.browse

import androidx.lifecycle.ViewModel
import app.kleer.core.*
import app.kleer.playback.DeviceVideoSupport
import app.kleer.playback.chooseStream
import app.kleer.playback.compatibilityNote
import app.kleer.playback.streamTraits
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class QuickPlayResult(val type: String, val metaId: String, val videoId: String,
    val startOver: Boolean, val selection: SelectedStream?, val message: String? = null) {
    override fun toString() = "QuickPlayResult([private])"
}
data class QuickPlayState(val loading: Boolean = false, val result: QuickPlayResult? = null)

/** Only identities are retained while resolving. A launch is consumed once by the shell. */
class QuickPlayController internal constructor(private val source: StateFlow<CoreSnapshot>,
    private val dispatch: suspend (CoreCommand) -> CoreCommandResult,
    private val scope: CoroutineScope, private val timeoutMs: Long = 15_000,
    private val compatible: (StreamDescriptor) -> Boolean = { true }) : ViewModel() {
    constructor(core: CoreFacade) : this(core.state, core::dispatchWithResult,
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        compatible = { stream -> compatibilityNote(streamTraits(stream), DeviceVideoSupport.current()) == null })
    private val mutableState = MutableStateFlow(QuickPlayState())
    val state = mutableState.asStateFlow()
    private var generation = 0L
    private var work: Job? = null
    /** [bingeGroup]: the previous episode's release group, so the next episode keeps its quality and audio. */
    fun prepare(type: String, metaId: String, videoId: String, startOver: Boolean, preferredAddonKey: String?,
        bingeGroup: String? = null, beforeResolve: suspend () -> Boolean = { true }) {
        cancel()
        val mine = generation
        mutableState.value = QuickPlayState(loading = true)
        work = scope.launch {
            var selection: SelectedStream? = null
            var message: String? = null
            try {
                withTimeout(timeoutMs) {
                    if (!beforeResolve()) {
                        message = "Playback progress could not be saved. Retry saving before continuing."
                        return@withTimeout
                    }
                    val before = source.value
                    val accepted = dispatch(CoreCommand.LoadStreams(type, metaId, videoId, forceReload = true))
                    if (accepted is CoreCommandResult.Failure) {
                        message = "Sources could not be refreshed. Choose a source or try again."
                        return@withTimeout
                    }
                    val fresh = source.first { snapshot ->
                        val groups = snapshot.streams.filter { it.type == type && it.videoId == videoId }
                        val preferred = groups.filter { it.addonKey == preferredAddonKey }
                        val sourcesLoading = (preferred.ifEmpty { groups }).any { it.loading }
                        snapshot !== before && snapshot.selectedMetaId == metaId && snapshot.selectedVideoId == videoId &&
                            !snapshot.detailsLoading && !sourcesLoading &&
                            (snapshot.details?.let { it.id == metaId && it.type == type } == true ||
                                snapshot.errors.any { it.operation == CoreOperation.DETAILS })
                    }
                    // Only reuse the user's chosen provider and its own source order, preferring the same
                    // binge group, then a source this device can decode.
                    val candidates = fresh.streams.filter { it.type == type && it.videoId == videoId && it.addonKey == preferredAddonKey }
                        .flatMap { it.streams }.filter { describeStream(it).playable }
                    val stream = chooseStream(candidates, { it }, bingeGroup, compatible)
                    if (stream != null && fresh.details?.id == metaId) {
                        val entry = fresh.library.firstOrNull { it.type == type && it.id == metaId &&
                            (it.videoId ?: it.id) == videoId && it.canResume }
                        selection = SelectedStream(type, videoId, stream, if (startOver) 0 else entry?.positionMs ?: 0, metaId)
                    } else message = if (preferredAddonKey == null) "Choose a source once to enable quick resume with that provider."
                        else "Your last provider has no playable source. Choose another source."
                }
            } catch (_: TimeoutCancellationException) {
                message = "Sources are taking longer than expected. You can choose a source or retry."
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message = "Sources could not be refreshed. Choose a source or try again." }
            if (mine == generation) mutableState.value = QuickPlayState(result =
                QuickPlayResult(type, metaId, videoId, startOver, selection, message))
        }
    }
    fun consume(result: QuickPlayResult): Boolean {
        if (state.value.result !== result) return false
        mutableState.value = QuickPlayState()
        return true
    }
    fun cancel() {
        generation++
        work?.cancel(); work = null
        mutableState.value = QuickPlayState()
    }
    override fun onCleared() { cancel(); scope.cancel() }
}
