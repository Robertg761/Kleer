package app.kleer.playback.torrent

import java.util.ArrayDeque

/**
 * LibtorrentBackend's native read queue. Not thread-safe: always used under the backend monitor.
 * At most one flight exists, so libtorrent holds one piece-sized read buffer at a time. A cancelled
 * flight stays as a tombstone until its alert arrives, so an old alert cannot fill a newer read.
 * ReadPieceAlert names only a piece index, which is why tickets are attributed here.
 * Background tickets (subtitle files, the video hash) are read only when no playback read is ready,
 * and never count as waiting: a slow background read is not a playback stall.
 */
internal class ReadDispatcher(
    private val nowMs: () -> Long,
    private val reissueAfterMs: Long = 15_000,
    private val maxReissues: Int = 2,
) {
    class Request(val ticket: Long, val background: Boolean, val destination: ByteArray?)
    private class Flight(val index: Int, issued: Request, var issuedAt: Long) {
        val background = issued.background
        // A tombstone keeps its slot and deadline, never its destination buffer.
        var request: Request? = issued
        var reissues = 0
    }
    // Insertion order is request order; an index leaves the map as soon as its last ticket does.
    private val queued = LinkedHashMap<Int, ArrayDeque<Request>>()
    private var flight: Flight? = null

    /** Playback is waiting on native work, for stall detection. */
    val waiting: Boolean get() = flight?.background == false || queued.values.any { tickets -> tickets.any { !it.background } }

    fun enqueue(ticket: Long, index: Int, background: Boolean = false, destination: ByteArray? = null) {
        queued.getOrPut(index) { ArrayDeque() }.addLast(Request(ticket, background, destination))
    }

    fun cancel(ticket: Long) {
        val iterator = queued.values.iterator()
        while (iterator.hasNext()) {
            val tickets = iterator.next()
            tickets.removeIf { it.ticket == ticket }
            if (tickets.isEmpty()) iterator.remove()
        }
        flight?.takeIf { it.request?.ticket == ticket }?.request = null
    }

    fun isQueued(index: Int): Boolean = index in queued

    /** A playback read waits for a piece [have] does not confirm yet: the swarm is behind the reader. */
    fun starved(have: (Int) -> Boolean): Boolean =
        queued.entries.any { (index, tickets) -> tickets.any { !it.background } && !have(index) }

    /**
     * The piece to read now, or null. Only when no flight exists: the oldest queued index whose piece
     * [have] confirms. [have] guards the issue, since read_piece on a missing piece fails the torrent.
     */
    fun next(have: (Int) -> Boolean): Int? {
        if (flight != null) return null
        // Playback tickets first; background tickets only when no playback read can be issued.
        for (playback in booleanArrayOf(true, false)) {
            val iterator = queued.entries.iterator()
            while (iterator.hasNext()) {
                val (index, tickets) = iterator.next()
                val ticket = if (playback) tickets.firstOrNull { !it.background } ?: continue else tickets.first()
                if (!have(index)) continue
                tickets.remove(ticket)
                if (tickets.isEmpty()) iterator.remove()
                flight = Flight(index, ticket, nowMs())
                return index
            }
        }
        return null
    }

    /** Only a matching, live request can supply the destination for this native alert. */
    fun complete(index: Int): Request? {
        val current = flight?.takeIf { it.index == index } ?: return null
        flight = null
        return current.request
    }

    /**
     * A flight whose alert is overdue (a full alert queue drops alerts) would hold the single read
     * slot forever, so its read is issued again. A duplicate alert then finds no flight, or a newer
     * flight for the same index that wants the same verified bytes. A tombstone is reissued only
     * while it blocks queued reads; nobody waits on it otherwise.
     */
    fun overdue(have: (Int) -> Boolean): Int? {
        val current = flight ?: return null
        val now = nowMs()
        if (current.reissues >= maxReissues || now - current.issuedAt < reissueAfterMs) return null
        if (current.request == null && queued.isEmpty()) return null
        if (!have(current.index)) return null
        current.issuedAt = now
        current.reissues++
        return current.index
    }

    fun clear() { queued.clear(); flight = null }
}
