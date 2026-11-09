package app.kleer.playback.torrent

/**
 * Where to download ahead of the loader's 8 MiB lookahead window, so a swarm faster than the bitrate banks its
 * spare capacity on disk against later slow spells (a peer leaving, choke rotation). Media3's own buffer is only
 * about 13 s of an 80 Mbit/s remux. The engine provides the average bitrate; without it there is no read-ahead.
 *
 * Only the newest reader counts (PieceReader ids increase), and only once it has advanced linearly: header,
 * index (Cues, moov, idx1) and fresh seek reads never trigger read-ahead. The extent is two minutes of media,
 * at most 256 MiB and 1024 pieces, and at most half the free space above the storage floor, so it shrinks to
 * nothing as storage runs low instead of bringing the low-space stop forward. Which of these pieces are granted,
 * and when, is planReadAhead's: spare capacity and the write budget's read-ahead share only.
 */
internal object ReadAheadPolicy {
    private const val EXTENT_SECONDS = 120L
    private const val MAX_EXTENT_BYTES = 256L * 1024 * 1024
    private const val MAX_EXTENT_PIECES = 1024L
    private const val MIN_ADVANCE_BYTES = 4L * 1024 * 1024
    private const val MIN_RATE = 32L * 1024
    private const val MAX_RATE = 64L * 1024 * 1024

    /** [origins] maps each reader to its first piece; [spareBytes] is the free space above the storage floor. */
    fun plan(ranges: Map<Long, IntRange>, origins: Map<Long, Int>, lastAllowedPiece: Int, pieceLength: Int,
             bytesPerSecond: Long, spareBytes: Long): IntRange? {
        if (bytesPerSecond <= 0 || pieceLength <= 0 || spareBytes <= 0) return null
        val primary = ranges.keys.maxOrNull() ?: return null
        val window = ranges.getValue(primary)
        val origin = origins[primary] ?: return null
        if (window.isEmpty() || window.last >= lastAllowedPiece) return null
        if ((window.first.toLong() - origin) * pieceLength < maxOf(2L * pieceLength, MIN_ADVANCE_BYTES)) return null
        val bytes = minOf(bytesPerSecond.coerceIn(MIN_RATE, MAX_RATE) * EXTENT_SECONDS, MAX_EXTENT_BYTES, spareBytes / 2)
        val pieces = minOf(bytes / pieceLength, MAX_EXTENT_PIECES)
        if (pieces <= 0) return null
        return (window.last + 1)..minOf(lastAllowedPiece.toLong(), window.last + pieces).toInt()
    }

    /** The average bytes per second of a file of [fileBytes] lasting [durationMs]; 0 when either is unknown. */
    fun averageBytesPerSecond(fileBytes: Long, durationMs: Long): Long =
        if (fileBytes <= 0 || durationMs <= 0) 0 else (fileBytes.toDouble() * 1000 / durationMs).toLong() // Saturates.
}
