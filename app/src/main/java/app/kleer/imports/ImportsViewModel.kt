package app.kleer.imports

import android.content.Context
import androidx.lifecycle.ViewModel
import app.kleer.core.*
import app.kleer.playback.torrent.*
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
                val selected = session.awaitReady()
                val files = selected.layout.files.filter { it.size > 0 }.map { ImportFile(it.index,
                    SafeDiagnostics.displayText(it.path.substringAfterLast('/').substringAfterLast('\\')).take(512).ifBlank { "Video ${it.index + 1}" }, it.size) }
                return ImportResolution(selected.canonicalInfoHash, files, selected.file.index)
            }
            override fun cancel() = session.cancel()
            override suspend fun close() = session.close()
        }
    }
    override suspend fun entries() = core.importedMedia().map { ImportEntry(it.id, it.name, it) }
    override suspend fun register(source: ImportedSource, result: ImportResolution, file: ImportFile): SelectedStream? {
        require(result.files.any { it === file })
        return when (val registered = core.registerImportedTorrent(result.hash, file.index, file.name, source)) {
            is ImportedMediaResult.Success -> core.selectImported(registered.media)
            is ImportedMediaResult.Failure -> null
        }
    }
    override suspend fun reopen(entry: ImportEntry) = core.selectImported(requireNotNull(entry.media))
    override suspend fun awaitPlaybackStop() = PlaybackRuntime.controller(context, core).awaitStopped()
}
