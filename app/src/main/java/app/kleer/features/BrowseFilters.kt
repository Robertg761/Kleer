package app.kleer.features

import app.kleer.core.CatalogRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

/**
 * The modules' [LiveHomeRows] and [LiveContentFilter]s applied to a browse model's rows. Each list kind (Home rows,
 * a catalog's own page, search rows) goes through its own [Lane], which remembers the rows it was last given so they
 * can be worked again when a transform or filter changes. Home rows pass the transforms first, then the filters;
 * on Home a row the filters emptied is left out (one that is loading or failed stays).
 *
 * Cost when nothing contributes: [None] hands every list back as it is; with contributions present but none active a
 * lane keeps one reference and hands the list back as it is. Only an active one makes new lists, and then only for
 * rows that lose a title (other rows, and a list where nothing is hidden, keep their instances).
 */
internal class BrowseFilters(private val make: (CoroutineScope) -> Parts) {
    /** What the modules made for one browse model. */
    class Parts(val transforms: List<LiveHomeRows>, val filters: List<LiveContentFilter>)
    constructor(filters: List<LiveContentFilter>, transforms: List<LiveHomeRows> = emptyList(),
        mergeWindowMillis: Long = MergeWindowMillis) : this({ Parts(transforms, filters) }) { this.mergeWindowMillis = mergeWindowMillis }
    /**
     * How long the browse model waits after a [changes] emission before working the lanes, so changes that arrive
     * spread over time (one per network answer) are merged: at most about one re-filter per window. Under
     * `Dispatchers.Unconfined` (tests) the wait is one yield instead, so a change is worked at once. Set before
     * the browse model is made.
     */
    var mergeWindowMillis: Long = MergeWindowMillis
    private var transforms: List<LiveHomeRows> = emptyList()
    private var filters: List<LiveContentFilter> = emptyList()
    /** Makes the filters, in the browse model's [scope]. Call once, before anything else. */
    fun start(scope: CoroutineScope): BrowseFilters { make(scope).let { transforms = it.transforms; filters = it.filters }; return this }
    val isEmpty: Boolean get() = filters.isEmpty() && transforms.isEmpty()
    private var generation = 0
    /** Home's rows: transforms, then filters, then rows emptied by a filter left out. */
    val home = Lane(home = true)
    /** A catalog's own page ("See all"): filters only. */
    val catalog = Lane(home = false)
    /** Search results: only the filters that apply to Search. */
    val search = Lane(home = false, forSearch = true)
    /** Home's rows as Search's trending suggestions see them: transforms, then only the filters that apply to Search. */
    private val trendingLane = Lane(home = true, forSearch = true)

    /**
     * Search's trending suggestions, drawn from the rows last given to [home]; null when they are the same as [home]'s
     * (no active filter stays out of Search), which is the usual case and costs nothing.
     */
    fun homeTrending(): List<CatalogRow>? =
        if (filters.none { it.active.value && !it.appliesToSearch }) null else trendingLane.apply(home.given)

    /**
     * Emits when the lanes must be worked again ([refilter]). Conflated: the collector waits [mergeWindowMillis]
     * before working, and changes that arrive meanwhile become one (the newest state is what is worked), so 200
     * ratings arriving one by one over ten seconds cause at most about 20 re-filters a second, not 200.
     */
    val changes: Flow<Unit> get() = if (isEmpty) emptyFlow()
        else merge(*(filters.flatMap { listOf(it.active.drop(1).map { }, it.changes) } +
            transforms.flatMap { listOf(it.active.drop(1).map { }, it.changes) }).toTypedArray()).conflate()

    /** Call on a [changes] emission, before reading the lanes' [Lane.again]. */
    fun refilter() { generation++ }

    inner class Lane(private val home: Boolean, private val forSearch: Boolean = false) {
        private var raw: List<CatalogRow> = emptyList()
        /** The rows last given to [apply]. */
        internal val given: List<CatalogRow> get() = raw
        private var shown: List<CatalogRow> = emptyList()
        private var shownAt = -1

        /** [rows] as the viewer should see them. */
        fun apply(rows: List<CatalogRow>): List<CatalogRow> {
            if (isEmpty) return rows
            if (rows === raw && shownAt == generation) return shown
            raw = rows
            shownAt = generation
            shown = filtered(if (home) transformed(rows) else rows, dropEmptied = home, forSearch = forSearch)
            return shown
        }

        /** The last rows given to [apply], worked as transforms and filters stand now. */
        fun again(): List<CatalogRow> = apply(raw)
    }

    private fun transformed(rows: List<CatalogRow>): List<CatalogRow> {
        var result = rows
        for (transform in transforms) if (transform.active.value) result = transform.apply(result)
        return if (result === rows) rows else withoutRepeatedKeys(result)
    }

    /** [rows] without a later row whose key was already seen (Home keys its shelves by it). Nothing is copied when all differ. */
    private fun withoutRepeatedKeys(rows: List<CatalogRow>): List<CatalogRow> {
        val seen = HashSet<String>(rows.size * 2)
        var result: MutableList<CatalogRow>? = null
        for ((index, row) in rows.withIndex()) {
            val fresh = seen.add(row.key)
            if (!fresh && result == null) result = rows.subList(0, index).toMutableList()
            if (fresh && result != null) result += row
        }
        return result ?: rows
    }

    private fun filtered(rows: List<CatalogRow>, dropEmptied: Boolean, forSearch: Boolean): List<CatalogRow> {
        if (filters.isEmpty()) return rows
        val active = filters.filter { it.active.value && (!forSearch || it.appliesToSearch) }
        if (active.isEmpty()) return rows
        var result: MutableList<CatalogRow>? = null
        for ((index, row) in rows.withIndex()) {
            // Only a row that loses a title is copied; nothing is allocated for one that keeps them all.
            val replacement: CatalogRow? = if (row.items.none { item -> active.any { it.hides(item) } }) row else {
                val kept = row.items.filterNot { item -> active.any { it.hides(item) } }
                if (kept.isEmpty() && dropEmptied && !row.loading && row.error == null) null else row.copy(items = kept)
            }
            if (replacement !== row && result == null) result = rows.subList(0, index).toMutableList()
            if (result != null && replacement != null) result += replacement
        }
        return result ?: rows
    }

    companion object {
        /** Nothing contributes: every list is handed back untouched. */
        val None = BrowseFilters(emptyList<LiveContentFilter>())
        /** The default [mergeWindowMillis]. */
        const val MergeWindowMillis = 50L
    }
}
