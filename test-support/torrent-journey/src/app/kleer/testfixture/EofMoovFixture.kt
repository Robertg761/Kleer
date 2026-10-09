package app.kleer.testfixture

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Changes only MP4 container layout; encoded sample bytes remain the original CC0 fixture. */
object EofMoovFixture {
    private const val ORIGINAL_SHA = "1fa22e342e472f7fe712bcb4a5486685b77c473ce7a9f36ecce138644700c6f4"
    data class Box(val start: Int, val size: Int, val type: String, val header: Int)
    fun boxes(bytes: ByteArray, start: Int = 0, end: Int = bytes.size): List<Box> {
        val result = mutableListOf<Box>()
        var at = start
        while (at < end) {
            require(end - at >= 8)
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            val shortSize = buffer.getInt(at).toLong() and 0xffffffffL
            val header = if (shortSize == 1L) 16 else 8
            require(end - at >= header)
            val size = when (shortSize) { 0L -> (end - at).toLong(); 1L -> buffer.getLong(at + 8); else -> shortSize }
            require(size >= header && size <= end - at)
            result += Box(at, size.toInt(), bytes.copyOfRange(at + 4, at + 8).toString(Charsets.US_ASCII), header)
            at += size.toInt()
        }
        require(at == end)
        return result
    }
    fun derive(original: ByteArray): ByteArray {
        require(MessageDigest.getInstance("SHA-256").digest(original).joinToString("") { "%02x".format(it) } == ORIGINAL_SHA)
        val top = boxes(original)
        val moov = top.single { it.type == "moov" }
        val mdat = top.single { it.type == "mdat" }
        require(moov.start < mdat.start)
        val moved = original.copyOfRange(moov.start, moov.start + moov.size)
        var patched = 0
        fun rewrite(start: Int, end: Int) {
            for (box in boxes(moved, start, end)) {
                val payload = box.start + box.header
                if (box.type in setOf("moov", "trak", "mdia", "minf", "stbl")) rewrite(payload, box.start + box.size)
                if (box.type == "stco" || box.type == "co64") {
                    val buffer = ByteBuffer.wrap(moved).order(ByteOrder.BIG_ENDIAN)
                    require(box.size >= box.header + 8)
                    val count = buffer.getInt(payload + 4)
                    val width = if (box.type == "stco") 4 else 8
                    require(count >= 0 && count.toLong() * width + 8 == box.size.toLong() - box.header)
                    repeat(count) { i ->
                        val at = payload + 8 + i * width
                        val old = if (width == 4) buffer.getInt(at).toLong() and 0xffffffffL else buffer.getLong(at)
                        require(old >= mdat.start + mdat.header && old < mdat.start + mdat.size)
                        if (width == 4) buffer.putInt(at, (old - moov.size).toInt()) else buffer.putLong(at, old - moov.size)
                        patched++
                    }
                }
            }
        }
        rewrite(0, moved.size)
        require(patched > 0)
        val free = ByteArray(12 * 1024 * 1024)
        ByteBuffer.wrap(free).putInt(free.size).put("free".toByteArray(Charsets.US_ASCII))
        val output = original.copyOfRange(0, moov.start) + original.copyOfRange(moov.start + moov.size, original.size) + free + moved
        val final = boxes(output)
        require(final.last().type == "moov" && final.last().start > 12 * 1024 * 1024)
        val finalMdat = final.single { it.type == "mdat" }
        require(original.copyOfRange(mdat.start + mdat.header, mdat.start + mdat.size).contentEquals(
            output.copyOfRange(finalMdat.start + finalMdat.header, finalMdat.start + finalMdat.size)))
        return output
    }
}
