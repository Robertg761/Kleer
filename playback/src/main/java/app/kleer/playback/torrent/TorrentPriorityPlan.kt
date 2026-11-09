package app.kleer.playback.torrent

/**
 * What LibtorrentBackend grants. [urgent] maps reader-window pieces to their deadline in ms (TOP_PRIORITY);
 * [low] are background pieces (Priority.LOW, no deadline). [drain] means the readers' windows did not fit
 * the write budget and a pause fence must refund it first; background pieces never cause one.
 */
internal class PriorityPlan(val urgent: Map<Int, Int>, val low: Set<Int>, val drain: Boolean)

/**
 * With no background pieces this is exactly the reader-window plan: every window piece is urgent with a
 * deadline of 250 ms per piece of distance from its window's start, and a refused reservation drains.
 * Background pieces follow only within the background share of the budget, lowest index first (each read
 * consumes its span in order); the rest wait for verified pieces to refund credit. A piece both a window
 * and a background read want is urgent only.
 */
internal fun planPriorities(ranges: Collection<IntRange>, background: Set<Int>, budget: TorrentWriteBudget?): PriorityPlan {
    val urgent = HashMap<Int, Int>()
    for (range in ranges) for (piece in range) {
        val deadline = minOf((piece - range.first).toLong() * 250, Int.MAX_VALUE.toLong()).toInt()
        urgent[piece] = urgent[piece]?.let { minOf(it, deadline) } ?: deadline
    }
    // Reserve before sending any grant. Reservations survive arbitrary seek/deadline churn.
    if (budget == null || !budget.reserve(urgent.keys)) return PriorityPlan(urgent, emptySet(), drain = true)
    val low = LinkedHashSet<Int>()
    // Already reserved or verified pieces cost nothing, so earlier grants are always kept.
    for (piece in (background - urgent.keys).sorted()) if (budget.reserveBackground(setOf(piece))) low += piece
    return PriorityPlan(urgent, low, drain = false)
}
