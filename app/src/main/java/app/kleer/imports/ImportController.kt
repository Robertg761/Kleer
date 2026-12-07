package app.kleer.imports

import app.kleer.core.*
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

sealed class ImportInput {
    class Magnet(val value: String) : ImportInput()
    class Document(val uri: String) : ImportInput()
    final override fun toString() = "ImportInput([private])"
}
class ImportFile(val index: Int, val name: String, val size: Long) {
    val detail: String get() {
        val type = name.substringAfterLast('.', "video").uppercase(Locale.ROOT)
        val amount = when {
            size < 1_000 -> "$size B"
            size < 1_000_000 -> "${compact(size / 1_000.0)} KB"
            size < 1_000_000_000 -> "${compact(size / 1_000_000.0)} MB"
            else -> "${compact(size / 1_000_000_000.0)} GB"
        }
        return "$type · $amount"
    }
    private fun compact(value: Double) = String.format(Locale.ROOT, "%.1f", value).removeSuffix(".0")
    override fun toString() = "ImportFile([private])"
}
/** The torrent opened but holds nothing Kleer can play; [message] tells the user why. */
class ImportRefusedException(message: String) : Exception(message)
class ImportResolution(val hash: String, val files: List<ImportFile>, val defaultIndex: Int) {
    override fun toString() = "ImportResolution([private])"
}
class ImportEntry(val id: String, val name: String, internal val media: ImportedMedia? = null) {
    override fun toString() = "ImportEntry([private])"
}
interface ImportSession {
    suspend fun ready(): ImportResolution
    fun isStalled(): Boolean = false
    fun cancel()
    suspend fun close()
}
interface ImportServices {
    suspend fun readDocument(uri: String): ImportedSource
    suspend fun open(source: ImportedSource): ImportSession
    suspend fun entries(): List<ImportEntry>
    suspend fun register(source: ImportedSource, result: ImportResolution, file: ImportFile): SelectedStream?
    suspend fun remove(id: String): CoreCommandResult
    suspend fun reopen(entry: ImportEntry): SelectedStream
    suspend fun awaitPlaybackStop(): CoreCommandResult
}
enum class ImportPhase { INPUT, RESOLVING, CHOOSING, SAVING, REMOVING, FAILED }
data class ImportState(val phase: ImportPhase = ImportPhase.INPUT, val input: ImportInput? = null,
    val files: List<ImportFile> = emptyList(), val selectedIndex: Int? = null,
    val entries: List<ImportEntry> = emptyList(), val message: String? = null, val launch: SelectedStream? = null,
    val metadataElapsedSeconds: Int = 0, val metadataWaiting: Boolean = false,
    val removalCandidate: ImportEntry? = null, val capacityReached: Boolean = false) {
    override fun toString() = "ImportState($phase,[private])"
}
/** Main-dispatcher state machine. No input starts metadata work until Open. */
class ImportController(private val scope: CoroutineScope, private val services: ImportServices,
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val metadataWaitMs: Long = 15_000, private val metadataTimeoutMs: Long = 90_000,
    private val metadataTickMs: Long = 1_000) {
    private val mutableState = MutableStateFlow(ImportState())
    val state = mutableState.asStateFlow()
    private var generation = 0L
    private var entriesRequest = 0L
    private var job: Job? = null
    private var session: ImportSession? = null
    private var source: ImportedSource? = null
    private var resolution: ImportResolution? = null
    private var playback: SelectedStream? = null
    fun pending(input: ImportInput) {
        cancel()
        mutableState.value = mutableState.value.copy(input = input)
    }
    fun open() {
        val input = state.value.input ?: return
        cancel()
        val token = generation
        mutableState.value = state.value.copy(phase = ImportPhase.RESOLVING, input = input,
            message = null, capacityReached = false, metadataElapsedSeconds = 0, metadataWaiting = false)
        job = scope.launch {
            var captured: ImportSession? = null
            var timer: Job? = null
            try {
                val started = clockMillis()
                timer = scope.launch {
                    while (isActive && generation == token && state.value.phase == ImportPhase.RESOLVING) {
                        delay(metadataTickMs)
                        if (generation != token || state.value.phase != ImportPhase.RESOLVING) break
                        val elapsedMs = (clockMillis() - started).coerceAtLeast(0)
                        val seconds = (elapsedMs / 1_000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        val waiting = elapsedMs >= metadataWaitMs || captured?.isStalled() == true
                        if (state.value.metadataElapsedSeconds != seconds || state.value.metadataWaiting != waiting)
                            mutableState.value = state.value.copy(metadataElapsedSeconds = seconds, metadataWaiting = waiting)
                    }
                }
                val (owned, opened, resolved) = withTimeout(metadataTimeoutMs) {
                    val owned = when (input) {
                        is ImportInput.Magnet -> ImportedSource.magnet(input.value.trim())
                        is ImportInput.Document -> services.readDocument(input.uri)
                    }
                    ensureActive()
                    if (generation != token) throw CancellationException()
                    val opened = services.open(owned)
                    captured = opened
                    if (generation == token) session = opened
                    ensureActive()
                    Triple(owned, opened, opened.ready())
                }
                ensureActive()
                // Metadata ownership must be released before file choices can start a new player session.
                opened.cancel()
                withContext(NonCancellable) { opened.close() }
                if (session === opened) session = null
                captured = null
                ensureActive()
                if (generation != token) return@launch
                require(resolved.files.any { it.index == resolved.defaultIndex })
                source = owned; resolution = resolved
                mutableState.value = state.value.copy(phase = ImportPhase.CHOOSING, files = resolved.files,
                    selectedIndex = resolved.defaultIndex, message = null, metadataWaiting = false)
            } catch (_: TimeoutCancellationException) {
                if (generation == token) mutableState.value = state.value.copy(phase = ImportPhase.FAILED,
                    metadataWaiting = false,
                    message = "No video files were found within 90 seconds. Peers may be unavailable. Retry or change the input.")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (generation == token) mutableState.value = state.value.copy(phase = ImportPhase.FAILED,
                    message = (error as? ImportRefusedException)?.message ?: "This torrent could not be opened. Check the input and try again.")
            } finally {
                timer?.cancel()
                captured?.let { old ->
                    old.cancel()
                    withContext(NonCancellable) { runCatching { old.close() } }
                    if (session === old) session = null
                }
            }
        }
    }
    fun cancel() {
        generation++
        session?.cancel(); session = null
        job?.cancel(); job = null
        source = null; resolution = null
        mutableState.value = ImportState(input = state.value.input, entries = state.value.entries)
    }
    /**
     * Back, one level at a time: an open question closes, then anything under way (finding files, the file list)
     * returns to the input. False when there is nothing to step out of, and the screen itself is left.
     */
    fun back(): Boolean = when {
        state.value.phase == ImportPhase.REMOVING -> true
        state.value.removalCandidate != null -> { cancelRemoval(); true }
        state.value.phase == ImportPhase.INPUT || state.value.phase == ImportPhase.FAILED -> false
        else -> { cancel(); true }
    }
    fun choose(index: Int) {
        if (state.value.phase == ImportPhase.CHOOSING && state.value.files.any { it.index == index })
            mutableState.value = state.value.copy(selectedIndex = index, message = null)
    }
    fun requestRemoval(entry: ImportEntry) {
        if (state.value.phase in setOf(ImportPhase.RESOLVING, ImportPhase.SAVING, ImportPhase.REMOVING)) return
        if (state.value.entries.none { it.id == entry.id }) return
        mutableState.value = state.value.copy(removalCandidate = entry, message = null)
    }
    fun cancelRemoval() { mutableState.value = state.value.copy(removalCandidate = null) }
    fun confirmRemoval() {
        val candidate = state.value.removalCandidate ?: return
        if (state.value.phase in setOf(ImportPhase.RESOLVING, ImportPhase.SAVING, ImportPhase.REMOVING)) return
        if (state.value.entries.none { it.id == candidate.id }) { cancelRemoval(); return }
        val previousPhase = state.value.phase
        val token = generation
        mutableState.value = state.value.copy(phase = ImportPhase.REMOVING, message = null)
        job = scope.launch {
            try {
                val result = services.remove(candidate.id)
                ensureActive()
                if (generation != token) return@launch
                if (result == CoreCommandResult.Success) {
                    mutableState.value = state.value.copy(phase = previousPhase,
                        entries = state.value.entries.filterNot { it.id == candidate.id },
                        removalCandidate = null, capacityReached = false,
                        message = "Removed ${candidate.name} from saved imports.")
                    refresh()
                } else mutableState.value = state.value.copy(phase = previousPhase,
                    message = "This saved import could not be removed. Try again.")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (generation == token) mutableState.value = state.value.copy(phase = previousPhase,
                    message = "This saved import could not be removed. Try again.")
            }
        }
    }
    fun play() {
        if (state.value.phase != ImportPhase.CHOOSING) return
        val owned = source ?: return; val resolved = resolution ?: return
        val file = resolved.files.singleOrNull { it.index == state.value.selectedIndex } ?: return
        val token = generation
        mutableState.value = state.value.copy(phase = ImportPhase.SAVING, message = null)
        job = scope.launch {
            try {
                val selected = services.register(owned, resolved, file)
                ensureActive()
                if (generation != token) return@launch
                mutableState.value = state.value.copy(phase = ImportPhase.CHOOSING, launch = selected,
                    message = if (selected == null) "This import could not be saved. Try Play again." else null,
                    capacityReached = false)
                if (selected != null) refresh()
            } catch (_: ImportCapacityException) {
                if (generation == token) mutableState.value = state.value.copy(phase = ImportPhase.CHOOSING,
                    capacityReached = true,
                    message = "You can save up to 16 imports. Remove one from Your imports, then try Play again.")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (generation == token) mutableState.value = state.value.copy(phase = ImportPhase.CHOOSING,
                    message = "This import could not be saved. Try Play again.")
            }
        }
    }
    fun reopen(entry: ImportEntry) = reopenEntry { entry }
    /** Home resume keeps registry provenance instead of requesting addon metadata for private IDs. */
    fun reopen(id: String) = reopenEntry { services.entries().single { it.id == id } }
    private fun reopenEntry(resolve: suspend () -> ImportEntry) {
        cancel()
        val token = generation
        mutableState.value = state.value.copy(phase = ImportPhase.SAVING)
        job = scope.launch {
            try {
                check(services.awaitPlaybackStop() == CoreCommandResult.Success)
                ensureActive()
                if (generation != token) return@launch
                val entry = resolve()
                ensureActive()
                if (generation != token) return@launch
                val selected = services.reopen(entry)
                ensureActive()
                if (generation != token) return@launch
                mutableState.value = state.value.copy(phase = ImportPhase.INPUT, launch = selected)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (generation == token) mutableState.value = state.value.copy(phase = ImportPhase.INPUT,
                    message = "This import could not be reopened. Try again.")
            }
        }
    }
    fun consumeLaunch(selection: SelectedStream): Boolean {
        if (state.value.launch !== selection) return false
        playback = selection
        mutableState.value = state.value.copy(launch = null)
        return true
    }
    fun returned() {
        playback = null
        cancel(); refresh()
    }
    fun clearPlayback() { playback = null }
    val hasPlayback: Boolean get() = playback != null
    fun refresh() {
        val token = generation
        val request = ++entriesRequest
        scope.launch {
            try {
                val entries = services.entries()
                if (generation == token && entriesRequest == request) mutableState.value = state.value.copy(entries = entries)
            } catch (_: CancellationException) { /* Owner cancellation has no UI result. */ }
            catch (_: Exception) {
                if (generation == token && entriesRequest == request) mutableState.value = state.value.copy(message = "Saved imports could not be loaded.")
            }
        }
    }
}
