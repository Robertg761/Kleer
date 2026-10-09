package app.kleer.playback.torrent

/**
 * Accounts the union of every whole piece granted since the last native pause/flush fence.
 * Removing a reader/deadline never refunds credit: old peer or disk writes may still arrive.
 * Callers serialize all pause/resume operations and acknowledge exactly one pending fence.
 */
internal class TorrentWriteBudget(private val layout: TorrentLayout, private val limitBytes: Long = TorrentSession.MAX_WINDOW_BYTES) {
    private val reserved = mutableSetOf<Int>()
    private var bytes = 0L
    private var draining = false

    fun reserve(pieces: Set<Int>): Boolean {
        if (draining) return false
        val added = pieces - reserved
        var additional = 0L
        for (piece in added) {
            val start = piece.toLong() * layout.pieceLength
            require(piece >= 0 && start < layout.totalSize)
            additional += minOf(layout.pieceLength.toLong(), layout.totalSize - start)
        }
        if (additional > limitBytes - bytes || reserved.size + added.size > MAX_RESERVATIONS) return false
        reserved.addAll(added)
        bytes += additional
        return true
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

    private companion object { const val MAX_RESERVATIONS = 4096 }
}
