// Desktop override of app/src/main/java/app/kleer/imports/TorrentDocument.kt: file:// documents.
package app.kleer.imports

import android.content.ContentResolver
import android.net.Uri
import app.kleer.core.ImportedSource
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun readTorrentBytes(input: InputStream, limit: Int = ImportedSource.MAX_BYTES): ByteArray {
    require(limit in 1..ImportedSource.MAX_BYTES)
    val output = java.io.ByteArrayOutputStream(minOf(limit, 8192))
    val buffer = ByteArray(minOf(limit + 1, 8192))
    while (true) {
        val remaining = limit + 1 - output.size()
        val read = input.read(buffer, 0, minOf(buffer.size, remaining))
        if (read < 0) break
        if (read == 0) {
            val byte = input.read()
            if (byte < 0) break
            output.write(byte)
        } else output.write(buffer, 0, read)
        require(output.size() <= limit) { "Torrent file is too large" }
    }
    require(output.size() > 0) { "Torrent file is empty" }
    return output.toByteArray()
}

object TorrentDocument {
    /** Desktop: the file chooser returns file:// links. */
    suspend fun read(resolver: ContentResolver, value: String): ImportedSource = withContext(Dispatchers.IO) {
        val uri = Uri.parse(value)
        require(uri.scheme == "file") { "Choose a torrent file" }
        val bytes = requireNotNull(resolver.openInputStream(uri)).use { readTorrentBytes(it) }
        ImportedSource.torrent(bytes)
    }
}
