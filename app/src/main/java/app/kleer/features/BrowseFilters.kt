package app.kleer.features

import app.kleer.core.CatalogRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

/**
 * The modules' [LiveContentFilter]s applied to a browse model's rows. Each list kind (Home or catalog rows, search
 * rows) goes through its own [Lane], which remembers the rows it was last given so they can be filtered again when a
 * filter changes.
 *
 * Cost when nothing filters: [None] hands every list back as it is; with filters present but none active a lane keeps
 * one reference and hands the list back as it is. Only an active filter makes new lists, and then only for rows that
 * lose a title (other rows, and a list where nothing is hidden, keep their instances).
 */
internal class BrowseFilters(private val make: (CoroutineScope) -> List<LiveContentFilter>) {
    constructor(filters: List<LiveContentFilter>) : this({ filters })
    private var filters: List<LiveContentFilter> = emptyList()
    /** Makes the filters, in the browse model's [scope]. Call once, before anything else. */
    fun start(scope: CoroutineScope): BrowseFilters { filters = make(scope); return this }
    val isEmpty: Boolean get() = filters.isEmpty()
    private var generation = 0
    val catalog = Lane()
    val search = Lane()

    /** Emits when the lanes must be filtered again ([refilter]). */
    val changes: Flow<Unit> get() = if (filters.isEmpty()) emptyFlow()
        else merge(*filters.flatMap { listOf(it.active.drop(1).map { }, it.changes) }.toTypedArray())

    /** Call on a [changes] emission, before reading the lanes' [Lane.again]. */
    fun refilter() { generation++ }

    inner class Lane {
        private var raw: List<CatalogRow> = emptyList()
        private var shown: List<CatalogRow> = emptyList()
        private var shownAt = -1

        /** [rows] as the viewer should see them. */
        fun apply(rows: List<CatalogRow>): List<CatalogRow> {
            if (filters.isEmpty()) return rows
            if (rows === raw && shownAt == generation) return shown
            raw = rows
            shownAt = generation
            shown = filtered(rows)
            return shown
        }

        /** The last rows given to [apply], filtered as filters stand now. */
        fun again(): List<CatalogRow> = apply(raw)
    }

    private fun filtered(rows: List<CatalogRow>): List<CatalogRow> {
        val active = filters.filter { it.active.value }
        if (active.isEmpty()) return rows
        var changed = false
        val result = rows.map { row ->
            val kept = row.items.filterNot { item -> active.any { it.hides(item) } }
            if (kept.size == row.items.size) row else { changed = true; row.copy(items = kept) }
        }
        return if (changed) result else rows
    }

    companion object {
        /** No filters: every list is handed back untouched. */
        val None = BrowseFilters(emptyList<LiveContentFilter>())
    }
}
