package app.kleer.core

import android.content.Context
import com.stremio.core.Storage
import java.io.Closeable
import java.net.URI
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import app.kleer.core.account.AccountAddon
import app.kleer.core.account.AddonChange

internal interface CoreDriver : Closeable {
    fun snapshot(): String
    /**
     * A number that rises whenever [snapshot] could return something new, read before the snapshot it vouches for.
     * Negative when the driver cannot tell: every poll then takes a whole snapshot.
     */
    fun revision(): Long = -1L
    fun dispatch(field: String, action: JsonObject)
}

/** Own once from Application; Activities collect state but do not close this owner on rotation. */
class CoreFacade internal constructor(nativeDriver: CoreDriver,
    private val diagnostics: SafeDiagnostics = SafeDiagnostics(), private val storage: Storage? = null,
    /** How often a playing video's place is written through while nothing else asks for it; see ReportPlayback. */
    private val progressFlushMs: Long = PROGRESS_FLUSH_MS) : Closeable {
    /**
     * Each poll serializes the whole native model (library, catalogs, sources) into one JSON string. Doing that ten
     * times a second while nothing changes fed the garbage collector megabytes per second and stole frames from
     * D-pad navigation. Polls stay at [FAST_POLL_MS] right after a command or a change, slow to [BUSY_POLL_MS]
     * while a request is still outstanding, and to [IDLE_POLL_MS] once the model is settled.
     */
    @Volatile private var activeUntilMs = 0L
    private val wake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private fun markActive() { activeUntilMs = nowMs() + ACTIVE_WINDOW_MS; wake.trySend(Unit) }
    private val driver: CoreDriver = object : CoreDriver {
        // An older native library without the revision call: fall back to whole snapshots instead of failing.
        @Volatile private var revisions = true
        override fun snapshot() = nativeDriver.snapshot()
        override fun revision(): Long = if (!revisions) -1L else try { nativeDriver.revision() }
            catch (_: UnsatisfiedLinkError) { revisions = false; -1L }
        override fun dispatch(field: String, action: JsonObject) { try { nativeDriver.dispatch(field, action) } finally { markActive() } }
        override fun close() = nativeDriver.close()
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val commands = Mutex()
    // The native model has just one selection in each of these fields. A retry can have the same URL or id.
    // Only read or replace these owners under commands. A late waiter must never act on its replacement.
    private var manifestGeneration = 0L
    private var detailsGeneration = 0L
    private var playbackGeneration = 0L
    private val mutableState = MutableStateFlow(CoreSnapshot())
    val state: StateFlow<CoreSnapshot> = mutableState.asStateFlow()
    @Volatile private var raw = JsonObject(emptyMap())
    /** The native revision [lastSource] was read at; see [CoreDriver.revision]. */
    private var lastRevision = -1L
    @Volatile private var closed = false
    private var commandError: CoreError? = null
    private var managementPersistenceError: CoreError? = null
    private var importPersistenceError: CoreError? = null
    private val imports = storage?.let(::ImportedMediaRegistry)
    private var lastSource: String? = null
    /** When this playback's place was last written through (PausedChanged); null before its first report. */
    private var progressFlushedAt: Long? = null
    private val projector = CoreProjector()
    private var lastError: CoreError? = null
    private var managementRevision = 0L
    private var projectedManagementRevision = -1L
    private val disabled = mutableListOf<JsonObject>()
    private var addonOrder = mutableListOf<String>()
    private val addonLabels = mutableMapOf<String, String>()
    /** Per-addon change times for account sync: key -> (mtime, not yet sent). Guest addons nobody touched have none. */
    private val addonChanges = mutableMapOf<String, Pair<Long, Boolean>>()
    private val mutableAccountEmail = MutableStateFlow<String?>(null)
    /** The signed-in Kleer account's email, or null for a Guest. */
    val accountEmail: StateFlow<String?> = mutableAccountEmail.asStateFlow()
    init {
        val storedPreferences = storage?.get("kleer_addons")
        if (storedPreferences is Storage.Result.Err) throw CoreStorageException()
        val preferences = try { (storedPreferences as? Storage.Result.Ok)?.value?.let { Json.parseToJsonElement(it).jsonObject } } catch (_: Exception) { throw CoreStorageException() }
        disabled.addAll(preferences?.arr("disabled")?.mapNotNull { it as? JsonObject } ?: emptyList())
        addonOrder.addAll(preferences?.arr("order")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList())
        preferences?.obj("labels")?.forEach { (key, value) ->
            if (key.matches(Regex("[0-9a-f]{64}"))) (value as? JsonPrimitive)?.contentOrNull
                ?.let(::safeLocalLabel)?.takeIf { it.isNotEmpty() }?.let { addonLabels[key] = it }
        }
        (storage?.get("kleer_addon_sync") as? Storage.Result.Ok)?.value?.let { stored ->
            runCatching { Json.parseToJsonElement(stored).jsonObject }.getOrNull()?.forEach { (key, value) ->
                val entry = value as? JsonObject ?: return@forEach
                if (key.matches(Regex("[0-9a-f]{64}"))) addonChanges[key] = entry.long("m") to entry.bool("d")
            }
        }
        refresh()
        // Complete a interrupted disable before any user catalog/stream command.
        disabled.forEach { descriptor -> send("Ctx", "Ctx", "UninstallAddon", descriptor) }
        refresh()
        if (addonOrder.isNotEmpty()) { applyOrder(); refresh() }
        scope.launch {
            while (isActive) {
                val now = nowMs()
                val current = state.value
                val interval = when {
                    now < activeUntilMs -> FAST_POLL_MS
                    current.loading || current.detailsLoading || current.streamsLoading || current.searchLoading ||
                        current.subtitlesLoading -> BUSY_POLL_MS
                    else -> IDLE_POLL_MS
                }
                delay(FAST_POLL_MS)
                if (interval > FAST_POLL_MS) withTimeoutOrNull(interval - FAST_POLL_MS) { wake.receive() }
                commands.withLock {
                    try { if (refresh()) activeUntilMs = nowMs() + ACTIVE_WINDOW_MS }
                    catch (_: Exception) { fail(CoreOperation.RUNTIME, CoreErrorCategory.UNAVAILABLE) }
                }
            }
        }
    }
    /** True when the projected state was rebuilt. */
    private fun refresh(): Boolean {
        if (closed) return false
        // Each snapshot is the whole model as one string (catalog rows, library, sources: often a megabyte). Polled
        // several times a second, that string alone kept the garbage collector busy during playback and on Home
        // (issue #71). The native revision says when nothing changed, so a settled model is not serialized at all.
        val revision = driver.revision()
        val nativeUnchanged = revision >= 0 && revision == lastRevision && lastSource != null
        val kotlinUnchanged = lastError == commandError && projectedManagementRevision == managementRevision
        if (nativeUnchanged && kotlinUnchanged) return false
        val source = if (nativeUnchanged) requireNotNull(lastSource) else driver.snapshot()
        if (source == lastSource && kotlinUnchanged) { lastRevision = revision; return false }
        if (source != lastSource) raw = Json.parseToJsonElement(source).jsonObject
        // Only once the snapshot is in [raw]: a failed parse must not mark this revision as seen.
        lastRevision = revision
        mutableAccountEmail.value = raw.obj("ctx").obj("profile").obj("auth").obj("user").str("email")
        lastSource = source; lastError = commandError; projectedManagementRevision = managementRevision
        val active = raw.obj("ctx").obj("profile").arr("addons")
        val activeKeys = active.mapNotNull { it as? JsonObject }.map { opaqueKey(it.str("transportUrl").orEmpty()) }.toSet()
        val merged = active + disabled.filter { opaqueKey(it.str("transportUrl").orEmpty()) !in activeKeys }
        val projectionRoot = JsonObject(raw + ("ctx" to JsonObject(raw.obj("ctx") + ("profile" to JsonObject(raw.obj("ctx").obj("profile") + ("addons" to JsonArray(merged)))))))
        val projected = projector.project(projectionRoot)
        val addons = projected.addons.map { it.copy(enabled = it.key in activeKeys, localLabel = addonLabels[it.key]) }
            .sortedBy { addonOrder.indexOf(it.key).let { index -> if (index < 0) Int.MAX_VALUE else index } }
        mutableState.value = CoreSnapshot(addons, projected.catalogRows, projected.searchRows, projected.details,
            projected.streams, projected.library, projected.errors + listOfNotNull(commandError, managementPersistenceError, importPersistenceError), projected.loading, projected.searchQuery, projected.selectedMetaId, projected.selectedVideoId, projected.selectedCatalog, projected.subtitles, projected.subtitlesLoading, projected.subtitlesVideoId, projected.detailsLoading,
            projected.streamsLoading, projected.searchLoading, projected.catalogHasNextPage, projected.rememberedStreams)
        return true
    }
    private fun fail(operation: CoreOperation, category: CoreErrorCategory): CoreCommandResult.Failure {
        diagnostics.record(operation, category)
        val error = CoreError(operation, "command", category)
        commandError = error
        lastError = error
        val old = mutableState.value
        mutableState.value = CoreSnapshot(old.addons, old.catalogRows, old.searchRows, old.details, old.streams, old.library,
            old.errors.filter { it.requestKey != "command" && it.requestKey != "addon-preferences" && it.requestKey != "import-registry" } + listOfNotNull(commandError, managementPersistenceError, importPersistenceError), old.loading, old.searchQuery, old.selectedMetaId, old.selectedVideoId, old.selectedCatalog, old.subtitles, old.subtitlesLoading, old.subtitlesVideoId, old.detailsLoading,
            old.streamsLoading, old.searchLoading, old.catalogHasNextPage, old.rememberedStreams)
        return CoreCommandResult.Failure(error)
    }
    suspend fun dispatch(command: CoreCommand) { dispatchWithResult(command) }
    /**
     * Each network-dependent command starts a request, then checks it under the lock one poll at a time.
     * The check and the action it enables must stay together. For instance, another title cannot be loaded
     * between checking the selected metadata and marking its episodes watched. Only the delay is unlocked.
     */
    private class Pending(
        val current: () -> Boolean,
        val ready: () -> Boolean,
        val onCancel: (() -> Unit)? = null,
        val complete: () -> Pending? = { null },
    ) {
        val deadline = nowMs() + 35_000
    }
    private class Rejected(val category: CoreErrorCategory) : Exception()

    private suspend fun execute(operation: CoreOperation, begin: () -> Pending?): CoreCommandResult {
        var waiting: Pending? = null
        var account: String? = null
        try {
            while (true) {
                commands.withLock {
                    try {
                        if (waiting == null) {
                            check(!closed)
                            commandError = null
                            account = authKey()
                            waiting = begin()
                        }
                        while (true) {
                            refresh()
                            val request = waiting ?: return CoreCommandResult.Success
                            if (closed || account != authKey() || !request.current()) {
                                // A newer request owns the field and its error state.
                                return CoreCommandResult.Failure(CoreError(operation, "command", CoreErrorCategory.CANCELLED))
                            }
                            if (!request.ready()) {
                                if (nowMs() >= request.deadline) return fail(operation, CoreErrorCategory.TIMEOUT)
                                break
                            }
                            currentCoroutineContext().ensureActive()
                            waiting = request.complete()
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Rejected) { return fail(operation, error.category) }
                    catch (_: UnsupportedOperationException) { return fail(operation, CoreErrorCategory.UNSUPPORTED) }
                    catch (_: IllegalArgumentException) { return fail(operation, CoreErrorCategory.INVALID_INPUT) }
                    catch (_: CoreStorageException) { return fail(CoreOperation.STORAGE, CoreErrorCategory.STORAGE) }
                    catch (_: Exception) { return fail(operation, CoreErrorCategory.UNAVAILABLE) }
                }
                delay(40)
            }
        } catch (cancelled: CancellationException) {
            val request = waiting
            if (request?.onCancel != null) withContext(NonCancellable) {
                commands.withLock {
                    if (!closed && account == authKey() && request.current()) {
                        request.onCancel.invoke()
                        fail(operation, CoreErrorCategory.CANCELLED)
                    }
                }
            }
            throw cancelled
        }
    }

    suspend fun dispatchWithResult(command: CoreCommand): CoreCommandResult =
        withContext(Dispatchers.IO) {
            execute(operation(command)) {
                when (command) {
                    is CoreCommand.InstallAddon -> return@execute preview(command.manifestUrl) { installDescriptor(it.descriptor) }
                    is CoreCommand.InstallPreview -> installDescriptor(command.preview.descriptor)
                    is CoreCommand.RemoveAddon -> {
                        val addon = descriptor(command.addonKey)
                        send("Ctx", "Ctx", "UninstallAddon", addon)
                        disabled.removeAll { key(it) == command.addonKey }; addonOrder.remove(command.addonKey)
                        addonLabels.remove(command.addonKey); touchAddons(listOf(command.addonKey)); saveManagement()
                    }
                    is CoreCommand.SetAddonLabel -> {
                        descriptor(command.addonKey)
                        changeManagementBeforeNative {
                            val label = safeLocalLabel(command.label)
                            if (label.isEmpty()) addonLabels.remove(command.addonKey) else addonLabels[command.addonKey] = label
                        }
                    }
                    is CoreCommand.SetAddonEnabled -> {
                        val addon = descriptor(command.addonKey)
                        touchAddons(listOf(command.addonKey))
                        if (command.enabled) {
                            send("Ctx", "Ctx", "InstallAddon", addon)
                            disabled.removeAll { key(it) == command.addonKey }; saveManagement(); refresh(); applyOrder()
                        } else {
                            changeManagementBeforeNative {
                                if (disabled.none { key(it) == command.addonKey }) disabled.add(addon)
                                if (addonOrder.isEmpty()) addonOrder.addAll(state.value.addons.map { it.key })
                            }
                            send("Ctx", "Ctx", "UninstallAddon", addon)
                        }
                    }
                    is CoreCommand.ReorderAddons -> {
                        require(command.addonKeys.size == state.value.addons.size && command.addonKeys.toSet() == state.value.addons.map { it.key }.toSet())
                        changeManagementBeforeNative { addonOrder = command.addonKeys.toMutableList(); touchAddons(command.addonKeys) }
                        applyOrder()
                    }
                    is CoreCommand.LoadCatalog -> {
                        if (command.forceReload) driver.dispatch(if (command.addonKey == null) "Board" else "Discover", obj("action" to "Unload"))
                        if (command.nextPage) send("Discover", "CatalogWithFilters", "LoadNextPage")
                        else if (command.addonKey == null) {
                            driver.dispatch("Discover", obj("action" to "Unload"))
                            load("Board", "CatalogsWithExtra", obj("type" to command.type, "extra" to extras(command.extras, command.extraSelections)))
                        }
                        else load("Discover", "CatalogWithFilters", obj("request" to request(transport(command.addonKey), "catalog", requireNotNull(command.type), requireNotNull(command.catalogId), command.extras, command.extraSelections)))
                    }
                    is CoreCommand.RetryCatalog -> {
                        val catalog = raw.obj("board").arr("catalogs").mapNotNull { it as? JsonArray }
                            .firstOrNull { pages -> (pages.firstOrNull() as? JsonObject)?.obj("request")?.let { opaqueKey(it.toString()) } == command.rowKey }
                            ?: throw IllegalArgumentException()
                        val request = (catalog.lastOrNull() as? JsonObject)?.obj("request") ?: throw IllegalArgumentException()
                        send("Board", "CatalogsWithExtra", "Retry", request)
                    }
                    is CoreCommand.Search -> {
                        if (command.forceReload) driver.dispatch("Search", obj("action" to "Unload"))
                        load("Search", "CatalogsWithExtra", obj("type" to command.type, "extra" to extras(mapOf("search" to command.query))))
                    }
                    is CoreCommand.LoadDetails -> {
                        if (command.forceReload) driver.dispatch("MetaDetails", obj("action" to "Unload"))
                        details(command.type, command.id, null)
                    }
                    is CoreCommand.LoadStreams -> {
                        if (command.forceReload) driver.dispatch("MetaDetails", obj("action" to "Unload"))
                        details(command.type, command.metaId, command.videoId)
                    }
                    is CoreCommand.SetLibraryMembership -> {
                        refresh()
                        if (command.inLibrary) send("Ctx", "Ctx", "AddToLibrary",
                            storedLibraryMetadata(command.type, command.id) ?: findMedia(command.type, command.id))
                        else send("Ctx", "Ctx", "RemoveFromLibrary", JsonPrimitive(command.id))
                    }
                    is CoreCommand.ClearProgress -> {
                        refresh()
                        require(state.value.library.any { it.id == command.id && it.type == command.type })
                        send("Ctx", "Ctx", "RewindLibraryItem", JsonPrimitive(command.id))
                    }
                    is CoreCommand.SetWatched -> {
                        if (command.videoId == null && command.type != "series" && state.value.library.any { it.id == command.id })
                            send("Ctx", "Ctx", "LibraryItemMarkAsWatched", obj("id" to command.id, "is_watched" to command.watched))
                        else return@execute withDetails(command.type, command.id) {
                            if (command.videoId == null && command.type == "series") markSeries(command.id, command.watched)
                            else if (command.videoId == null) send("MetaDetails", "MetaDetails", "MarkAsWatched", JsonPrimitive(command.watched))
                            else {
                                val video = findMedia(command.type, command.id).arr("videos").firstOrNull { (it as? JsonObject)?.str("id") == command.videoId }
                                    ?: throw IllegalArgumentException()
                                send("MetaDetails", "MetaDetails", "MarkVideoAsWatched", JsonArray(listOf(video, JsonPrimitive(command.watched))))
                            }
                            null
                        }
                    }
                    is CoreCommand.StartPlayback -> return@execute startPlayback(command)
                    is CoreCommand.SetVideoParameters -> send("Player", "Player", "VideoParamsChanged", obj("videoParams" to obj(
                        "hash" to command.videoHash, "size" to command.videoSize, "filename" to command.filename)))
                    is CoreCommand.ReportPlayback -> {
                        require(command.positionMs >= 0 && command.durationMs >= 0)
                        adoptPlayingVideo()
                        send("Player", "Player", if (command.seek) "Seek" else "TimeChanged",
                            obj("time" to command.positionMs, "duration" to command.durationMs, "device" to "Kleer"))
                        // Core flushes current progress on PausedChanged, including final short sessions. Each flush
                        // writes the encrypted library to storage and, when signed in, sends the title to the account
                        // service. The player reports every five seconds; flushing each one meant a storage write and a
                        // network call every five seconds of playback. A pause, a seek, the end, the first report and a
                        // stop (Unload) always flush; while it simply plays on, the place is written every
                        // [progressFlushMs] (the core's own TimeChanged also pushes every 90 s).
                        val now = nowMs()
                        val flushedAt = progressFlushedAt
                        if (command.paused || command.seek || command.ended || flushedAt == null || now - flushedAt >= progressFlushMs) {
                            send("Player", "Player", "PausedChanged", obj("paused" to command.paused))
                            progressFlushedAt = now
                        }
                        if (command.ended) send("Player", "Player", "Ended")
                    }
                    CoreCommand.RetryLibraryPersistence -> send("Ctx", "Ctx", "RetryLibraryPersistence")
                    CoreCommand.RetryProfilePersistence -> { saveManagement(); send("Ctx", "Ctx", "RetryProfilePersistence") }
                    CoreCommand.StopPlayback -> stopPlayback()
                }
                null
            }
        }
    private fun stopPlayback() {
        playbackGeneration++
        // Until the first report the native player still holds the saved episode. Unload leaves it
        // untouched. The one exception is a viewer who already reached the previous episode's credits.
        if (progressFlushedAt == null) {
            val saved = raw.obj("player").obj("libraryItem").obj("state")
            val duration = saved.long("duration")
            if (saved.str("video_id") != null && duration > 0 && saved.long("timeOffset") > duration * 0.9)
                adoptPlayingVideo()
        }
        progressFlushedAt = null
        driver.dispatch("Player", obj("action" to "Unload"))
    }

    /** Called only after explicit user import and native file resolution. No decoder starts here. */
    suspend fun registerImportedTorrent(infoHash: String, fileIndex: Int, name: String, source: ImportedSource): ImportedMediaResult = withContext(Dispatchers.IO) {
        commands.withLock {
            check(!closed)
            try {
                val media = (imports ?: throw CoreStorageException()).register(infoHash, fileIndex, name, source)
                importPersistenceError = null
                lastSource = null; refresh()
                ImportedMediaResult.Success(media)
            } catch (_: CoreStorageException) {
                val error = CoreError(CoreOperation.STORAGE, "import-registry", CoreErrorCategory.STORAGE)
                importPersistenceError = error
                diagnostics.record(error.operation, error.category)
                lastSource = null; refresh()
                ImportedMediaResult.Failure(error)
            } catch (_: ImportCapacityException) {
                ImportedMediaResult.Failure(CoreError(CoreOperation.PLAYBACK, "import-capacity", CoreErrorCategory.INVALID_INPUT))
            } catch (_: IllegalArgumentException) {
                ImportedMediaResult.Failure(CoreError(CoreOperation.PLAYBACK, "import", CoreErrorCategory.INVALID_INPUT))
            }
        }
    }
    /** Registry provenance survives cache deletion; progress always comes from the native library. */
    suspend fun importedMedia(): List<ImportedMedia> = withContext(Dispatchers.IO) {
        commands.withLock { check(!closed); imports?.entries().orEmpty() }
    }
    /** Removes Kleer's saved reference and history, never the user's original torrent or media. */
    suspend fun removeImported(id: String): CoreCommandResult = withContext(Dispatchers.IO) {
        commands.withLock {
            try {
                check(!closed)
                require(id.matches(Regex("kleer-import:[0-9a-f]{64}")))
                refresh()
                require(raw.obj("player").obj("selected").obj("localMeta").str("id") != id)
                val registry = imports ?: throw CoreStorageException()
                // Keep the saved reference until native cleanup succeeds so retries remain
                // available after leaving Imports or restarting the process.
                val item = raw.obj("ctx").obj("library").obj("items")[id]
                    ?: raw.obj("library").obj("items")[id]
                if (item != null) {
                    send("Ctx", "Ctx", "RewindLibraryItem", JsonPrimitive(id))
                    send("Ctx", "Ctx", "RemoveFromLibrary", JsonPrimitive(id))
                }
                // A failed registry write also retains the reference; native cleanup is idempotent.
                registry.remove(id)
                importPersistenceError = null
                lastSource = null; refresh()
                CoreCommandResult.Success
            } catch (_: CoreStorageException) {
                val error = CoreError(CoreOperation.STORAGE, "import-registry", CoreErrorCategory.STORAGE)
                importPersistenceError = error
                diagnostics.record(error.operation, error.category)
                lastSource = null; refresh()
                CoreCommandResult.Failure(error)
            } catch (_: IllegalArgumentException) {
                CoreCommandResult.Failure(CoreError(CoreOperation.PLAYBACK, "import-remove", CoreErrorCategory.INVALID_INPUT))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                CoreCommandResult.Failure(CoreError(CoreOperation.PLAYBACK, "import-remove", CoreErrorCategory.UNAVAILABLE))
            }
        }
    }
    suspend fun selectImported(media: ImportedMedia): SelectedStream = withContext(Dispatchers.IO) {
        commands.withLock {
            check(!closed)
            val trusted = requireNotNull(imports).requireCurrent(media)
            refresh()
            val item = raw.obj("ctx").obj("library").obj("items")[trusted.id] as? JsonObject
                ?: raw.obj("library").obj("items")[trusted.id] as? JsonObject
            val state = item?.obj("state")
            val resume = if (item?.str("type") == "other" && state?.str("video_id") == trusted.id) state.long("timeOffset") else 0L
            SelectedStream("other", trusted.id, trusted.descriptor(), resume.coerceAtLeast(0), trusted.id, trusted)
        }
    }
    suspend fun previewAddon(manifestUrl: String): AddonPreview? = withContext(Dispatchers.IO) {
        var result: AddonPreview? = null
        val outcome = execute(CoreOperation.INSTALL) { preview(manifestUrl) { result = it } }
        result.takeIf { outcome == CoreCommandResult.Success }
    }
    suspend fun configurationUrl(addonKey: String): String? = withContext(Dispatchers.IO) {
        commands.withLock { configureUrl(descriptor(addonKey)) }
    }
    suspend fun configurationUrl(preview: AddonPreview): String? = configureUrl(preview.descriptor)
    private fun configureUrl(addon: JsonObject): String? {
        if (!addon.obj("manifest").obj("behaviorHints").bool("configurable")) return null
        val value = addon.str("transportUrl") ?: return null
        val end = value.indexOf('?').let { if (it < 0) value.length else it }
        val marker = end - "/manifest.json".length
        if (marker < 0 || value.substring(marker, end) != "/manifest.json") return null
        return value.substring(0, marker) + "/configure" + value.substring(end)
    }
    private fun preview(input: String, accept: (AddonPreview) -> Unit): Pending {
        val normalized = if (input.startsWith("stremio://", true)) "https://" + input.substringAfter("://") else input
        val uri = URI.create(normalized)
        require(uri.scheme in listOf("http", "https") && !uri.host.isNullOrBlank() && uri.rawPath.endsWith("/manifest.json") && uri.rawFragment == null)
        val generation = ++manifestGeneration
        driver.dispatch("AddonDetails", obj("action" to "Unload"))
        load("AddonDetails", "AddonDetails", obj("transportUrl" to normalized))
        fun remote() = raw.obj("addonDetails").obj("remoteAddon")
        return Pending(current = { generation == manifestGeneration }, ready = {
            when (remote().obj("content").str("type")) {
                "Ready" -> true
                "Err" -> throw Rejected(CoreErrorCategory.NETWORK)
                else -> false
            }
        }) {
            val loaded = remote().obj("content").obj("content")
            if (selectedManifest() != loaded.str("transportUrl") || loaded.str("transportUrl") == null)
                throw Rejected(CoreErrorCategory.INVALID_RESPONSE)
            accept(describeAddon(loaded))
            null
        }
    }
    // AddonDetails.selected and the returned descriptor both use the core's canonical URL. The loadable
    // wrapper itself uses a different, snake_case field name.
    private fun selectedManifest() = raw.obj("addonDetails").obj("selected").str("transportUrl")

    private fun describeAddon(loaded: JsonObject): AddonPreview {
        val manifest = loaded.obj("manifest")
        val projected = CoreProjection.project(obj("ctx" to obj("profile" to obj("addons" to JsonArray(listOf(loaded)))))).addons.single()
        return AddonPreview(projected.manifestId, projected.name, SafeDiagnostics.displayText(manifest.str("description").orEmpty()),
            projected.catalogs, projected.supportsConfiguration, manifest.obj("behaviorHints").bool("configurationRequired"), projected.types,
            manifest.arr("resources").mapNotNull { (it as? JsonPrimitive)?.contentOrNull ?: (it as? JsonObject)?.str("name") }, loaded)
    }
    /**
     * At start, fetches the bundled Cinemeta's manifest again so a newer one replaces the stored copy. Only an installed
     * Cinemeta is refreshed; a removed or disabled one is never brought back. The command lock is held only to start the
     * request, to look at it and to install, never while the network answers: Home's first catalogs, asked for at the
     * same moment, used to queue behind this fetch for up to [timeoutMs] on every cold start.
     */
    internal suspend fun refreshBundledCinemeta(timeoutMs: Long = 2_500) {
        fun bundled() = raw.obj("ctx").obj("profile").arr("addons").mapNotNull { it as? JsonObject }
            .firstOrNull { it.obj("manifest").str("id") == "com.linvo.cinemeta" }?.str("transportUrl")
        try {
            val url = commands.withLock {
                if (closed || manifestGeneration != 0L) return
                val url = bundled() ?: return
                driver.dispatch("AddonDetails", obj("action" to "Unload"))
                load("AddonDetails", "AddonDetails", obj("transportUrl" to url))
                url
            }
            val loaded = withTimeoutOrNull(timeoutMs) {
                while (true) {
                    val outcome = commands.withLock {
                        if (closed || manifestGeneration != 0L) return@withTimeoutOrNull null
                        refresh()
                        val remote = raw.obj("addonDetails").obj("remoteAddon")
                        // Someone else's preview replaced this request: leave it to them.
                        if (selectedManifest() != url) return@withTimeoutOrNull null
                        remote.obj("content")
                    }
                    when (outcome.str("type")) {
                        "Ready" -> return@withTimeoutOrNull outcome.obj("content")
                        "Err" -> return@withTimeoutOrNull null
                    }
                    delay(40)
                }
                @Suppress("UNREACHABLE_CODE") null
            } ?: return
            commands.withLock {
                if (closed || manifestGeneration != 0L || bundled() != url || loaded.str("transportUrl") != url) return
                installDescriptor(loaded)
                refresh()
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { commands.withLock { fail(CoreOperation.INSTALL, CoreErrorCategory.NETWORK) } }
    }
    private fun details(type: String, id: String, videoId: String?) {
        detailsGeneration++
        load("MetaDetails", "MetaDetails", obj("metaPath" to path("meta", type, id),
            "streamPath" to videoId?.let { path("stream", type, it) }, "guessStream" to false))
    }
    /**
     * Marks a whole series (issue #69): watched ticks every episode already released (specials
     * aside), unwatched clears every episode. The core applies each action before the next.
     */
    private fun markSeries(id: String, watched: Boolean) {
        val videos = findMedia("series", id).arr("videos").mapNotNull { it as? JsonObject }
        val now = System.currentTimeMillis()
        fun released(video: JsonObject) = video.str("released")
            ?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() <= now }.getOrNull() } ?: false
        send("MetaDetails", "MetaDetails", "MarkAsWatched", JsonPrimitive(watched))
        videos.groupBy { (it["season"] as? JsonPrimitive)?.intOrNull }.forEach { (season, episodes) ->
            if (season == null || (watched && season == 0)) return@forEach
            val due = if (watched) episodes.filter(::released) else episodes
            when {
                due.isEmpty() -> Unit
                due.size == episodes.size -> send("MetaDetails", "MetaDetails", "MarkSeasonAsWatched", JsonArray(listOf(JsonPrimitive(season), JsonPrimitive(watched))))
                else -> due.forEach { send("MetaDetails", "MetaDetails", "MarkVideoAsWatched", JsonArray(listOf(it, JsonPrimitive(watched)))) }
            }
        }
    }
    private fun withDetails(type: String, id: String, playback: Long? = null, action: () -> Pending?): Pending? {
        fun ready() = state.value.details?.let { it.type == type && it.id == id } == true
        if (ready()) return action()
        details(type, id, null)
        val generation = detailsGeneration
        return Pending(
            current = { generation == detailsGeneration && (playback == null || playback == playbackGeneration) },
            ready = {
                val snapshot = state.value
                if (!snapshot.detailsLoading && !ready()) {
                    snapshot.errors.firstOrNull { it.operation == CoreOperation.DETAILS }?.let { throw Rejected(it.category) }
                }
                ready()
            },
            complete = action,
        )
    }

    private fun startPlayback(command: CoreCommand.StartPlayback): Pending? {
        val s = command.selection
        val imported = s.importedMedia
        val generation = ++playbackGeneration
        if (imported != null) {
            val trusted = requireNotNull(imports).requireCurrent(imported)
            require(s.type == "other" && s.videoId == trusted.id && s.metaId == trusted.id && command.metaId == trusted.id)
            require(s.stream.addonKey == IMPORT_ADDON_KEY && s.stream.payload == trusted.descriptor().payload)
            return loadPlayer(s, trusted.id, generation, request(IMPORT_BASE, "meta", "other", trusted.id),
                request(IMPORT_BASE, "stream", "other", trusted.id), trusted.metadata())
        }
        // Addon payload fields never opt into trusted inline metadata.
        require(!s.videoId.startsWith("kleer-import:") && !command.metaId.startsWith("kleer-import:"))
        return withDetails(s.type, command.metaId, generation) {
            val meta = raw.obj("metaDetails").arr("metaItems").mapNotNull { it as? JsonObject }
                .firstOrNull { it.obj("content").str("type") == "Ready" }?.obj("request") ?: throw IllegalArgumentException()
            loadPlayer(s, command.metaId, generation, meta, request(transport(s.stream.addonKey), "stream", s.type, s.videoId))
        }
    }

    /** Player performs its own metadata request. A cancelled start can unload only the player it loaded. */
    private fun loadPlayer(s: SelectedStream, metaId: String, generation: Long, meta: JsonObject,
        stream: JsonObject, localMeta: JsonObject? = null): Pending {
        progressFlushedAt = null
        val payload = if (localMeta != null) s.stream.payload else
            JsonObject(s.stream.payload.filterKeys { it != "title" || "description" !in s.stream.payload })
        val args = obj("stream" to payload, "streamRequest" to stream, "metaRequest" to meta,
            "subtitlesPath" to if (localMeta == null) path("subtitles", s.type, s.videoId) else null)
        load("Player", "Player", if (localMeta == null) args else JsonObject(args + ("localMeta" to localMeta)))
        return Pending(current = {
            val selected = raw.obj("player").obj("selected")
            generation == playbackGeneration && selected.obj("metaRequest") == meta && selected.obj("streamRequest") == stream &&
                (if (localMeta != null) selected.obj("localMeta").str("id") == localMeta.str("id")
                else selected["localMeta"] == null || selected["localMeta"] == JsonNull)
        }, ready = {
            state.value.errors.firstOrNull { it.requestKey == "player-metadata" }?.let { throw Rejected(it.category) }
            val item = raw.obj("player").obj("libraryItem")
            item.str("_id") == metaId && item.str("type") == s.type
        }, onCancel = ::stopPlayback)
    }
    /** Seek sets the position without changing the episode. Name the new video before its first Seek. */
    private fun adoptPlayingVideo() {
        val player = raw.obj("player")
        val playing = player.obj("selected").obj("streamRequest").obj("path").str("id") ?: return
        val item = player.obj("libraryItem")
        if (item.isNotEmpty() && item.obj("state").str("video_id") != playing)
            send("Player", "Player", "TimeChanged", obj("time" to 0, "duration" to 0, "device" to "Kleer"))
    }
    // ---- Kleer account sync (docs/superpowers/specs/2026-12-02-tv-phone-sync.md); driven by account.AccountSync ----

    private fun touchAddons(keys: List<String>) {
        val now = System.currentTimeMillis()
        keys.forEach { addonChanges[it] = now to true }
    }
    internal fun authKey(): String? = raw.obj("ctx").obj("profile").obj("auth").str("key")
    /** Small account values kept beside the core's own (the cached profile list). Null when there is no storage. */
    internal fun storedText(key: String): String? = (storage?.get(key) as? Storage.Result.Ok)?.value
    internal fun storeText(key: String, value: String?) { storage?.set(key, value) }
    private fun libraryItems(): List<JsonObject> = raw.obj("library").obj("items").values.mapNotNull { it as? JsonObject }
    private fun syncable(item: JsonObject, now: Long): Boolean {
        val mtime = item.str("_mtime")?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: return false
        return item.str("type") != "other" && (!item.bool("removed") || mtime > now - 365L * 24 * 3600 * 1000)
    }
    /** Library items as the core would sync them, with their own change times. */
    internal suspend fun syncableLibrary(): List<JsonObject> = withContext(Dispatchers.IO) {
        commands.withLock { refresh(); val now = System.currentTimeMillis(); libraryItems().filter { syncable(it, now) } }
    }
    internal suspend fun libraryMtimes(): Map<String, Long> = syncableLibrary().mapNotNull { item ->
        val id = item.str("_id") ?: return@mapNotNull null
        id to (item.str("_mtime")?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: return@mapNotNull null)
    }.toMap()
    /**
     * This device's addons as account changes. [all] sends every addon (first sign-in: addons nobody touched go with
     * time 0, so the account's own choices win over defaults); otherwise only changes not yet sent, removals included.
     */
    internal suspend fun pendingAddonChanges(all: Boolean): List<AddonChange> = withContext(Dispatchers.IO) {
        commands.withLock {
            refresh()
            val active = raw.obj("ctx").obj("profile").arr("addons").mapNotNull { it as? JsonObject }
            val activeKeys = active.map(::key).toSet()
            val local = (active + disabled.filter { key(it) !in activeKeys }).associateBy(::key)
            val order = state.value.addons.map { it.key }
            val present = local.map { (k, d) ->
                val (mtime, dirty) = addonChanges[k] ?: (0L to false)
                Triple(AddonChange(k, d, k in activeKeys, false, order.indexOf(k).coerceAtLeast(0).toDouble(), mtime), dirty, k)
            }
            val removed = addonChanges.filter { (k, v) -> v.second && k !in local }
                .map { (k, v) -> Triple(AddonChange(k, null, false, true, 0.0, v.first), true, k) }
            (present + removed).filter { all || it.second }.map { it.first }
        }
    }
    internal fun hasUnsentAddonChanges() = addonChanges.values.any { it.second }
    /** Makes this device's addons match the account's merged list. Changes made since [sent] stay pending. */
    internal suspend fun applyAccountAddons(addons: List<AccountAddon>, sent: List<AddonChange>) = withContext(Dispatchers.IO) {
        commands.withLock {
            refresh()
            val sentTimes = sent.associate { it.key to it.mtime }
            val target = addons.sortedBy { it.position }
            val targetKeys = target.map { it.key }.toSet()
            val active = raw.obj("ctx").obj("profile").arr("addons").mapNotNull { it as? JsonObject }
            val activeKeys = active.map(::key).toSet()
            for (addon in target) {
                if (key(addon.descriptor) != addon.key) continue
                val local = JsonObject(addon.descriptor + ("flags" to JsonObject(addon.descriptor.obj("flags") + ("protected" to JsonPrimitive(false)))))
                if (addon.enabled) {
                    if (addon.key !in activeKeys) runCatching { send("Ctx", "Ctx", "InstallAddon", local) }
                    disabled.removeAll { key(it) == addon.key }
                } else {
                    active.firstOrNull { key(it) == addon.key }?.let { runCatching { send("Ctx", "Ctx", "UninstallAddon", it) } }
                    if (disabled.none { key(it) == addon.key }) disabled.add(local)
                }
            }
            active.filter { key(it) !in targetKeys }.forEach { runCatching { send("Ctx", "Ctx", "UninstallAddon", it) } }
            disabled.removeAll { key(it) !in targetKeys }
            addonOrder = target.map { it.key }.toMutableList()
            addonLabels.keys.retainAll(targetKeys)
            for (addon in target) {
                val local = addonChanges[addon.key]
                if (local == null || !local.second || local.first <= (sentTimes[addon.key] ?: Long.MIN_VALUE)) addonChanges[addon.key] = addon.mtime to false
            }
            addonChanges.keys.filter { it !in targetKeys }.forEach { k ->
                val local = addonChanges.getValue(k)
                if (!local.second || local.first <= (sentTimes[k] ?: Long.MIN_VALUE)) addonChanges.remove(k)
            }
            saveManagement(); refresh(); applyOrder(); refresh()
        }
    }
    /** Signs the core in with a Kleer session key and waits until it has pulled the account. */
    internal suspend fun authenticate(authKey: String): Boolean = withContext(Dispatchers.IO) {
        commands.withLock { send("Ctx", "Ctx", "Authenticate", obj("type" to "LoginWithToken", "token" to authKey)) }
        withTimeoutOrNull(30_000) {
            while (commands.withLock { refresh(); authKey() } != authKey) delay(100)
            true
        } ?: false
    }
    /** Back to a fresh Guest: the account's progress, Library and addons leave this device. */
    internal suspend fun signOutToGuest() = withContext(Dispatchers.IO) {
        commands.withLock {
            send("Ctx", "Ctx", "Logout")
            disabled.clear(); addonOrder.clear(); addonLabels.clear(); addonChanges.clear()
            saveManagement(); refresh()
        }
    }
    internal suspend fun syncLibraryWithAccount() = withContext(Dispatchers.IO) {
        commands.withLock { if (authKey() != null) send("Ctx", "Ctx", "SyncLibraryWithAPI"); refresh() }
    }
    private fun key(descriptor: JsonObject) = opaqueKey(descriptor.str("transportUrl").orEmpty())
    private fun installDescriptor(descriptor: JsonObject) {
        require(!descriptor.obj("manifest").obj("behaviorHints").bool("configurationRequired"))
        val local = JsonObject(descriptor + ("flags" to JsonObject(descriptor.obj("flags") + ("protected" to JsonPrimitive(false)))))
        send("Ctx", "Ctx", "InstallAddon", local)
        disabled.removeAll { key(it) == key(local) }; touchAddons(listOf(key(local))); saveManagement()
    }
    /** A failed prerequisite write must not leave an unapplied user action for a later retry/restart. */
    private fun changeManagementBeforeNative(change: () -> Unit) {
        val previousDisabled = disabled.toList()
        val previousOrder = addonOrder.toMutableList()
        val previousLabels = addonLabels.toMap()
        try {
            change()
            saveManagement()
        } catch (failure: Exception) {
            disabled.clear(); disabled.addAll(previousDisabled)
            addonOrder = previousOrder
            addonLabels.clear(); addonLabels.putAll(previousLabels)
            // Keep saveManagement's sticky failure and revision; only a successful write acknowledges it.
            throw failure
        }
    }
    private fun saveManagement() {
        managementRevision++
        val value = obj("disabled" to JsonArray(disabled.toList()), "order" to JsonArray(addonOrder.map(::JsonPrimitive)),
            "labels" to JsonObject(addonLabels.mapValues { JsonPrimitive(it.value) }))
        val changes = JsonObject(addonChanges.mapValues { (_, v) -> obj("m" to v.first, "d" to v.second) })
        if (storage?.set("kleer_addons", value.toString()) is Storage.Result.Err ||
            storage?.set("kleer_addon_sync", changes.toString()) is Storage.Result.Err) {
            managementPersistenceError = CoreError(CoreOperation.STORAGE, "addon-preferences", CoreErrorCategory.STORAGE)
            throw CoreStorageException()
        }
        managementPersistenceError = null
    }
    private fun applyOrder() {
        val active = raw.obj("ctx").obj("profile").arr("addons").mapNotNull { it as? JsonObject }
        val ordered = active.sortedBy { addonOrder.indexOf(key(it)).let { index -> if (index < 0) Int.MAX_VALUE else index } }
        send("Ctx", "Ctx", "ReorderAddons", JsonArray(ordered.map { requireNotNull(it["transportUrl"]) }))
    }
    private fun descriptor(key: String): JsonObject = (raw.obj("ctx").obj("profile").arr("addons").mapNotNull { it as? JsonObject } + disabled)
        .firstOrNull { opaqueKey(it.str("transportUrl").orEmpty()) == key } ?: throw IllegalArgumentException()
    private fun transport(key: String) = requireNotNull(descriptor(key).str("transportUrl"))
    /** Removed native records retain history even when all transient browse models are empty. */
    private fun storedLibraryMetadata(type: String, id: String): JsonObject? {
        val item = (raw.obj("ctx").obj("library").obj("items")[id]
            ?: raw.obj("library").obj("items")[id]) as? JsonObject ?: return null
        if (item.str("_id") != id || item.str("type") != type) return null
        return JsonObject(item.filterKeys { it in setOf("type", "name", "poster", "posterShape", "behaviorHints") } +
            ("id" to JsonPrimitive(id)))
    }
    private fun findMedia(type: String, id: String): JsonObject = sequenceOf(state.value.details).plus(state.value.catalogRows.asSequence().flatMap { it.items.asSequence() })
        .plus(state.value.searchRows.asSequence().flatMap { it.items.asSequence() }).filterNotNull().firstOrNull { it.type == type && it.id == id }?.payload ?: throw IllegalArgumentException()
    private fun load(field: String, model: String, args: JsonObject) {
        driver.dispatch(field, obj("action" to "Load", "args" to obj("model" to model, "args" to args)))
        if (model == "CatalogsWithExtra") {
            // Upstream Load plans eligible catalogs; LoadRange starts those requests.
            val planned = Json.parseToJsonElement(driver.snapshot()).jsonObject.obj(field.lowercase()).arr("catalogs").size
            if (planned > 0) send(field, "CatalogsWithExtra", "LoadRange", obj("start" to 0, "end" to planned - 1))
        }
    }
    private fun send(field: String, action: String, sub: String, args: JsonElement? = null) = driver.dispatch(field, obj("action" to action, "args" to obj("action" to sub, "args" to args)))
    override fun close() {
        if (!closed) {
            closed = true; scope.cancel()
            try { driver.dispatch("Player", obj("action" to "Unload")) } finally { driver.close() }
        }
    }
    companion object {
        private const val FAST_POLL_MS = 100L
        private const val BUSY_POLL_MS = 250L
        private const val IDLE_POLL_MS = 750L
        private const val ACTIVE_WINDOW_MS = 1_500L
        private const val PROGRESS_FLUSH_MS = 30_000L
        private fun nowMs() = System.nanoTime() / 1_000_000L
        suspend fun open(context: Context): CoreFacade = withContext(Dispatchers.IO) {
            val storage = CoreStorage(context.applicationContext)
            val host = NativeCoreHost.start(storage)
            try { CoreFacade(object : CoreDriver {
                override fun snapshot() = host.snapshot()
                override fun revision() = host.revision()
                override fun dispatch(field: String, action: JsonObject) = host.dispatch(field, action.toString())
                override fun close() = host.close()
            }, storage = storage).also { facade -> facade.scope.launch { facade.refreshBundledCinemeta() } }
            } catch (_: Exception) { host.close(); throw IllegalStateException("Core initialization failed") }
        }
    }
}
internal fun obj(vararg pairs: Pair<String, Any?>): JsonObject = JsonObject(pairs.associate { (key, value) -> key to when (value) {
    null -> JsonNull; is JsonElement -> value; is Boolean -> JsonPrimitive(value); is Number -> JsonPrimitive(value); else -> JsonPrimitive(value.toString())
} })
private fun safeLocalLabel(value: String) = SafeDiagnostics.displayText(value).replace(Regex("\\s+"), " ").trim().take(60)
internal fun extras(values: Map<String, String>, selections: Map<String, List<String>> = emptyMap()) = JsonArray(
    values.filterKeys { it !in selections }.map { JsonArray(listOf(JsonPrimitive(it.key), JsonPrimitive(it.value))) } +
        selections.flatMap { (name, options) -> options.distinct().map { JsonArray(listOf(JsonPrimitive(name), JsonPrimitive(it))) } })
internal fun path(resource: String, type: String, id: String, extra: Map<String, String> = emptyMap(), selections: Map<String, List<String>> = emptyMap()) = obj("resource" to resource, "type" to type, "id" to id, "extra" to extras(extra, selections))
internal fun request(base: String, resource: String, type: String, id: String, extra: Map<String, String> = emptyMap(), selections: Map<String, List<String>> = emptyMap()) = obj("base" to base, "path" to path(resource, type, id, extra, selections))
private fun operation(command: CoreCommand) = when (command) {
    is CoreCommand.InstallAddon, is CoreCommand.InstallPreview -> CoreOperation.INSTALL
    is CoreCommand.RemoveAddon, is CoreCommand.SetAddonEnabled, is CoreCommand.SetAddonLabel, is CoreCommand.ReorderAddons -> CoreOperation.ADDONS
    is CoreCommand.LoadCatalog, is CoreCommand.RetryCatalog -> CoreOperation.CATALOG
    is CoreCommand.Search -> CoreOperation.SEARCH
    is CoreCommand.LoadDetails -> CoreOperation.DETAILS
    is CoreCommand.LoadStreams -> CoreOperation.STREAMS
    is CoreCommand.SetLibraryMembership, is CoreCommand.ClearProgress, is CoreCommand.SetWatched -> CoreOperation.LIBRARY
    CoreCommand.RetryLibraryPersistence, CoreCommand.RetryProfilePersistence -> CoreOperation.STORAGE
    else -> CoreOperation.PLAYBACK
}
