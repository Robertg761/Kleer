package app.kleer.imports

import app.kleer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

sealed class ImportInput {
    class Magnet(val value: String) : ImportInput()
    class Document(val uri: String) : ImportInput()
    final override fun toString() = "ImportInput([private])"
}
class ImportFile(val index: Int, val name: String, val size: Long) {
    override fun toString() = "ImportFile([private])"
}
class ImportResolution(val hash: String, val files: List<ImportFile>, val defaultIndex: Int) {
    override fun toString() = "ImportResolution([private])"
}
class ImportEntry(val id: String, val name: String, internal val media: ImportedMedia? = null) {
    override fun toString() = "ImportEntry([private])"
}
interface ImportSession {
    suspend fun ready(): ImportResolution
    fun cancel()
    suspend fun close()
}
interface ImportServices {
    suspend fun readDocument(uri: String): ImportedSource
    suspend fun open(source: ImportedSource): ImportSession
    suspend fun entries(): List<ImportEntry>
    suspend fun register(source: ImportedSource, result: ImportResolution, file: ImportFile): SelectedStream?
    suspend fun reopen(entry: ImportEntry): SelectedStream
    suspend fun awaitPlaybackStop(): CoreCommandResult
}
enum class ImportPhase { INPUT, RESOLVING, CHOOSING, SAVING, FAILED }
data class ImportState(val phase: ImportPhase = ImportPhase.INPUT, val input: ImportInput? = null,
    val files: List<ImportFile> = emptyList(), val selectedIndex: Int? = null,
    val entries: List<ImportEntry> = emptyList(), val message: String? = null, val launch: SelectedStream? = null) {
    override fun toString() = "ImportState($phase,[private])"
}
/** Main-dispatcher state machine. No input starts metadata work until Open. */
class ImportController(private val scope: CoroutineScope, private val services: ImportServices) {
    private val mutableState = MutableStateFlow(ImportState())
    val state = mutableState.asStateFlow()
    private var generation = 0L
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
        mutableState.value = state.value.copy(phase = ImportPhase.RESOLVING, input = input)
        job = scope.launch {
            var captured: ImportSession? = null
            try {
                val owned = when (input) {
                    is ImportInput.Magnet -> ImportedSource.magnet(input.value.trim())
                    is ImportInput.Document -> services.readDocument(input.uri)
                }
                ensureActive()
                if (generation != token) return@launch
                val opened = services.open(owned)
                captured = opened
                if (generation == token) session = opened
                ensureActive()
                val resolved = opened.ready()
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
                    selectedIndex = resolved.defaultIndex, message = null)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (generation == token) mutableState.value = state.value.copy(phase = ImportPhase.FAILED,
                    message = "This torrent could not be opened. Check the input and try again.")
            } finally {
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
    fun choose(index: Int) {
        if (state.value.phase == ImportPhase.CHOOSING && state.value.files.any { it.index == index })
            mutableState.value = state.value.copy(selectedIndex = index, message = null)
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
                    message = if (selected == null) "This import could not be saved. Try Play again." else null)
                if (selected != null) refresh()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (generation == token) mutableState.value = state.value.copy(phase = ImportPhase.CHOOSING,
                    message = "This import could not be saved. Try Play again.")
            }
        }
    }
    fun reopen(entry: ImportEntry) {
        cancel()
        val token = generation
        mutableState.value = state.value.copy(phase = ImportPhase.SAVING)
        job = scope.launch {
            try {
                check(services.awaitPlaybackStop() == CoreCommandResult.Success)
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
        scope.launch {
            try {
                val entries = services.entries()
                if (generation == token) mutableState.value = state.value.copy(entries = entries)
            } catch (_: CancellationException) { /* Owner cancellation has no UI result. */ }
            catch (_: Exception) {
                if (generation == token) mutableState.value = state.value.copy(message = "Saved imports could not be loaded.")
            }
        }
    }
}
