package app.kleer.core

import java.util.Base64
import java.util.zip.Inflater

/**
 * Reads the library item's per-episode watched field, which the core stores as
 * `{anchor video id}:{anchor length}:{base64 zlib bit field}` and resolves against the title's videos
 * sorted by season, episode and release date. The anchor is the last watched video, so the bits stay
 * aligned when an addon later adds or drops episodes ahead of it.
 */
internal object WatchedVideos {
    private const val MAX_BYTES = 64 * 1024

    fun ids(field: String?, videos: List<VideoInfo>): Set<String> {
        if (field.isNullOrEmpty() || videos.isEmpty()) return emptySet()
        val parts = field.split(':')
        if (parts.size < 3) return emptySet()
        val anchorLength = parts[parts.size - 2].toIntOrNull() ?: return emptySet()
        val anchorVideo = parts.dropLast(2).joinToString(":")
        val bits = inflate(parts.last()) ?: return emptySet()
        val ordered = videos.sortedWith(compareBy<VideoInfo>({ it.season?.toLong() ?: Long.MIN_VALUE },
            { it.episode?.toLong() ?: Long.MIN_VALUE }, { releasedMillis(it.released) })).map { it.id }
        val anchorIndex = ordered.indexOf(anchorVideo)
        if (anchorIndex < 0) return emptySet()
        val offset = anchorLength - anchorIndex - 1
        return ordered.filterIndexedTo(LinkedHashSet()) { index, _ -> bit(bits, index + offset) }
    }

    /** How many videos the field marks watched, without the title's video list (0 for none or unreadable). */
    fun count(field: String?): Int {
        if (field.isNullOrEmpty()) return 0
        val parts = field.split(':')
        if (parts.size < 3) return 0
        val bits = inflate(parts.last()) ?: return 0
        return bits.sumOf { Integer.bitCount(it.toInt() and 0xff) }
    }

    private fun bit(bits: ByteArray, index: Int): Boolean =
        index >= 0 && index / 8 < bits.size && (bits[index / 8].toInt() shr (index % 8)) and 1 != 0

    private fun releasedMillis(value: String?): Long = if (value.isNullOrEmpty()) Long.MIN_VALUE else
        try { java.time.OffsetDateTime.parse(value).toInstant().toEpochMilli() } catch (_: java.time.DateTimeException) { Long.MIN_VALUE }

    /** How many fields were inflated in this process (tests: projecting the library must not inflate any). */
    @Volatile internal var inflations = 0L

    private fun inflate(encoded: String): ByteArray? = try {
        inflations++
        val inflater = Inflater()
        try {
            inflater.setInput(Base64.getDecoder().decode(encoded))
            val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(1024)
            while (!inflater.finished() && out.size() <= MAX_BYTES) {
                val read = inflater.inflate(buffer)
                if (read == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                out.write(buffer, 0, read)
            }
            out.toByteArray().takeIf { inflater.finished() && it.size <= MAX_BYTES }
        } finally { inflater.end() }
    } catch (_: IllegalArgumentException) { null } catch (_: java.util.zip.DataFormatException) { null }
}

/**
 * How many videos a library item's raw Watched-marks field ([LibraryEntry.watchedField]) marks watched: 0 for none or
 * unreadable. It decodes and inflates the field: call it off the main thread, and only where the count is shown.
 */
fun watchedVideoCount(field: String?): Int = WatchedVideos.count(field)
