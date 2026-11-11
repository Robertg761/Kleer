package app.kleer.browse

import androidx.lifecycle.ViewModel
import app.kleer.core.*
import app.kleer.playback.DeviceVideoSupport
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
    private val compatible: (StreamDescriptor) -> Boolean = { true },
    /** How long Play waits for every provider before choosing from the ones that have answered. */
    private val providerWaitMs: Long = timeoutMs * 2 / 3,
    /**
     * Once a source that starts at once has arrived, how much longer the providers still out get. Nothing ranks above
     * an instant source except a sharper instant one, so they get a moment to offer it, not the whole wait: on a TV
     * with one addon that never answered, every Play and every next episode sat out the full ten seconds.
     */
    private val instantGraceMs: Long = minOf(1_500, providerWaitMs / 4)) : ViewModel() {
    constructor(core: CoreFacade) : this(core.state, core::dispatchWithResult,
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        compatible = { stream -> compatibilityNote(streamTraits(stream), DeviceVideoSupport.current()) == null })
    private val mutableState = MutableStateFlow(QuickPlayState())
    val state = mutableState.asStateFlow()
    private var generation = 0L
    private var work: Job? = null
    /** Providers that had not answered when the last Play chose its source. With an instant source in hand, they are not waited for again. */
    private var silent: Set<String> = emptySet()
    /** After the provider wait, how much longer Play waits for a first startable source; the rest is left for the answer. */
    private val lateWaitMs = (timeoutMs - providerWaitMs - timeoutMs / 15).coerceAtLeast(0)
    /**
     * Refreshes sources from every provider and starts the best one ([bestSource]): instant before anything that must be
     * downloaded, then the highest resolution this device decodes. [bingeGroup]: the previous episode's release group,
     * so the next episode keeps its quality and audio when that release is still as quick to start.
     */
    fun prepare(type: String, metaId: String, videoId: String, startOver: Boolean,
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
                    fun matches(snapshot: CoreSnapshot) = snapshot !== before && snapshot.selectedMetaId == metaId &&
                        snapshot.selectedVideoId == videoId && !snapshot.detailsLoading &&
                        (snapshot.details?.let { it.id == metaId && it.type == type } == true ||
                            snapshot.errors.any { it.operation == CoreOperation.DETAILS })
                    fun groups(snapshot: CoreSnapshot) = snapshot.streams.filter { it.type == type && it.videoId == videoId }
                    fun settled(snapshot: CoreSnapshot) = matches(snapshot) && groups(snapshot).none { it.loading }
                    // A film's length, or an episode's (specials vary too much to judge by).
                    fun runtime(snapshot: CoreSnapshot) = snapshot.details?.takeIf { it.id == metaId }?.let { details ->
                        val numbered = type != "series" || (details.videos.firstOrNull { it.id == videoId }?.season ?: 0) > 0
                        if (numbered) app.kleer.ui.runtimeMs(details.runtime) else null
                    }
                    fun instant(snapshot: CoreSnapshot) = matches(snapshot) &&
                        bestSource(groups(snapshot), bingeGroup, runtime(snapshot), compatible)?.let { sourceTier(it.display) == 2 &&
                            !tooSmallFor(it.display.quality.sizeBytes, runtime(snapshot)) } == true
                    fun onlySilentOut(snapshot: CoreSnapshot) = instant(snapshot) && groups(snapshot).none { it.loading && it.addonKey !in silent }
                    // Every provider gets a fair chance to answer so a slow provider's better source is not missed.
                    // One that never answers only delays Play until the wait ends; then the answers so far decide.
                    // When none of those can start yet, Play uses the time it has left to wait for the slow provider
                    // instead of giving up on a source that is about to arrive.
                    val fresh = withTimeoutOrNull(providerWaitMs) {
                        val first = source.first { settled(it) || instant(it) }
                        if (settled(first) || onlySilentOut(first)) first
                        else withTimeoutOrNull(instantGraceMs) { source.first { settled(it) || onlySilentOut(it) } }
                            ?: source.value.takeIf(::matches) ?: first
                    }
                        ?: withTimeoutOrNull(lateWaitMs) { source.first { snapshot -> settled(snapshot) ||
                            matches(snapshot) && bestSource(groups(snapshot), bingeGroup, runtime(snapshot), compatible) != null } }
                        ?: source.value.takeIf(::matches) ?: source.first(::matches)
                    silent = groups(fresh).filter { it.loading }.mapTo(HashSet()) { it.addonKey }
                    val stream = bestSource(groups(fresh), bingeGroup, runtime(fresh), compatible)?.stream
                    if (stream != null && fresh.details?.id == metaId) {
                        val entry = fresh.library.firstOrNull { it.type == type && it.id == metaId &&
                            (it.videoId ?: it.id) == videoId && it.canResume }
                        selection = SelectedStream(type, videoId, stream, if (startOver) 0 else entry?.positionMs ?: 0, metaId)
                    } else message = if (rankedSources(groups(fresh)).isNotEmpty())
                        "Nothing is ready to play instantly. Pick a source to download it first."
                        else "No playable source was found. Refresh sources or add a source addon."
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
