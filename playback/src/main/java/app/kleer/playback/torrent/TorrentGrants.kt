package app.kleer.playback.torrent

/**
 * LibtorrentBackend's grant bookkeeping: why each piece holds its native priority. Pure (the handle sits behind
 * [Native]) and not thread-safe: the backend's monitor. The four sets are disjoint, and every piece in them was
 * reserved in the write budget, or verified, when it was granted. Nothing here refunds credit: verification
 * ([refund]) or a fence ([drain], then TorrentWriteBudget.acknowledgeDrain) does.
 *
 * - [urgent]: reader windows, TOP_PRIORITY with a deadline.
 * - [background]: pieces background reads want (subtitle files, the video hash), Priority.LOW.
 * - [spare]: Priority.LOW from spare capacity: read-ahead, and reserved pieces nothing wants any more (a cancelled
 *   or timed-out background read, read-ahead a seek or a smaller range left behind). They finish, so verification
 *   refunds their credit; ignored, they would never verify and would hold it until a fence, which linear playback
 *   never needs, keeping read-ahead off and later background reads deferred.
 * - [revoked]: spare pieces ignored while playback starves, still tracked, and granted again once windows verify.
 *
 * Window pieces no read wants lose their grant at once: abandoned by a seek, their credit waits for a fence.
 * Ignored before untracked, tracked before raised: a native call that throws leaves a grant tracked (a fence
 * ignores it), never an untracked grant that could still write after the fence refunded its credit.
 */
internal class TorrentGrants(private val native: Native) {
    /** The handle's piece priorities. Any call may throw. */
    interface Native {
        fun urgent(piece: Int, deadlineMs: Int)
        fun low(piece: Int)
        fun ignore(piece: Int)
    }

    var urgent = emptySet<Int>(); private set
    var background = emptySet<Int>(); private set
    var spare = emptySet<Int>(); private set
    var revoked = emptySet<Int>(); private set
    val all: Set<Int> get() = urgent + background + spare + revoked

    /** Background pieces still waiting for credit (planPriorities grants within the background share only). */
    fun deferred(backgroundWanted: Set<Int>) = (backgroundWanted - urgent - background).isNotEmpty()

    /**
     * Before every plan. Window pieces no window or background read wants lose their grant; one a background read
     * still wants keeps LOW without its deadline. Background pieces no read wants finish as spare.
     */
    fun release(windows: Collection<IntRange>, backgroundWanted: Set<Int>) {
        val wanted = windows.flatMapTo(HashSet()) { it.toList() }
        val left = urgent - wanted
        val dropped = left - backgroundWanted
        dropped.forEach(native::ignore) // Before they are untracked: a refused call is repeated with the next plan.
        val toBackground = left - dropped
        // A piece a window now wants stays until grant() makes it urgent.
        val unwanted = background - backgroundWanted - wanted
        urgent = urgent - left
        background = background - unwanted + toBackground
        spare = spare + unwanted
        toBackground.forEach(native::low)
    }

    /** After [release], a plan that does not drain: its pieces are reserved, so grants only follow it. */
    fun grant(plan: PriorityPlan, refreshUrgent: Boolean) {
        val stale = background - plan.low - plan.urgent.keys // Refused by the budget: not reserved, not counted verified.
        stale.forEach(native::ignore)
        val low = background + spare // Already LOW natively; revoked pieces are not.
        val sent = urgent
        // A window or background read claims spare and revoked pieces: they were reserved when first granted.
        urgent = plan.urgent.keys.toSet()
        background = plan.low.toSet()
        spare = spare - urgent - background
        revoked = revoked - urgent - background
        for ((piece, deadline) in plan.urgent) if (refreshUrgent || piece !in sent) native.urgent(piece, deadline)
        for (piece in background) if (piece !in low) native.low(piece)
    }

    /**
     * On the tick, right after a successful storage check: verified pieces return their credit, once (the budget
     * forgets a refunded piece), and leave spare and revoked, which hold pieces only until this point.
     */
    fun refund(budget: TorrentWriteBudget, verified: (Int) -> Boolean): Int {
        val released = budget.releaseVerified(verified)
        spare = spare.filterNotTo(HashSet(), verified)
        revoked = revoked.filterNotTo(HashSet(), verified)
        return released
    }

    /**
     * On the tick, after [refund]. While a playback read waits for a missing piece ([starved]) the swarm is behind
     * the reader: spare pieces lose their grant (keeping their credit and downloaded blocks) so every peer and the
     * downlink serve the windows. Once every window piece is verified they are granted again at no cost, then
     * read-ahead grows from spare capacity only (planReadAhead).
     */
    fun pollReadAhead(range: IntRange?, windows: Collection<IntRange>, backgroundDeferred: Boolean,
                      budget: TorrentWriteBudget, verified: (Int) -> Boolean, starved: Boolean) {
        if (starved) {
            spare.forEach(native::ignore) // Still tracked if one throws: the next starved tick repeats it.
            revoked = revoked + spare
            spare = emptySet()
            return
        }
        if (windows.any { window -> window.any { !verified(it) } }) return
        revoked.forEach(native::low)
        spare = spare + revoked
        revoked = emptySet()
        val granted = planReadAhead(range, windows, all, backgroundDeferred, budget, verified)
        spare = spare + granted // Reserved by planReadAhead and tracked before any priority is raised.
        granted.forEach(native::low)
    }

    /** A fence: every grant is ignored and forgotten, because acknowledging the fence refunds all credit. */
    fun drain() {
        all.forEach(native::ignore)
        urgent = emptySet(); background = emptySet(); spare = emptySet(); revoked = emptySet()
    }
}
