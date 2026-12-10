package app.kleer.playback

/**
 * Rewind when resuming: coming back to a video after a long pause starts it a few seconds earlier, so the viewer
 * catches the line they stopped on ([PlaybackPreferences.resumeRewindMs]). Only where playback starts moves; the saved
 * Watch progress does not (see [PlaybackState.rewoundFromMs]).
 */
object ResumeRewind {
    /** Lengths offered; 0 is Off. */
    val CHOICES = listOf(0L, 5_000L, 10_000L, 15_000L, 30_000L)
    const val DEFAULT_MS = 5_000L
    /** A pause at least this long, without a break, counts as having been away. */
    const val LONG_PAUSE_MS = 60_000L
    /** Stopped in a video's first seconds there is nothing to catch up on. */
    const val EARLIEST_MS = 10_000L

    /**
     * In the player: Play after a pause. Returns where to play from, or null to carry on where it is.
     * [pausedForMs]: how long it has been paused without a break (null when it was not). [lastJumpMs]: where the viewer
     * last sought to, a Skip intro jump landed, or this source started: rewinding behind it would undo their choice.
     */
    fun afterPause(positionMs: Long, rewindMs: Long, pausedForMs: Long?, lastJumpMs: Long?, live: Boolean): Long? = when {
        rewindMs <= 0 || live || pausedForMs == null || pausedForMs < LONG_PAUSE_MS -> null
        positionMs < EARLIEST_MS -> null
        lastJumpMs != null && positionMs - lastJumpMs < rewindMs -> null
        else -> (positionMs - rewindMs).coerceAtLeast(0)
    }

    /**
     * A new playback starting at the saved place [savedMs] (Resume, Continue watching). Returns where to start, or null
     * for the saved place itself. [recent] describes what played in this app shortly before, when anything did.
     */
    fun atStart(savedMs: Long, rewindMs: Long, recent: Recent?): Long? = when {
        rewindMs <= 0 || savedMs < EARLIEST_MS -> null
        // Another episode of what was on screen a moment ago: an episode change, not a return.
        recent != null && !recent.sameVideo && recent.sameTitle -> null
        // The same video a moment ago (another source, or straight back in): only if it had been paused a long while.
        recent != null && recent.sameVideo && (recent.pausedForMs ?: 0) < LONG_PAUSE_MS -> null
        else -> (savedMs - rewindMs).coerceAtLeast(0)
    }

    /** What was on screen less than [LONG_PAUSE_MS] before a new playback starts. */
    class Recent(val sameVideo: Boolean, val sameTitle: Boolean, val pausedForMs: Long?)
}

/** Feeds [ResumeRewind] from what the controller sees; one per controller. [clock]: a monotonic clock in ms. */
internal class ResumeRewinder(private val clock: () -> Long) {
    private var pausedSince: Long? = null
    private var lastJumpMs: Long? = null
    private var activeAt: Long? = null
    private var videoId: String? = null
    private var metaId: String? = null

    /** A video is in the player (playing, loading or paused): checked twice a second, and on every pause. */
    fun active(videoId: String, metaId: String?, paused: Boolean) {
        val now = clock()
        activeAt = now
        this.videoId = videoId
        this.metaId = metaId
        if (!paused) pausedSince = null else if (pausedSince == null) pausedSince = now
    }

    /** The viewer sought, or Skip intro jumped, landing at [positionMs]. */
    fun jumped(positionMs: Long) { lastJumpMs = positionMs }

    /** A source started at [positionMs]: a pause from before it is over. */
    fun started(positionMs: Long) { lastJumpMs = positionMs; pausedSince = null }

    /** Play pressed at [positionMs]. Spends the pause: one rewind per long pause. */
    fun afterPause(positionMs: Long, rewindMs: Long, live: Boolean): Long? {
        val pausedFor = pausedSince?.let { clock() - it }
        pausedSince = null
        return ResumeRewind.afterPause(positionMs, rewindMs, pausedFor, lastJumpMs, live)
    }

    fun atStart(videoId: String, metaId: String?, savedMs: Long, rewindMs: Long): Long? {
        val now = clock()
        val recent = activeAt?.takeIf { now - it < ResumeRewind.LONG_PAUSE_MS }?.let {
            ResumeRewind.Recent(sameVideo = videoId == this.videoId, sameTitle = metaId != null && metaId == this.metaId,
                pausedForMs = pausedSince?.let { since -> now - since })
        }
        return ResumeRewind.atStart(savedMs, rewindMs, recent)
    }
}
