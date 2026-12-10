package app.kleer.platform

import app.kleer.browse.searchMatchRank
import app.kleer.core.CatalogRow
import app.kleer.core.MediaItem

/** "Play X on Kleer": which of Kleer's own search results X names. */
object PlayMatch {
    /**
     * The first result whose title is X itself (ignoring case, punctuation and a leading "the"), or else, when X ends
     * in a year ("play dune 2021"), the title before it from that year. Null when no title is that close: the viewer
     * then chooses from the results, rather than being sent to a guess.
     */
    fun best(query: String, rows: List<CatalogRow>): MediaItem? {
        val (words, year) = TitleSearch.splitYear(query)
        val items = rows.flatMap { it.items }.filter { it.type == "movie" || it.type == "series" }.distinctBy { it.type + ":" + it.id }
        return items.firstOrNull { searchMatchRank(it.name, query) == 0 }
            ?: if (year == null) null else items.firstOrNull { item ->
                searchMatchRank(item.name, words) == 0 && item.releaseInfo?.trim()?.take(4)?.toIntOrNull() == year
            }
    }
}
