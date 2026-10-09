package app.kleer.playback.torrent

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import java.io.InterruptedIOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/** Blocking Media3 adapter; all downloaded bytes pass through verified PieceReader slices. */
@UnstableApi
class TorrentDataSource private constructor(
    private val layout: TorrentLayout,
    private val file: TorrentFile,
    private val source: VerifiedPieceSource,
    private val cache: VerifiedPieceCache,
) : BaseDataSource(true) {
    private val monitor = Any()
    private var reader: PieceReader? = null
    private var openedUri: Uri? = null

    override fun open(dataSpec: DataSpec): Long = synchronized(monitor) {
        close()
        transferInitializing(dataSpec)
        val next = PieceReader(layout, file, source, cache)
        val available = try {
            next.seek(dataSpec.position, dataSpec.length)
        } catch (error: Throwable) {
            next.close()
            if (error is TorrentReadException && error.failure == TorrentReadFailure.INVALID_RANGE && dataSpec.position > file.size) {
                throw DataSourceException(error, PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            }
            throw error
        }
        reader = next
        openedUri = dataSpec.uri
        transferStarted(dataSpec)
        if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else dataSpec.length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val current = synchronized(monitor) {
            reader ?: throw TorrentReadException(TorrentReadFailure.CLOSED, "Torrent data source is not open")
        }
        val count = try {
            runBlocking { current.read(buffer, offset, length) }
        } catch (error: CancellationException) {
            throw InterruptedIOException("Torrent read was cancelled").apply { initCause(error) }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Torrent read thread was interrupted").apply { initCause(error) }
        }
        synchronized(monitor) {
            if (reader === current && count > 0) bytesTransferred(count)
        }
        return count
    }

    override fun getUri(): Uri? = synchronized(monitor) { openedUri }

    override fun close() = synchronized(monitor) {
        val current = reader
        reader = null
        openedUri = null
        if (current != null) {
            try { current.close() } finally { transferEnded() }
        }
    }

    /** Each factory is permanently bound to one session and selected file. Never reuse after replacement. */
    class Factory(layout: TorrentLayout, private val file: TorrentFile, private val source: VerifiedPieceSource) : DataSource.Factory {
        private val layout = layout.copy(files = layout.files.toList())
        private val cache = VerifiedPieceCache()
        init {
            this.layout.validate()
            if (file !in this.layout.files) throw TorrentReadException(TorrentReadFailure.INVALID_FILE, "Selected file is absent from the torrent layout")
        }
        override fun createDataSource(): TorrentDataSource = TorrentDataSource(layout, file, source, cache)
    }
}
