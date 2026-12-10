package app.kleer.features

import app.kleer.core.LibraryEntry

/**
 * When a title counts as finished, from what the core's library already says about it (no network, no episode lists).
 *
 * - A film is finished when it carries a Watched mark and is not being watched again (no Watch progress to resume).
 * - A series is finished when it carries a Watched mark and nothing waits to be continued. The core parks a series at
 *   the start of the episode after one that ends, so a series with an episode still to watch has something to resume
 *   and is not finished; "Mark watched" on a series ticks every released episode and leaves nothing to resume.
 *
 * Titles that only sit in the watch history (removed from the Library) count too: a film seen once is still seen.
 */
internal object WatchedTitles {
    fun isFinished(entry: LibraryEntry): Boolean = entry.watched && !entry.canResume

    /** The ids of every finished title in [library]: the set browse lists are checked against. */
    fun finishedIds(library: List<LibraryEntry>): Set<String> {
        var ids: HashSet<String>? = null
        for (entry in library) if (isFinished(entry)) (ids ?: HashSet<String>().also { ids = it }) += entry.id
        return ids ?: emptySet()
    }
}
