package app.kleer.features

import app.kleer.core.LibraryEntry
import kotlin.random.Random

/**
 * "Surprise me": one title from the Library that is not finished ([WatchedTitles]), at random. Titles not started yet
 * are preferred; titles in progress are picked only when nothing else is left. The last few picks are avoided while
 * there is anything else to pick, so pressing again never lands on the same title.
 */
internal object SurprisePicker {
    /** How many of the latest picks are avoided. */
    const val RECENT = 3

    fun key(entry: LibraryEntry) = entry.type + ":" + entry.id

    /** [type] is "movie", "series" or null for both. */
    fun eligible(library: List<LibraryEntry>, type: String?): List<LibraryEntry> =
        library.filter { it.inLibrary && !WatchedTitles.isFinished(it) && (type == null || it.type == type) }

    /** The title to open, or null when nothing in the Library is unwatched. */
    fun pick(library: List<LibraryEntry>, type: String?, recent: List<String>, random: Random): LibraryEntry? {
        val all = eligible(library, type)
        if (all.isEmpty()) return null
        val pool = all.filter { !it.canResume }.ifEmpty { all }
        val avoid = recent.takeLast(minOf(RECENT, pool.size - 1)).toSet()
        val choices = pool.filter { key(it) !in avoid }.ifEmpty { pool }
        return choices[random.nextInt(choices.size)]
    }

    /** [recent] after [picked] was opened: the newest last, at most [RECENT]. */
    fun remember(recent: List<String>, picked: LibraryEntry): List<String> =
        (recent - key(picked) + key(picked)).takeLast(RECENT)

    /** The Library's type chip as a type: "Movies" and "Series" narrow, any other chip does not. */
    fun typeOf(libraryFilter: String): String? = when (libraryFilter) { "Movies" -> "movie"; "Series" -> "series"; else -> null }
}
