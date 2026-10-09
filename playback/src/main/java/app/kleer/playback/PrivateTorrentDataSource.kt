package app.kleer.playback

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/** A private media item and its HTTP subtitles share a factory without sharing transport ownership. */
@UnstableApi
internal class PrivateTorrentDataSource private constructor(
    private val privateUri: Uri,
    private val torrent: DataSource.Factory,
    private val http: DataSource.Factory,
) : DataSource {
    private val listeners = mutableListOf<TransferListener>()
    @Volatile private var active: DataSource? = null
    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
        active?.addTransferListener(transferListener)
    }
    override fun open(dataSpec: DataSpec): Long {
        close()
        val next = when (torrentRoute(dataSpec.uri.toString(), privateUri.toString())) {
            TorrentRoute.TORRENT -> torrent.createDataSource()
            TorrentRoute.HTTP -> http.createDataSource()
        }
        listeners.forEach(next::addTransferListener)
        active = next
        return try { next.open(dataSpec) } catch (error: Throwable) { close(); throw error }
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        checkNotNull(active) { "Playback resource is not open" }.read(buffer, offset, length)
    override fun getUri(): Uri? = active?.uri
    override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders.orEmpty()
    override fun close() { val previous = active; active = null; previous?.close() }
    class Factory(private val privateUri: Uri, private val torrent: DataSource.Factory, private val http: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = PrivateTorrentDataSource(privateUri, torrent, http)
    }
}
