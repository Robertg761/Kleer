package app.kleer.imports

import android.content.Context
import androidx.lifecycle.ViewModel
import app.kleer.core.*
import app.kleer.playback.torrent.*
import app.kleer.playback.PlaybackFailure
import app.kleer.playback.PlaybackRuntime
import kotlinx.coroutines.*

class ImportsViewModel(context: Context, core: CoreFacade) : ViewModel() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val controller = ImportController(scope, AndroidImportServices(context.applicationContext, core))
    init { controller.refresh() }
    override fun onCleared() { controller.cancel(); scope.cancel() }
}

private class AndroidImportServices(private val context: Context, private val core: CoreFacade) : ImportServices {
    override suspend fun readDocument(uri: String) = TorrentDocument.read(context.contentResolver, uri)
    override suspend fun open(source: ImportedSource): ImportSession {
        val torrent = when (source) {
            is ImportedSource.Magnet -> TorrentSource.magnet(source.uri)
            is ImportedSource.Torrent -> TorrentSource.localTorrent(source.bytes())
        }
        val session = TorrentSessionCoordinator.shared.open(context.cacheDir, torrent)
        return object : ImportSession {
            override suspend fun ready(): ImportResolution {
                val selected = try { session.awaitReady() } catch (error: TorrentSessionException) {
                    // A Blu-ray folder without a main clip opened fine; say why nothing can be chosen from it.
                    if (error.failure == TorrentSessionFailure.DISC_WITHOUT_MAIN) throw ImportRefusedException(PlaybackFailure.DISC_FOLDER.message)
                    throw error
                }
                val files = importFiles(selected.layout.files, selected.file.index)
                return ImportResolution(selected.canonicalInfoHash, files, selected.file.index)
            }
            override fun isStalled() = session.state.value == TorrentSessionState.Stalled
            override fun cancel() = session.cancel()
            override suspend fun close() = session.close()
        }
    }
    override suspend fun entries() = core.importedMedia().map { ImportEntry(it.id, it.name, it) }
    override suspend fun register(source: ImportedSource, result: ImportResolution, file: ImportFile): SelectedStream? {
        require(result.files.any { it === file })
        return when (val registered = core.registerImportedTorrent(result.hash, file.index, file.name, source)) {
            is ImportedMediaResult.Success -> core.selectImported(registered.media)
            is ImportedMediaResult.Failure -> {
                if (registered.error.requestKey == "import-capacity") throw ImportCapacityException()
                null
            }
        }
    }
    override suspend fun remove(id: String) = core.removeImported(id)
    override suspend fun reopen(entry: ImportEntry) = core.selectImported(requireNotNull(entry.media))
    override suspend fun awaitPlaybackStop() = PlaybackRuntime.controller(context, core).awaitStopped()
}

/**
 * Preserve folder context for matching basenames, but never interpret it as a filesystem path.
 * A Blu-ray folder lists only its main clip (not its menus and extras); the file the session selected
 * is always listed, as it is the default choice.
 */
internal fun importFiles(files: List<TorrentFile>, selectedIndex: Int? = null): List<ImportFile> {
    val listed = listableVideoFiles(files).toSet()
    return files.filter { it in listed || (it.index == selectedIndex && isSupportedVideoFile(it)) }.map { file ->
        val safe = SafeDiagnostics.displayText(file.path.replace('\\', '/'))
            .split('/').filter { it.isNotBlank() && it != "." && it != ".." }.joinToString("/")
            .filterNot { it.isISOControl() }.takeLast(512).ifBlank { "Video ${file.index + 1}" }
        ImportFile(file.index, safe, file.size)
    }
}
