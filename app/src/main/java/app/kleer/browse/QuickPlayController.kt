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
/** [prepared]: the source was found ahead of time ([NextEpisodePrefetch]); nothing is being looked for. */
data class QuickPlayState(val loading: Boolean = false, val result: QuickPlayResult? = null, val prepared: Boolean = false)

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
    private val instantGraceMs: Long = minOf(1_500, providerWaitMs / 4),
    /**
     * How long Play waits for the providers when it knows the source the video was last played from. That source is
     * started as soon as a provider lists it again, and as it was saved when this wait runs out with nothing better:
     * after a night idle a provider can take longer than the whole time Play has, and the viewer was sent to the
     * source list to pick again what they were already watching.
     */
    private val savedWaitMs: Long = minOf(providerWaitMs, timeoutMs * 2 / 5),
    /** Where [nextEpisode] ranks what it finds: off the main thread, which is drawing the episode still playing. */
    prefetchWork: CoroutineDispatcher = Dispatchers.Default,
    /** How long [nextEpisode] waits for the episode playing's providers before moving the core's page on. */
    prefetchSettleMs: Long = NextEpisodePrefetch.SETTLE_MS,
    clock: () -> Long = { System.nanoTime() / 1_000_000 }) : ViewModel() {
    constructor(core: CoreFacade) : this(core.state, core::dispatchWithResult,
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        compatible = { stream -> compatibilityNote(streamTraits(stream), DeviceVideoSupport.current()) == null })
    private val mutableState = MutableStateFlow(QuickPlayState())
    val state = mutableState.asStateFlow()
    private var generation = 0L
    private var work: Job? = null
    /** Providers that had not answered when the last Play chose its source. With an instant source in hand, they are not waited for again. */
    @Volatile private var silent: Set<String> = emptySet()
    /** The next episode's source, found while the one before it plays; [prepare] starts it without looking again. */
    val nextEpisode = NextEpisodePrefetch(scope, source, { type, metaId, videoId, bingeGroup, reuse, reload ->
        // Never Play's own refresh: that would empty the title's page under the episode still playing.
        resolve(type, metaId, videoId, startOver = true, bingeGroup = bingeGroup, refresh = false, reuse = reuse,
            reload = reload).selection
    }, prefetchWork, clock, settleMs = prefetchSettleMs)
    /** After the provider wait, how much longer Play waits for a first startable source; the rest is left for the answer. */
    private val lateWaitMs = (timeoutMs - providerWaitMs - timeoutMs / 15).coerceAtLeast(0)
    /**
     * Refreshes sources from every provider and starts the one the video was last played from when it is still on offer
     * ([rememberedSource]), or else the best one ([bestSource]): instant before anything that must be downloaded,
     * a release in the viewer's language before one made for another market, then the highest resolution this device
     * decodes. When the providers cannot be asked, do not answer in time or no longer vouch for anything, the source
     * played last is started as the core saved it: its link is resolved again by its addon, and only if that fails
     * does the viewer see the source list. [bingeGroup]: the previous episode's release group, so the next episode
     * keeps its quality and audio when that release is still as quick to start.
     */
    fun prepare(type: String, metaId: String, videoId: String, startOver: Boolean,
        bingeGroup: String? = null, beforeResolve: suspend () -> Boolean = { true }) {
        stop()
        val mine = generation
        val claimed = nextEpisode.claim(type, metaId, videoId, startOver, bingeGroup)
        mutableState.value = QuickPlayState(loading = true, prepared = claimed?.ready == true)
        work = scope.launch {
            var used = false
            // A look still being made is waited for; once it has a source, the shell shows loading, not finding.
            val prepared: (suspend () -> SelectedStream?)? = claimed?.let { claim -> suspend {
                claim.await()?.also {
                    used = true
                    if (mine == generation && !claim.ready) mutableState.value = QuickPlayState(loading = true, prepared = true)
                }
            } }
            val result = resolve(type, metaId, videoId, startOver, bingeGroup, refresh = true, beforeResolve, prepared)
            if (mine == generation) mutableState.value = QuickPlayState(result = result, prepared = used)
        }
    }
    /**
     * What [prepare] starts. [refresh]: Play's own fresh listing (the title's page reloads with it); without it the
     * video's sources are asked for beside what the page shows, as [nextEpisode] does while an episode plays.
     * [prepared]: a source chosen the same way ahead of time (null from it: none, and Play looks as below); it is
     * asked for once [beforeResolve] is done.
     * [reuse]: the core already holds the video's listing; it is ranked as it is, not asked for again.
     * [reload]: the listing the core holds is too old; it is asked for again from every provider (the look-ahead only).
     */
    private suspend fun resolve(type: String, metaId: String, videoId: String, startOver: Boolean, bingeGroup: String?,
        refresh: Boolean, beforeResolve: suspend () -> Boolean = { true }, prepared: (suspend () -> SelectedStream?)? = null,
        reuse: Boolean = false, reload: Boolean = false): QuickPlayResult {
        var selection: SelectedStream? = null
        var message: String? = null
        // The source this video was last played from, as the core saved it then; and that copy itself when it can
        // be started as it is: a link its addon resolves again. A saved torrent is only ever matched to a listing.
        var saved: StreamDescriptor? = null
        var asSaved: StreamDescriptor? = null
        fun resumeMs(snapshot: CoreSnapshot) = if (startOver) 0 else snapshot.library.firstOrNull { it.type == type &&
            it.id == metaId && (it.videoId ?: it.id) == videoId && it.canResume }?.positionMs ?: 0
        try {
            withTimeout(timeoutMs) {
                if (!beforeResolve()) {
                    message = "Playback progress could not be saved. Retry saving before continuing."
                    return@withTimeout
                }
                val chosen = prepared?.invoke()
                if (chosen != null) {
                    // The listing it came from is what the player falls back on if it does not start. When the
                    // page was refreshed since (Refresh sources), it is asked for again; nothing waits for it.
                    val now = source.value
                    if (now.selectedMetaId != metaId || now.selectedVideoId != videoId)
                        dispatch(CoreCommand.LoadStreams(type, metaId, videoId))
                    selection = chosen
                    return@withTimeout
                }
                val before = source.value
                // Only from an addon that is still installed and on: a reconnected provider is a new addon.
                saved = before.rememberedStreams.firstOrNull { it.type == type && it.metaId == metaId && it.videoId == videoId }
                    ?.stream?.takeIf { stream -> before.addons.any { it.key == stream.addonKey && it.enabled } &&
                        describeStream(stream).playable && compatible(stream) }
                asSaved = saved?.takeIf { describeStream(it).kind == "Direct video" }
                val accepted = if (reuse) CoreCommandResult.Success
                    else dispatch(CoreCommand.LoadStreams(type, metaId, videoId, forceReload = refresh || reload))
                if (accepted is CoreCommandResult.Failure) {
                    message = "Sources could not be refreshed. Choose a source or try again."
                    return@withTimeout
                }
                fun matches(snapshot: CoreSnapshot) = (reuse || snapshot !== before) && snapshot.selectedMetaId == metaId &&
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
                // One ranking per state: the conditions below each ask about the same list.
                var rankedFor: CoreSnapshot? = null
                var rankedList: List<RankedSource> = emptyList()
                fun wanted(snapshot: CoreSnapshot) = wantedLanguages(snapshot.details?.takeIf { it.id == metaId }?.country)
                fun ranked(snapshot: CoreSnapshot): List<RankedSource> {
                    if (rankedFor !== snapshot) {
                        rankedList = rankedSources(groups(snapshot), wanted(snapshot))
                        rankedFor = snapshot
                    }
                    return rankedList
                }
                fun best(snapshot: CoreSnapshot) = bestSource(ranked(snapshot), bingeGroup, runtime(snapshot), compatible)
                fun again(snapshot: CoreSnapshot) = rememberedSource(ranked(snapshot), saved, runtime(snapshot), compatible)
                fun instant(snapshot: CoreSnapshot) = matches(snapshot) &&
                    best(snapshot)?.let { sourceTier(it.display) == 2 &&
                        !tooSmallFor(it.display.quality.sizeBytes, runtime(snapshot)) } == true
                // The source played last is listed again: nothing a slower provider brings would be started instead.
                fun back(snapshot: CoreSnapshot) = matches(snapshot) && again(snapshot) != null
                fun onlySilentOut(snapshot: CoreSnapshot) = instant(snapshot) && groups(snapshot).none { it.loading && it.addonKey !in silent }
                // Every provider gets a fair chance to answer so a slow provider's better source is not missed.
                // One that never answers only delays Play until the wait ends; then the answers so far decide.
                // When none of those can start yet, Play uses the time it has left to wait for the slow provider
                // instead of giving up on a source that is about to arrive. With a source saved from last time,
                // that time is not spent: the saved source is what would be started in the end.
                val fresh = withTimeoutOrNull(if (asSaved != null) savedWaitMs else providerWaitMs) {
                    val first = source.first { settled(it) || instant(it) || back(it) }
                    if (settled(first) || back(first) || onlySilentOut(first)) first
                    else withTimeoutOrNull(instantGraceMs) { source.first { settled(it) || onlySilentOut(it) || back(it) } }
                        ?: source.value.takeIf(::matches) ?: first
                }
                    ?: if (asSaved != null) source.value.takeIf(::matches)
                    else withTimeoutOrNull(lateWaitMs) { source.first { snapshot -> settled(snapshot) ||
                        matches(snapshot) && best(snapshot) != null } }
                        ?: source.value.takeIf(::matches) ?: source.first(::matches)
                if (fresh == null) return@withTimeout // Nothing has answered: the saved source is started below.
                // Play's own memory: a look ahead leaves it as the last Play set it.
                if (refresh) silent = groups(fresh).filter { it.loading }.mapTo(HashSet()) { it.addonKey }
                val top = best(fresh)
                val was = saved
                // Its provider has not answered yet. The saved copy is started rather than something else, unless
                // it was made for another market and a release in the viewer's language is ready.
                val unanswered = asSaved?.takeIf { copy -> groups(fresh).none { it.addonKey == copy.addonKey && !it.loading } &&
                    !(top?.foreign == false && foreignAmong(ranked(fresh), copy, wanted(fresh))) }
                val stream = again(fresh)?.stream ?: unanswered ?: top?.stream
                    // Nothing can start at once. What played last is still the best guess: its provider has only
                    // stopped vouching for it, and it comes with a link made now.
                    ?: was?.let { ranked(fresh).firstOrNull { listed -> sameRelease(was, listed.stream) }?.stream }
                if (stream != null && fresh.details?.id == metaId) selection = SelectedStream(type, videoId, stream, resumeMs(fresh), metaId)
                else message = if (ranked(fresh).isNotEmpty())
                    "Nothing is ready to play instantly. Pick a source to download it first."
                    else "No playable source was found. Refresh sources or add a source addon."
            }
        } catch (_: TimeoutCancellationException) {
            message = "Sources are taking longer than expected. You can choose a source or retry."
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { message = "Sources could not be refreshed. Choose a source or try again." }
        // No answer, no time left, or nothing on offer that can start: what played last is started as it was
        // saved. If that fails too, the player says so and offers the source list.
        val copy = asSaved
        if (selection == null && copy != null) {
            selection = SelectedStream(type, videoId, copy, resumeMs(source.value), metaId)
            message = null
        }
        return QuickPlayResult(type, metaId, videoId, startOver, selection, message)
    }
    fun consume(result: QuickPlayResult): Boolean {
        if (state.value.result !== result) return false
        // Its Play is done: a choice made ahead for it is not handed over again.
        nextEpisode.release(result.metaId, result.videoId)
        mutableState.value = QuickPlayState()
        return true
    }
    /** Stops a Play being prepared and forgets the next episode's source found ahead: the shell is leaving it. */
    fun cancel() {
        stop()
        nextEpisode.clear()
    }
    private fun stop() {
        generation++
        work?.cancel(); work = null
        mutableState.value = QuickPlayState()
    }
    override fun onCleared() { cancel(); scope.cancel() }
}
