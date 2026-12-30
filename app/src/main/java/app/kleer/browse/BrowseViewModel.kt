package app.kleer.browse

import androidx.lifecycle.ViewModel
import androidx.lifecycle.SavedStateHandle
import app.kleer.core.*
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.coroutines.flow.*

/** Rendering state only. Library, watched state and progress remain owned by the core. */
data class BrowseUiState(
    val addons: List<AddonInfo> = emptyList(), val catalogRows: List<CatalogRow> = emptyList(),
    val query: String = "", val searchRows: List<CatalogRow> = emptyList(),
    val details: MediaItem? = null, val streams: List<StreamGroup> = emptyList(),
    val library: List<LibraryEntry> = emptyList(), val errors: List<CoreError> = emptyList(),
    val loading: Boolean = false, val discovering: Boolean = false,
    val detailsLoading: Boolean = false, val streamsLoading: Boolean = false, val searchLoading: Boolean = false,
    val catalogLoading: Boolean = false, val catalogHasNextPage: Boolean = false,
    val selectedCatalog: CatalogSelection? = null, val metaId: String? = null, val videoId: String? = null,
    val message: String? = null, val recentSearches: List<String> = emptyList(),
    val removedFromLibrary: LibraryEntry? = null,
    /** A title just taken out of Continue Watching while Undo is still offered: its place is not cleared yet. */
    val clearedProgress: LibraryEntry? = null,
    /** Search's trending suggestions when a feature filter stays out of Search; null: they come from [catalogRows]. */
    val searchTrendingRows: List<CatalogRow>? = null,
    /** Home's episode shortcut opens the title at its episode list, without selecting a video for playback. */
    val startAtEpisodes: Boolean = false)

/** Where recent searches outlive the process; kept on this device only. */
interface RecentSearchStore {
    fun load(): List<String>
    fun save(searches: List<String>)
}

/** App-private preferences; one search per line, newest first. */
class PreferencesRecentSearchStore(context: android.content.Context) : RecentSearchStore {
    private val preferences = context.applicationContext.getSharedPreferences("kleer_recent_searches", android.content.Context.MODE_PRIVATE)
    override fun load(): List<String> = preferences.getString("searches", null)?.split('\n')?.filter { it.isNotBlank() }.orEmpty()
    override fun save(searches: List<String>) = preferences.edit().putString("searches", searches.joinToString("\n") { it.replace('\n', ' ') }).apply()
}

