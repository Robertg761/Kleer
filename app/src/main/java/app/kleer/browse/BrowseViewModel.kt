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
    val message: String? = null)

class BrowseViewModel internal constructor(private val source: StateFlow<CoreSnapshot>,
    private val dispatch: suspend (CoreCommand) -> Unit, private val scope: CoroutineScope) : ViewModel() {
    constructor(core: CoreFacade) : this(core.state, core::dispatch, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
    private val mutableState = MutableStateFlow(BrowseUiState())
    val state: StateFlow<BrowseUiState> = mutableState.asStateFlow()
    private var mediaType: String? = null
    private var resumeOverride: Long? = null
    private var searchJob: Job? = null
    init { scope.launch { source.collect { snapshot ->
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
    } } }
    private fun send(command: CoreCommand) { scope.launch { dispatch(command) } }
    fun openHome() {
        mutableState.value = state.value.copy(discovering = false, selectedCatalog = null, catalogRows = emptyList(), loading = true, message = null)
        send(CoreCommand.LoadCatalog())
    }
    fun search(query: String) {
        searchJob?.cancel()
        mutableState.value = state.value.copy(query = query, discovering = false, searchRows = emptyList(), loading = query.isNotBlank(), message = null)
        if (query.isNotBlank()) searchJob = scope.launch { dispatch(CoreCommand.Search(query)) }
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
        else send(CoreCommand.LoadCatalog(forceReload = true))
    }
    fun retrySearch() { if (state.value.query.isNotBlank()) send(CoreCommand.Search(state.value.query, forceReload = true)) }
    fun openDetails(type: String, id: String) {
        mediaType = type; resumeOverride = null
        mutableState.value = state.value.copy(metaId = id, videoId = null, details = null, streams = emptyList(), loading = true)
        send(CoreCommand.LoadDetails(type, id))
    }
    fun retryDetails() { val id = state.value.metaId ?: return; send(CoreCommand.LoadDetails(mediaType ?: return, id, forceReload = true)) }
    fun openStreams(type: String, videoId: String) {
        val meta = state.value.details ?: return
        if (meta.type != type) return
        resumeOverride = null
        mutableState.value = state.value.copy(videoId = videoId, streams = emptyList(), loading = true)
        send(CoreCommand.LoadStreams(type, meta.id, videoId))
    }
    fun retryStreams() {
        val meta = state.value.details ?: return
        val video = state.value.videoId ?: return
        send(CoreCommand.LoadStreams(meta.type, meta.id, video, forceReload = true))
    }
    fun resumeAt(positionMs: Long?) { resumeOverride = positionMs?.coerceAtLeast(0) }
    fun selectStream(stream: StreamDescriptor): SelectedStream? {
        val current = state.value
        val meta = current.details ?: return null
        val video = current.videoId ?: return null
        if (current.streams.none { group -> group.streams.any { it === stream } }) return null
        val saved = current.library.firstOrNull { it.id == meta.id && it.type == meta.type && (it.videoId ?: it.id) == video && !it.watched }
        return SelectedStream(meta.type, video, stream, resumeOverride ?: saved?.positionMs ?: 0, meta.id)
    }
    fun setLibrary(type: String, id: String, inLibrary: Boolean) = send(CoreCommand.SetLibraryMembership(type, id, inLibrary))
    fun setWatched(type: String, id: String, watched: Boolean, videoId: String? = null) = send(CoreCommand.SetWatched(type, id, watched, videoId))
    override fun onCleared() { scope.cancel() }
}
