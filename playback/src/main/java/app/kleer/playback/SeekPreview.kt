package app.kleer.playback

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient

object SeekPreviewSupport { const val available = true }

/** A separate decoder. Only the seek UI owns this source and its small read cache. */
class SeekPreviewSource internal constructor(
    private val context: Context, private val local: Uri?,
    client: OkHttpClient? = null, url: String? = null,
) {
    private val data = if (client != null && url != null) PreviewRanges(client, url) else null
    private val decoder = Mutex()
    private var failures = 0
    val remote get() = data != null

    suspend fun frame(positionMs: Long): Bitmap? = decoder.withLock {
        if (failures >= 2) return null
        val job = currentCoroutineContext().job
        val bitmap = withContext(Dispatchers.IO) {
            ensureActive()
            data?.begin(job)
            try {
                val reader = MediaMetadataRetriever()
                try {
                    if (local != null) reader.setDataSource(context, local)
                    else {
                        val ranges = requireNotNull(data)
                        reader.setDataSource(object : MediaDataSource() {
                            override fun getSize() = ranges.getSize()
                            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int) =
                                ranges.readAt(position, buffer, offset, size)
                            override fun close() = Unit
                        })
                    }
                    ensureActive()
                    reader.getScaledFrameAtTime(positionMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 256, 144)
                } finally { reader.release() }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        }
        failures = if (bitmap == null) failures + 1 else 0
        bitmap
    }
}