class BrowseViewModel internal constructor(private val source: StateFlow<CoreSnapshot>,
    private val dispatch: suspend (CoreCommand) -> Unit, private val scope: CoroutineScope,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    private val recentStore: RecentSearchStore? = null,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    contentFilters: app.kleer.features.BrowseFilters = app.kleer.features.BrowseFilters.None,
    private val dispatchMembership: (suspend (CoreCommand.SetLibraryMembership) -> CoreCommandResult)? = null) : ViewModel() {
    /** The video this page last asked the core for the sources of, and when ([openStreams]'s kept list is that old). */
    private var listed: Pair<String, Long>? = null
    private fun asked(metaId: String, videoId: String) { listed = "$metaId/$videoId" to clock() }
    constructor(core: CoreFacade, savedStateHandle: SavedStateHandle = SavedStateHandle(), recentStore: RecentSearchStore? = null) :
        this(core.state, core::dispatch, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), savedStateHandle,
            recentStore, dispatchMembership = core::dispatchWithResult)
    /** The app's own: with the feature modules' browse filters ([app.kleer.features.ContentFilter]). */
    internal constructor(core: CoreFacade, savedStateHandle: SavedStateHandle, recentStore: RecentSearchStore?, context: android.content.Context) :
        this(core.state, core::dispatch, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), savedStateHandle,
            recentStore, contentFilters = app.kleer.features.FeatureRegistry.browseFilters(core, context), dispatchMembership = core::dispatchWithResult)
    private fun restoredCatalog(): CatalogSelection? {
        val addon = savedStateHandle.get<String>("browse.catalog.addon") ?: return null
        val type = savedStateHandle.get<String>("browse.catalog.type") ?: return null
        val id = savedStateHandle.get<String>("browse.catalog.id") ?: return null
        // Android saved older selections as maps. Desktop SavedStateHandle accepts strings on every platform.
        val extras = when (val value = savedStateHandle.get<Any>("browse.catalog.extras")) {
            is String -> runCatching { Json.decodeFromString<Map<String, String>>(value) }.getOrNull()
            is Map<*, *> -> value.entries.mapNotNull { (k, v) -> if (k is String && v is String) k to v else null }.toMap()
            else -> null
        }.orEmpty()
        val selections = when (val value = savedStateHandle.get<Any>("browse.catalog.selections")) {
            is String -> runCatching { Json.decodeFromString<Map<String, List<String>>>(value) }.getOrNull()
            is Map<*, *> -> value.entries.mapNotNull { (k, v) ->
                if (k is String && v is List<*>) k to v.filterIsInstance<String>() else null
            }.toMap()
            else -> null
        }.orEmpty()
        return CatalogSelection(addon, type, id, extras, selections)
    }
    private val mutableState = MutableStateFlow(BrowseUiState(
        query = savedStateHandle["browse.query"] ?: "",
        detailsLoading = savedStateHandle.get<String>("browse.meta") != null,
        streamsLoading = savedStateHandle.get<String>("browse.video") != null,
        selectedCatalog = restoredCatalog(), discovering = restoredCatalog() != null,
        metaId = savedStateHandle["browse.meta"], videoId = savedStateHandle["browse.video"],
        startAtEpisodes = savedStateHandle["browse.episodes"] ?: false,
        recentSearches = runCatching { recentStore?.load() }.getOrNull().orEmpty().take(8)))
    val state: StateFlow<BrowseUiState> = mutableState.asStateFlow()
    private var mediaType: String? = savedStateHandle["browse.type"]
    /** The type of the title being opened or shown (for a page that is still loading). */
    internal val openingType: String? get() = mediaType
    private var resumeOverride: Long? = savedStateHandle["browse.resume"]
    private var searchJob: Job? = null
    private var streamsReloadJob: Job? = null
    private var membershipJob: Job? = null
    private var undoPending = false
    /** Titles shown as out of Continue Watching: the one Undo is offered for, and ones whose clear is on its way. */
    private val hiddenProgress = mutableSetOf<Pair<String, String>>()
    private var routeGeneration = 0L
    /** Feature modules' filters: every catalog and search row passes through them (untouched when none is active). */
    private val filters = contentFilters.start(scope)
    init {
        scope.launch { source.collect(::project) }
        if (!filters.isEmpty) scope.launch { filters.changes.collect {
            // Lets changes that arrive meanwhile merge into this one (the newest state is worked).
            if (filters.mergeWindowMillis > 0 && currentCoroutineContext()[kotlin.coroutines.ContinuationInterceptor] !== kotlinx.coroutines.Dispatchers.Unconfined)
                kotlinx.coroutines.delay(filters.mergeWindowMillis) else kotlinx.coroutines.yield()
            filters.refilter()
            mutableState.value = state.value.copy(catalogRows = if (state.value.discovering) filters.catalog.again() else filters.home.again(),
                searchRows = filters.search.again(), searchTrendingRows = if (state.value.discovering) null else filters.homeTrending())
        } }
        scope.launch {
            val restored = state.value
            val type = mediaType
            val generation = routeGeneration
            if (restored.query.isNotBlank()) dispatchAndProject(CoreCommand.Search(restored.query))
            if (generation != routeGeneration) return@launch
            restored.selectedCatalog?.let { dispatchAndProject(catalogCommand(it)) }
            if (generation != routeGeneration) return@launch
            val metaId = restored.metaId
            if (type != null && metaId != null) {
                dispatchAndProject(CoreCommand.LoadDetails(type, metaId))
                if (generation != routeGeneration) return@launch
                val videoId = restored.videoId
                if (videoId != null && awaitMetadata(type, metaId)) {
                    if (generation == routeGeneration && state.value.metaId == metaId && state.value.videoId == videoId) {
                        asked(metaId, videoId)
                        dispatchAndProject(CoreCommand.LoadStreams(type, metaId, videoId))
                    }
                }
            }
        }
    }
    private suspend fun awaitMetadata(type: String, metaId: String, priorFailure: CoreSnapshot? = null): Boolean {
        val completed = source.first { snapshot ->
            snapshot.selectedMetaId == metaId && (snapshot.details?.let { it.id == metaId && it.type == type } == true ||
                (snapshot.details == null && !snapshot.detailsLoading && snapshot !== priorFailure))
        }
        return completed.details?.let { it.id == metaId && it.type == type } == true
    }
    private fun startNavigation() {
        routeGeneration++
        streamsReloadJob?.cancel()
    }

    private fun persistSelection() {
        val current = state.value
        savedStateHandle["browse.query"] = current.query
        savedStateHandle["browse.type"] = mediaType
        savedStateHandle["browse.meta"] = current.metaId
        savedStateHandle["browse.video"] = current.videoId
        savedStateHandle["browse.episodes"] = current.startAtEpisodes
        savedStateHandle["browse.resume"] = resumeOverride
        val selected = current.selectedCatalog
        savedStateHandle["browse.catalog.addon"] = selected?.addonKey
        savedStateHandle["browse.catalog.type"] = selected?.type
        savedStateHandle["browse.catalog.id"] = selected?.catalogId
        savedStateHandle["browse.catalog.extras"] = selected?.let { Json.encodeToString(it.extras) }
        savedStateHandle["browse.catalog.selections"] = selected?.let { Json.encodeToString(it.extraSelections) }
    }
    private fun catalogCommand(selected: CatalogSelection, nextPage: Boolean = false, forceReload: Boolean = false) =
        CoreCommand.LoadCatalog(selected.addonKey, selected.type, selected.catalogId, selected.extras,
            nextPage = nextPage, forceReload = forceReload, extraSelections = selected.extraSelections)
    private fun project(snapshot: CoreSnapshot) {
        val old = mutableState.value
        val matchingSearch = snapshot.searchQuery == old.query
        val matchingMeta = snapshot.selectedMetaId == old.metaId && old.metaId != null
        val matchingVideo = matchingMeta && snapshot.selectedVideoId == old.videoId && old.videoId != null
        val matchingCatalog = if (old.discovering) snapshot.selectedCatalog == old.selectedCatalog else snapshot.selectedCatalog == null
        val metadataUnavailable = matchingMeta && snapshot.details == null && !snapshot.detailsLoading
        val sourceLoading = when {
            metadataUnavailable -> false
            matchingVideo -> snapshot.streamsLoading
            matchingMeta && snapshot.detailsLoading && old.videoId != null -> true
            else -> old.streamsLoading
        }
        mutableState.value = old.copy(
            addons = snapshot.addons, library = withHiddenProgress(snapshot.library), errors = snapshot.errors,
            catalogRows = if (matchingCatalog) (if (old.discovering) filters.catalog else filters.home).apply(snapshot.catalogRows) else old.catalogRows,
            searchTrendingRows = if (matchingCatalog && !old.discovering) filters.homeTrending() else old.searchTrendingRows,
            searchRows = if (matchingSearch) filters.search.apply(snapshot.searchRows) else old.searchRows,
            details = if (matchingMeta) snapshot.details?.takeIf { it.type == mediaType && it.id == old.metaId } else old.details,
            streams = if (matchingVideo) snapshot.streams.filter { it.videoId == old.videoId && it.type == mediaType } else old.streams,
            detailsLoading = if (matchingMeta) snapshot.detailsLoading else old.detailsLoading,
            streamsLoading = sourceLoading,
            searchLoading = if (matchingSearch) snapshot.searchLoading else old.searchLoading,
            catalogLoading = if (matchingCatalog) snapshot.catalogRows.any { it.loading } else old.catalogLoading,
            catalogHasNextPage = if (matchingCatalog) snapshot.catalogHasNextPage else old.catalogHasNextPage,
            loading = when {
                old.videoId != null -> sourceLoading
                old.metaId != null -> if (matchingMeta) snapshot.detailsLoading else old.detailsLoading
                old.discovering || old.query.isBlank() -> if (matchingCatalog) snapshot.catalogRows.any { it.loading } else old.catalogLoading
                else -> if (matchingSearch) snapshot.searchLoading else old.searchLoading
            })
    }
    private suspend fun dispatchAndProject(command: CoreCommand) {
        dispatch(command)
        // Cached native loads may leave the snapshot unchanged and emit nothing.
        // Apply it to the current selection; the identity checks also reject late loads.
        project(source.value)
    }
    private fun send(command: CoreCommand) { scope.launch { dispatchAndProject(command) } }
    fun openHome() {
        startNavigation()
        val cached = source.value.takeIf { it.selectedCatalog == null }
        mutableState.value = state.value.copy(discovering = false, selectedCatalog = null,
            catalogRows = filters.home.apply(cached?.catalogRows.orEmpty()), searchTrendingRows = filters.homeTrending(), loading = cached?.catalogRows?.any { it.loading } ?: true,
            catalogLoading = cached?.catalogRows?.any { it.loading } ?: true, message = null)
        persistSelection()
        send(CoreCommand.LoadCatalog())
    }
    /**
     * Runs a search. [remember] adds it to the recent searches: a submitted search does, a search run while typing
     * does not (its half-typed words would crowd the list); [rememberSearch] records that one once a result is opened.
     */
    fun search(query: String, remember: Boolean = true) {
        startNavigation()
        searchJob?.cancel()
        val normalized = query.trim()
        val cached = source.value.takeIf { it.searchQuery == normalized }
        val recent = if (remember) withRecent(normalized) else state.value.recentSearches
        if (recent != state.value.recentSearches) runCatching { recentStore?.save(recent) }
        mutableState.value = state.value.copy(query = normalized, discovering = false,
            recentSearches = recent, searchRows = filters.search.apply(cached?.searchRows.orEmpty()),
            loading = normalized.isNotBlank() && (cached?.searchLoading ?: true),
            searchLoading = normalized.isNotBlank() && (cached?.searchLoading ?: true), selectedCatalog = null, message = null)
        persistSelection()
        if (normalized.isNotBlank()) searchJob = scope.launch { dispatchAndProject(CoreCommand.Search(normalized)) }
    }
    /** Adds [query] to the front of the recent searches (a search typed, not submitted, whose result was opened). */
    fun rememberSearch(query: String) {
        val recent = withRecent(query.trim())
        if (recent == state.value.recentSearches) return
        runCatching { recentStore?.save(recent) }
        mutableState.value = state.value.copy(recentSearches = recent)
    }

    private fun withRecent(normalized: String) = if (normalized.isEmpty()) state.value.recentSearches else
        (listOf(normalized) + state.value.recentSearches.filterNot { it.equals(normalized, ignoreCase = true) }).take(8)

    fun openCatalog(addonKey: String, type: String, id: String, extras: Map<String, String>,
        extraSelections: Map<String, List<String>> = emptyMap()) {
        val catalog = source.value.addons.firstOrNull { it.key == addonKey && it.enabled }?.catalogs?.firstOrNull { it.type == type && it.id == id }
        val chosen = extraSelections.mapValues { (_, values) -> values.filter { it.isNotBlank() }.distinct() }.filterValues { it.isNotEmpty() }
        val missing = (catalog?.requiredExtras.orEmpty() + catalog?.extra.orEmpty().filter { it.required }.map { it.name }).distinct()
            .filter { extras[it].isNullOrBlank() && chosen[it].isNullOrEmpty() }
        if (missing.isNotEmpty()) {
            mutableState.value = state.value.copy(message = "Enter required filters: ${missing.joinToString()}.")
            return
        }
        catalog?.extra.orEmpty().forEach { extra ->
            val values = chosen[extra.name] ?: listOfNotNull(extras[extra.name]?.takeIf { it.isNotBlank() })
            if (values.size > extra.optionsLimit.coerceAtLeast(1) || (extra.options.isNotEmpty() && values.any { it !in extra.options })) {
                mutableState.value = state.value.copy(message = "Choose up to ${extra.optionsLimit.coerceAtLeast(1)} valid ${extra.name} options.")
                return
            }
        }
        startNavigation()
        val selection = CatalogSelection(addonKey, type, id, extras.filterKeys { it !in chosen }.toMap(), chosen)
        mutableState.value = state.value.copy(discovering = true, selectedCatalog = selection, catalogRows = filters.catalog.apply(emptyList()),
            searchTrendingRows = null, loading = true, catalogLoading = true, catalogHasNextPage = false, message = null)
        persistSelection()
        send(catalogCommand(selection))
    }
    fun nextPage() {
        val selected = state.value.selectedCatalog ?: return
        if (source.value.selectedCatalog != selected || !state.value.catalogHasNextPage || state.value.catalogLoading) return
        // Upstream computes skip from loaded item count and declared extras; never guess a page size.
        send(catalogCommand(selected, nextPage = true))
    }
    fun retryCatalog(row: CatalogRow) {
        val selected = state.value.selectedCatalog
        if (state.value.discovering && selected != null) send(catalogCommand(selected, forceReload = true))
        else send(CoreCommand.RetryCatalog(row.key))
    }
    fun retrySearch() { if (state.value.query.isNotBlank()) send(CoreCommand.Search(state.value.query, forceReload = true)) }
    fun openDetails(type: String, id: String, startAtEpisodes: Boolean = false) {
        startNavigation()
        mediaType = type; resumeOverride = null
        val cached = source.value.takeIf { it.selectedMetaId == id && it.details?.let { media -> media.id == id && media.type == type } == true }
        mutableState.value = state.value.copy(metaId = id, videoId = null, details = cached?.details, startAtEpisodes = startAtEpisodes,
            streams = emptyList(), loading = cached?.detailsLoading ?: true, detailsLoading = cached?.detailsLoading ?: true, streamsLoading = false, message = null)
        persistSelection()
        send(CoreCommand.LoadDetails(type, id))
    }
    fun retryDetails() { val id = state.value.metaId ?: return; send(CoreCommand.LoadDetails(mediaType ?: return, id, forceReload = true)) }
    fun openStreams(type: String, videoId: String) {
        val meta = state.value.details ?: return
        if (meta.type != type) return
        startNavigation()
        resumeOverride = null
        val cached = source.value.takeIf { it.selectedMetaId == meta.id && it.selectedVideoId == videoId && it.details?.type == type }
        // The list this page kept for the video while the core looked ahead at the next episode: shown as it is, as
        // the core's own copy was before, rather than asked for again; only while it is as fresh as a prepared next
        // episode's (NextEpisodePrefetch.STALE_MS from when it was asked for); an older one is asked for again.
        val fresh = listed?.let { (video, at) -> video == "${meta.id}/$videoId" && clock() - at <= NextEpisodePrefetch.STALE_MS } == true
        val kept = state.value.takeIf { fresh && cached == null && source.value.selectedMetaId == meta.id && it.videoId == videoId && it.metaId == meta.id && !it.streamsLoading &&
            it.streams.isNotEmpty() && it.streams.all { group -> !group.loading && group.type == type && group.videoId == videoId } }
        if (kept != null) {
            mutableState.value = kept.copy(loading = false, message = null)
            persistSelection()
            return
        }
        mutableState.value = state.value.copy(videoId = videoId,
            streams = cached?.streams.orEmpty().filter { it.type == type && it.videoId == videoId }, loading = cached?.streamsLoading ?: true, streamsLoading = cached?.streamsLoading ?: true, message = null)
        persistSelection()
        asked(meta.id, videoId)
        send(CoreCommand.LoadStreams(type, meta.id, videoId))
    }
    fun retryStreams() {
        val current = state.value
        val metaId = current.metaId ?: return
        val type = mediaType ?: return
        val video = current.videoId ?: return
        val generation = routeGeneration
        mutableState.value = current.copy(message = null, streamsLoading = true)
        streamsReloadJob?.cancel()
        streamsReloadJob = scope.launch {
            // A restored source route can fail before stream selection exists. Refresh metadata first.
            if (current.details == null) {
                val priorFailure = source.value.takeIf { !current.detailsLoading }
                if (priorFailure != null) dispatchAndProject(CoreCommand.LoadDetails(type, metaId, forceReload = true))
                if (generation != routeGeneration || !awaitMetadata(type, metaId, priorFailure)) return@launch
            }
            if (generation == routeGeneration && state.value.metaId == metaId && state.value.videoId == video) {
                asked(metaId, video)
                dispatchAndProject(CoreCommand.LoadStreams(type, metaId, video, forceReload = true))
            }
        }
    }
    fun reloadStreams() = retryStreams()
    /** At the end of playback, look-ahead can move the core on before the last old provider answers. */
    internal fun resumeSourcePicker(positionMs: Long, refresh: Boolean) {
        resumeAt(positionMs)
        val current = state.value
        val listing = source.value
        val interrupted = (current.streamsLoading || current.streams.any { it.loading }) &&
            (listing.selectedMetaId != current.metaId || listing.selectedVideoId != current.videoId)
        if (refresh || interrupted) retryStreams()
    }
    fun resumeAt(positionMs: Long?) { resumeOverride = positionMs?.coerceAtLeast(0); persistSelection() }
    fun selectStream(stream: StreamDescriptor): SelectedStream? {
        val current = state.value
        val meta = current.details ?: return null
        val video = current.videoId ?: return null
        // Every refresh of the source list rebuilds its descriptors, so a press that lands between a refresh and the
        // next frame still carries the previous object. The same source in the current list is the one that plays.
        val listed = current.streams.firstNotNullOfOrNull { group ->
            group.streams.firstOrNull { it === stream } ?: group.streams.firstOrNull { it.addonKey == stream.addonKey && it.payload == stream.payload }
        } ?: return null
        val saved = current.library.firstOrNull { it.id == meta.id && it.type == meta.type && (it.videoId ?: it.id) == video && it.canResume }
        return SelectedStream(meta.type, video, listed, resumeOverride ?: saved?.positionMs ?: 0, meta.id)
    }
    private fun sendMembership(command: CoreCommand.SetLibraryMembership, undoEntry: LibraryEntry? = null) {
        val previous = membershipJob
        membershipJob = scope.launch {
            // A fast Undo must reach the core after the pending removal, even across IO dispatchers.
            previous?.join()
            try {
                val result = dispatchMembership?.invoke(command) ?: run { dispatch(command); CoreCommandResult.Success }
                project(source.value)
                if (undoEntry != null) {
                    if (result is CoreCommandResult.Success && state.value.removedFromLibrary == undoEntry) {
                        mutableState.value = state.value.copy(removedFromLibrary = null, message = null)
                    } else if (result is CoreCommandResult.Failure) {
                        mutableState.value = state.value.copy(message = "Could not restore ${undoEntry.name}. Try Undo again.")
                    }
                }
            } finally { if (undoEntry != null) undoPending = false }
        }
    }
    fun setLibrary(type: String, id: String, inLibrary: Boolean) {
        commitClearProgress()
        mutableState.value = state.value.copy(removedFromLibrary = if (inLibrary) null else
            state.value.library.firstOrNull { it.type == type && it.id == id && it.inLibrary })
        sendMembership(CoreCommand.SetLibraryMembership(type, id, inLibrary))
    }
    fun setWatched(type: String, id: String, watched: Boolean, videoId: String? = null) = send(CoreCommand.SetWatched(type, id, watched, videoId))
    fun clearRecentSearches() { runCatching { recentStore?.save(emptyList()) }; mutableState.value = state.value.copy(recentSearches = emptyList()) }
    fun undoLibraryRemoval() {
        val entry = state.value.removedFromLibrary ?: return
        if (undoPending) return
        undoPending = true
        sendMembership(CoreCommand.SetLibraryMembership(entry.type, entry.id, true), entry)
    }
    fun dismissLibraryUndo() { mutableState.value = state.value.copy(removedFromLibrary = null) }
    fun adoptPlaybackTarget(result: QuickPlayResult) {
        startNavigation()
        mediaType = result.type
        resumeOverride = if (result.startOver) 0 else null
        mutableState.value = state.value.copy(metaId = result.metaId, videoId = result.videoId, startAtEpisodes = false,
            details = null, streams = emptyList(), message = result.message, loading = false)
        persistSelection()
        project(source.value)
    }
    private fun withHiddenProgress(library: List<LibraryEntry>): List<LibraryEntry> =
        if (hiddenProgress.isEmpty()) library
        else library.map { if (it.type to it.id in hiddenProgress) it.copy(positionMs = 0) else it }
    /**
     * Takes [entry] out of Continue Watching with an Undo: the title leaves the rows at once, and its place is cleared
     * in the core only by [commitClearProgress] (Undo's time is up, it was dismissed, or playback or another removal
     * begins), because the core cannot put a cleared place back. Callers must first stop playback of this title.
     */
    fun clearProgress(entry: LibraryEntry) {
        commitClearProgress()
        hiddenProgress += entry.type to entry.id
        mutableState.value = state.value.copy(clearedProgress = entry, removedFromLibrary = null,
            library = withHiddenProgress(source.value.library))
    }
    fun undoClearProgress() {
        val entry = state.value.clearedProgress ?: return
        hiddenProgress -= entry.type to entry.id
        mutableState.value = state.value.copy(clearedProgress = null, library = withHiddenProgress(source.value.library))
    }
    /** Clears the place of the title Undo was offered for. Call before anything starts playing. */
    fun commitClearProgress() {
        val entry = state.value.clearedProgress ?: return
        mutableState.value = state.value.copy(clearedProgress = null)
        scope.launch {
            // Hidden until the core has cleared it, so the card never flickers back in between.
            try { dispatchAndProject(CoreCommand.ClearProgress(entry.type, entry.id)) }
            finally {
                if (state.value.clearedProgress?.let { it.type == entry.type && it.id == entry.id } != true) hiddenProgress -= entry.type to entry.id
                project(source.value)
            }
        }
    }
    override fun onCleared() { scope.cancel() }
}
