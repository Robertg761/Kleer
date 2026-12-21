package app.kleer.playback

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import okhttp3.OkHttpClient
import okhttp3.Request

/** Keep the player's redirect and credential policy. Never accept a whole-file response for a thumbnail. */
internal class PreviewRanges(client: OkHttpClient, private val url: String) {
    private val http = client.newBuilder().callTimeout(1400, TimeUnit.MILLISECONDS).build()
    private val blocks = LinkedHashMap<Long, ByteArray>(16, .75f, true)
    private var length = -1L
    private var remaining = 96
    private var requests = 0
    private var deadline = 0L
    private lateinit var job: Job

    @Synchronized fun begin(active: Job) {
        job = active
        requests = 0
        deadline = System.nanoTime() + 2_500_000_000L
    }

    private fun block(offset: Long): ByteArray {
        if (!job.isActive || System.nanoTime() > deadline) throw IOException()
        blocks[offset]?.let { return it }
        if (++requests > 16 || remaining-- <= 0) throw IOException()
        val end = offset + BLOCK - 1
        val request = Request.Builder().url(url).header("Range", "bytes=$offset-$end")
            .header("Accept-Encoding", "identity").tag(BackgroundRead::class.java, BackgroundRead).build()
        val call = http.newCall(request)
        return call.execute().use { response ->
            val range = parseContentRange(response.header("Content-Range"))
            val total = range?.total
            if (response.code != 206 || range == null || total == null || range.first != offset ||
                range.last != minOf(end, total - 1) || (length >= 0 && total != length)) {
                call.cancel()
                throw IOException()
            }
            length = total
            val bytes = response.body?.source()?.readByteArray(range.last - offset + 1) ?: throw IOException()
            if (blocks.size >= 16) blocks.remove(blocks.keys.first())
            blocks[offset] = bytes
            bytes
        }
    }
    @Synchronized fun getSize(): Long {
        if (length < 0) block(0)
        return length
    }
    @Synchronized fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        if (position < 0 || position >= getSize()) return -1
        val start = position / BLOCK * BLOCK
        val data = block(start)
        val index = (position - start).toInt()
        val count = minOf(size, data.size - index)
        data.copyInto(buffer, offset, index, index + count)
        return count
    }
    private companion object { const val BLOCK = 128 * 1024L }
}
