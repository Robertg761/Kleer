package app.kleer.playback.torrent

/**
 * Accounts the union of every whole piece granted since the last native pause/flush fence.
 * Removing a reader/deadline never refunds credit: old peer or disk writes may still arrive.
 * Callers serialize all pause/resume operations and acknowledge exactly one pending fence.
 */
internal class TorrentWriteBudget(private val layout: TorrentLayout, private val limitBytes: Long = TorrentSession.MAX_WINDOW_BYTES) {
    private val reserved = mutableSetOf<Int>()
    // Hash-verified pieces are never written again; they are not charged when windows include them.
    private val verified = mutableSetOf<Int>()
    private var bytes = 0L
    private var draining = false

    fun reserve(pieces: Set<Int>): Boolean = reserve(pieces, limitBytes, MAX_RESERVATIONS)

    /**
     * Background reads (subtitle files, the video hash) may only fill the budget to half. Credit is
     * refunded only by verification or a fence, so background credit would otherwise bring a reader's
     * next fence (which disconnects every peer) forward; this way a window still had half the budget.
     */
    fun reserveBackground(pieces: Set<Int>): Boolean = reserve(pieces, limitBytes / 2, MAX_RESERVATIONS / 2)

    private fun reserve(pieces: Set<Int>, byteLimit: Long, countLimit: Int): Boolean {
        if (draining) return false
        val added = pieces - reserved - verified
        if (added.isEmpty()) return true
        var additional = 0L
        for (piece in added) {
            val start = piece.toLong() * layout.pieceLength
            require(piece >= 0 && start < layout.totalSize)
            additional += minOf(layout.pieceLength.toLong(), layout.totalSize - start)
        }
        if (additional > byteLimit - bytes || reserved.size + added.size > countLimit) return false
        reserved.addAll(added)
        bytes += additional
        return true
    }

    /**
     * Release the credit of reserved pieces that passed their hash check. Call only right after a
     * successful free-space check: their bytes are already on disk and counted by that check, and no
     * further writes can reach them. Unfinished pieces (including abandoned seeks) keep their credit
     * until a pause fence. Without this, every 64 MiB of playback forced a fence that disconnects all
     * peers. Returns the number of pieces released.
     */
    fun releaseVerified(isVerified: (Int) -> Boolean): Int {
        if (draining) return 0
        val done = reserved.filter(isVerified)
        for (piece in done) {
            val start = piece.toLong() * layout.pieceLength
            bytes -= minOf(layout.pieceLength.toLong(), layout.totalSize - start)
            reserved.remove(piece)
            if (verified.size < MAX_VERIFIED) verified.add(piece)
        }
        return done.size
    }

    fun beginDrain(): Boolean {
        if (draining) return false
        draining = true
        return true
    }

    /** A pause request, timeout, priority removal or piece hash alert is not this acknowledgment. */
    fun acknowledgeDrain(): Boolean {
        if (!draining) return false
        reserved.clear(); bytes = 0L; draining = false
        return true
    }

    private companion object { const val MAX_RESERVATIONS = 4096; const val MAX_VERIFIED = 1_048_576 }
}
