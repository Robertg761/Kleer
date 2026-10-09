package app.kleer.imports

import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class TorrentDocumentTest {
    @Test fun exactBoundIsOwnedAndReadsNoMoreThanLimitPlusOne() {
        val original = byteArrayOf(1, 2, 3, 4)
        val result = readTorrentBytes(ByteArrayInputStream(original), 4)
        assertArrayEquals(original, result); original.fill(0); assertArrayEquals(byteArrayOf(1, 2, 3, 4), result)
        var consumed = 0
        val stream = object : java.io.InputStream() {
            override fun read(): Int { consumed++; return 7 }
        }
        assertThrows(IllegalArgumentException::class.java) { readTorrentBytes(stream, 4) }
        assertEquals(5, consumed)
    }
    @Test fun emptyInputFailsWithoutTrustingAvailable() {
        assertThrows(IllegalArgumentException::class.java) { readTorrentBytes(ByteArrayInputStream(byteArrayOf()), 4) }
    }
}
