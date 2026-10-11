package app.kleer.browse

import androidx.lifecycle.ViewModel
import app.kleer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Rendering state only. Library, watched state and progress remain owned by the core. */
data class BrowseUiState(
    val addons: List<AddonInfo> = emptyList(), val catalogRows: List<CatalogRow> = emptyList(),
    val query: String = "", val searchRows: List<CatalogRow> = emptyList(),
    val details: MediaItem? = null, val streams: List<StreamGroup> = emptyList(),
    val library: List<LibraryEntry> = emptyList(), val errors: List<CoreError> = emptyList(),
    val loading: Boolean = false, val discovering: Boolean = false,
    val selectedCatalog: CatalogSelection? = null, val metaId: String? = null, val videoId: String? = null,
    val message: String? = null, val recentSearches: List<String> = emptyList(),
    val removedFromLibrary: LibraryEntry? = null)

class BrowseViewModel internal constructor(private val source: StateFlow<CoreSnapshot>,
    private val dispatch: suspend (CoreCommand) -> Unit, private val scope: CoroutineScope) : ViewModel() {
    constructor(core: CoreFacade) : this(core.state, core::dispatch, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
    private val mutableState = MutableStateFlow(BrowseUiState())
    val state: StateFlow<BrowseUiState> = mutableState.asStateFlow()
    private var mediaType: String? = null
    private var resumeOverride: Long? = null
    private var searchJob: Job? = null
    private var membershipJob: Job? = null
    init { scope.launch { source.collect(::project) } }
    private fun project(snapshot: CoreSnapshot) {
        val old = mutableState.value
        val matchingSearch = snapshot.searchQuery == old.query
        val matchingMeta = snapshot.selectedMetaId == old.metaId && old.metaId != null
        val matchingVideo = matchingMeta && snapshot.selectedVideoId == old.videoId && old.videoId != null
        val matchingCatalog = if (old.discovering) snapshot.selectedCatalog == old.selectedCatalog else snapshot.selectedCatalog == null
        mutableState.value = old.copy(
            addons = snapshot.addons, library = snapshot.library, errors = snapshot.errors,
            catalogRows = if (matchingCatalog) snapshot.catalogRows else old.catalogRows,
            searchRows = if (matchingSearch) snapshot.searchRows else old.searchRows,
            details = if (matchingMeta) snapshot.details?.takeIf { it.type == mediaType && it.id == old.metaId } else old.details,
            streams = if (matchingVideo) snapshot.streams.filter { it.videoId == old.videoId && it.type == mediaType } else old.streams,
            loading = snapshot.loading)
    }
    private suspend fun dispatchAndProject(command: CoreCommand) {
        dispatch(command)
        // Cached native loads may leave the snapshot unchanged and emit nothing.
        // Apply it to the current selection; the identity checks also reject late loads.
        project(source.value)
    }
    private fun send(command: CoreCommand) { scope.launch { dispatchAndProject(command) } }
    fun openHome() {
        val cached = source.value.takeIf { it.selectedCatalog == null }
        mutableState.value = state.value.copy(discovering = false, selectedCatalog = null,
            catalogRows = cached?.catalogRows.orEmpty(), loading = cached?.loading ?: true, message = null)
        send(CoreCommand.LoadCatalog())
    }
    fun search(query: String) {
        searchJob?.cancel()
        val normalized = query.trim()
        val cached = source.value.takeIf { it.searchQuery == normalized }
        val recent = if (normalized.isEmpty()) state.value.recentSearches else
            (listOf(normalized) + state.value.recentSearches.filterNot { it.equals(normalized, ignoreCase = true) }).take(8)
        mutableState.value = state.value.copy(query = normalized, discovering = false,
            recentSearches = recent, searchRows = cached?.searchRows.orEmpty(),
            loading = normalized.isNotBlank() && (cached?.loading ?: true), message = null)
        if (normalized.isNotBlank()) searchJob = scope.launch { dispatchAndProject(CoreCommand.Search(normalized)) }
    }
    fun openCatalog(addonKey: String, type: String, id: String, extras: Map<String, String>) {
        val catalog = source.value.addons.firstOrNull { it.key == addonKey && it.enabled }?.catalogs?.firstOrNull { it.type == type && it.id == id }
        val missing = catalog?.requiredExtras.orEmpty().filter { extras[it].isNullOrBlank() }
        if (missing.isNotEmpty()) {
            mutableState.value = state.value.copy(message = "Enter required filters: ${missing.joinToString()}.")
            return
        }
        val selection = CatalogSelection(addonKey, type, id, extras.toMap())
        mutableState.value = state.value.copy(discovering = true, selectedCatalog = selection, catalogRows = emptyList(), loading = true, message = null)
        send(CoreCommand.LoadCatalog(addonKey, type, id, selection.extras))
    }
    fun nextPage() {
        val selected = state.value.selectedCatalog ?: return
        if (source.value.selectedCatalog != selected || source.value.catalogRows.any { it.loading }) return
        // Upstream computes skip from loaded item count and declared extras; never guess a page size.
        send(CoreCommand.LoadCatalog(selected.addonKey, selected.type, selected.catalogId, selected.extras, nextPage = true))
    }
    fun retryCatalog(row: CatalogRow) {
        val selected = state.value.selectedCatalog
        if (state.value.discovering && selected != null) send(CoreCommand.LoadCatalog(selected.addonKey, selected.type, selected.catalogId, selected.extras, forceReload = true))
        else send(CoreCommand.RetryCatalog(row.key))
    }
    fun retrySearch() { if (state.value.query.isNotBlank()) send(CoreCommand.Search(state.value.query, forceReload = true)) }
    fun openDetails(type: String, id: String) {
        mediaType = type; resumeOverride = null
        val cached = source.value.takeIf { it.selectedMetaId == id && it.details?.let { media -> media.id == id && media.type == type } == true }
        mutableState.value = state.value.copy(metaId = id, videoId = null, details = cached?.details,
            streams = emptyList(), loading = cached?.loading ?: true, message = null)
        send(CoreCommand.LoadDetails(type, id))
    }
    fun retryDetails() { val id = state.value.metaId ?: return; send(CoreCommand.LoadDetails(mediaType ?: return, id, forceReload = true)) }
    fun openStreams(type: String, videoId: String) {
        val meta = state.value.details ?: return
        if (meta.type != type) return
        resumeOverride = null
        val cached = source.value.takeIf { it.selectedMetaId == meta.id && it.selectedVideoId == videoId && it.details?.type == type }
        mutableState.value = state.value.copy(videoId = videoId,
            streams = cached?.streams.orEmpty().filter { it.type == type && it.videoId == videoId }, loading = cached?.loading ?: true, message = null)
        send(CoreCommand.LoadStreams(type, meta.id, videoId))
    }
    fun retryStreams() {
        val meta = state.value.details ?: return
        val video = state.value.videoId ?: return
        mutableState.value = state.value.copy(message = null)
        send(CoreCommand.LoadStreams(meta.type, meta.id, video, forceReload = true))
    }
    fun resumeAt(positionMs: Long?) { resumeOverride = positionMs?.coerceAtLeast(0) }
    fun selectStream(stream: StreamDescriptor): SelectedStream? {
        val current = state.value
        val meta = current.details ?: return null
        val video = current.videoId ?: return null
        if (current.streams.none { group -> group.streams.any { it === stream } }) return null
        val saved = current.library.firstOrNull { it.id == meta.id && it.type == meta.type && (it.videoId ?: it.id) == video && it.canResume }
        return SelectedStream(meta.type, video, stream, resumeOverride ?: saved?.positionMs ?: 0, meta.id)
    }
    private fun sendMembership(command: CoreCommand.SetLibraryMembership) {
        val previous = membershipJob
        membershipJob = scope.launch {
            // A fast Undo must reach the core after the pending removal, even across IO dispatchers.
            previous?.join()
            dispatchAndProject(command)
        }
    }
    fun setLibrary(type: String, id: String, inLibrary: Boolean) {
        mutableState.value = state.value.copy(removedFromLibrary = if (inLibrary) null else
            state.value.library.firstOrNull { it.type == type && it.id == id && it.inLibrary })
        sendMembership(CoreCommand.SetLibraryMembership(type, id, inLibrary))
    }
    fun setWatched(type: String, id: String, watched: Boolean, videoId: String? = null) = send(CoreCommand.SetWatched(type, id, watched, videoId))
    fun clearRecentSearches() { mutableState.value = state.value.copy(recentSearches = emptyList()) }
    fun undoLibraryRemoval() {
        val entry = state.value.removedFromLibrary ?: return
        mutableState.value = state.value.copy(removedFromLibrary = null)
        sendMembership(CoreCommand.SetLibraryMembership(entry.type, entry.id, true))
    }
    fun dismissLibraryUndo() { mutableState.value = state.value.copy(removedFromLibrary = null) }
    fun adoptPlaybackTarget(result: QuickPlayResult) {
        mediaType = result.type
        resumeOverride = if (result.startOver) 0 else null
        mutableState.value = state.value.copy(metaId = result.metaId, videoId = result.videoId,
            details = null, streams = emptyList(), message = result.message, loading = false)
        project(source.value)
    }
    fun clearProgress(entry: LibraryEntry) { send(CoreCommand.ClearProgress(entry.type, entry.id)) }
    override fun onCleared() { scope.cancel() }
}
