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

    /**
     * Read-ahead takes only spare credit: [pieces] in order while everything reserved stays within a quarter
     * of the budget, stopping at the first that does not fit (the pieces nearest the reader matter most).
     * Returns those reserved; a refusal changes nothing and never starts a fence. Read-ahead a seek leaves behind
     * keeps its credit until it verifies (LibtorrentBackend lets it finish) or a fence, so windows always keep three
     * quarters (two 8 MiB windows of pieces up to 16 MiB) and background reads their half. Abandoned windows are
     * ignored, so their unverified pieces' credit waits for a fence (a pause, or a window that no longer fits): it
     * leaves read-ahead less room, with 8-16 MiB pieces none after one seek while buffering, and read-ahead waits
     * for that fence instead of bringing it forward.
     */
    fun reserveReadAhead(pieces: List<Int>): List<Int> {
        val granted = ArrayList<Int>()
        for (piece in pieces) {
            if (!reserve(setOf(piece), limitBytes / 4, MAX_RESERVATIONS / 4)) break
            granted += piece
        }
        return granted
    }
    fun hasReadAheadRoom(): Boolean = !draining && bytes < limitBytes / 4 && reserved.size < MAX_RESERVATIONS / 4
    /** Whether writes to [piece] are counted now (granted since the last fence and not verified). */
    fun isReserved(piece: Int): Boolean = piece in reserved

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
     * further writes can reach them. Unfinished pieces keep their credit until they verify or a pause
     * fence. Without this, every 64 MiB of playback forced a fence that disconnects all peers. Returns
     * the number of pieces released; a released piece is forgotten, so it is refunded once.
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
