package app.kleer.playback

import java.io.IOException
import kotlinx.coroutines.Job
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class PreviewRangesTest {
    private var requests = 0
    private fun source(status: Int = 206, range: String = "bytes 0-3/4"): PreviewRanges {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            assertEquals("bytes=0-131071", chain.request().header("Range"))
            assertNotNull(chain.request().tag(BackgroundRead::class.java))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(status).message("test").header("Content-Range", range)
                .body(byteArrayOf(1, 2, 3, 4).toResponseBody()).build()
        }.build()
        return PreviewRanges(client, "https://video.example/movie").also { it.begin(Job()) }
    }

    @Test fun overlappingReadsReuseOneRangeAndRespectEof() {
        val source = source()
        val data = ByteArray(4)
        assertEquals(4L, source.getSize())
        assertEquals(2, source.readAt(2, data, 1, 3))
        assertArrayEquals(byteArrayOf(0, 3, 4, 0), data)
        assertEquals(-1, source.readAt(4, data, 0, 1))
        assertEquals(1, requests)
    }

    @Test fun wholeFilesAndMismatchedRangesAreRejected() {
        assertThrows(IOException::class.java) { source(200).getSize() }
        assertThrows(IOException::class.java) { source(range = "bytes 1-3/4").getSize() }
    }

    @Test fun cancelledReadsDoNotUseTheNetwork() {
        val source = source()
        source.begin(Job().apply { cancel() })
        assertThrows(IOException::class.java) { source.getSize() }
        assertEquals(0, requests)
    }
}
