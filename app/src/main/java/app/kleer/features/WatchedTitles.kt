package app.kleer.features

import app.kleer.core.LibraryEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Whether a series has a released episode the viewer has not watched, from a feature that knows episode lists
 * ("upcoming episodes" sets [query] once the lanes are joined). Until one does, every answer is null: unknown.
 * Set from the main thread; [query] is asked on a background thread with memory only, so it must not block.
 */
internal object SeriesNews {
    @Volatile var query: (seriesId: String) -> Boolean? = { null }
        set(value) { field = value; changed() }
    private val version = MutableStateFlow(0)
    /** Bumps whenever an answer may have changed, so browse lists are worked out again. */
    val changes: StateFlow<Int> get() = version
    fun changed() { version.value++ }
    fun hasUnwatchedRelease(seriesId: String): Boolean? = query(seriesId)
    fun resetForTests() { query = { null } }
}

/**
 * When a title counts as watched, from what the core's library already says about it.
 *
 * - [isFinished], the Library's own meaning (its Watched tick, the "Unwatched" chip, "Surprise me"): a Watched mark and
 *   nothing to resume. The core sets a series' Watched mark as soon as one episode passes its threshold, so this reads
 *   "seen" for a series rather than "done".
 * - [hiddenFromBrowse], what "Hide watched titles" leaves out of Home and catalogs, which is a stronger effect: a film
 *   with [isFinished]; a series only when it also has no unwatched released episode by [SeriesNews]. Unknown counts as
 *   not finished, so a series stays on Home until something can tell.
 *
 * Titles that only sit in the watch history (removed from the Library) count too: a film seen once is still seen.
 */
internal object WatchedTitles {
    fun isFinished(entry: LibraryEntry): Boolean = entry.watched && !entry.canResume

    fun hiddenFromBrowse(entry: LibraryEntry): Boolean = isFinished(entry) &&
        (entry.type != "series" || SeriesNews.hasUnwatchedRelease(entry.id) == false)

    /** The ids of every title [hiddenFromBrowse] in [library]: the set browse lists are checked against. */
    fun finishedIds(library: List<LibraryEntry>): Set<String> {
        var ids: HashSet<String>? = null
        for (entry in library) if (hiddenFromBrowse(entry)) (ids ?: HashSet<String>().also { ids = it }) += entry.id
        return ids ?: emptySet()
    }
}
