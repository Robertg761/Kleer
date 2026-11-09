package app.kleer.playback.torrent

/**
 * Coalesces network-change reopens: the first request is due at once, and any burst within
 * [minIntervalMs] of the last run leaves exactly one trailing run. [request] never blocks on native
 * work, so the main thread may call it; the torrent poll asks [due] and does the reopen itself.
 */
internal class ReopenThrottle(private val nowMs: () -> Long, private val minIntervalMs: Long = 10_000) {
    private var pending = false
    private var lastRunMs: Long? = null

    @Synchronized fun request() { pending = true }

    /** True once per pending request, when the interval since the last run has elapsed; records this run. */
    @Synchronized fun due(): Boolean {
        val now = nowMs()
        if (!pending || lastRunMs?.let { now - it < minIntervalMs } == true) return false
        pending = false
        lastRunMs = now
        return true
    }
}
