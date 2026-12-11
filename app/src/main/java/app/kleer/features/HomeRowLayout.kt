package app.kleer.features

import androidx.datastore.preferences.core.stringPreferencesKey
import app.kleer.core.CatalogRow
import app.kleer.settings.profileKeyName
import java.util.concurrent.ConcurrentHashMap

/** One row's place on a profile's Home: [id] from [HomeRowLayout.idOf], and whether the viewer hid it. */
internal data class HomeRowChoice(val id: String, val hidden: Boolean)

/** Where a profile's chosen Home rows are kept: one line per row, `+id` shown or `-id` hidden, in the viewer's order. */
internal fun homeRowsKey(profile: String) = stringPreferencesKey(profileKeyName(profile, "home_rows"))

/**
 * The viewer's own order of Home's rows, worked out from what is stored and the rows Home has now. Pure: no state.
 *
 * - A row is known by a stable id: an addon's row by its addon, type and catalog (not its name, so a renamed addon
 *   keeps its choices); an inserted row ([FeatureRows]) by its key.
 * - A row not seen before appears at its natural place (right after the row that comes before it in Home's own
 *   order) and shown.
 * - A row that is not on Home now (its addon removed or turned off) keeps its choice, so it comes back as it was; at
 *   most [MaxAbsent] such rows are kept, the rest are forgotten the next time the viewer changes something.
 * - Nothing stored (or an arrangement equal to Home's own) means "not customised": Home is exactly as it would be.
 */
internal object HomeRowLayout {
    const val MaxAbsent = 40

    fun idOf(row: CatalogRow): String =
        if (FeatureRows.isFeatureRow(row)) row.key
        else (row.addonKey + "|" + row.type + "|" + row.catalogId).replace('\n', ' ').replace('\r', ' ')

    fun decode(text: String?): List<HomeRowChoice>? {
        if (text.isNullOrBlank()) return null
        return text.lineSequence().mapNotNull { line ->
            when (line.firstOrNull()) {
                '+' -> HomeRowChoice(line.substring(1), hidden = false)
                '-' -> HomeRowChoice(line.substring(1), hidden = true)
                else -> null
            }
        }.filter { it.id.isNotEmpty() }.distinctBy { it.id }.toList().ifEmpty { null }
    }

    fun encode(choices: List<HomeRowChoice>?): String? =
        choices?.takeIf { it.isNotEmpty() }?.joinToString("\n") { (if (it.hidden) "-" else "+") + it.id }

    /** The rows present now ([natural], Home's own order) as the viewer arranged them, hidden ones included. */
    fun arrange(natural: List<String>, stored: List<HomeRowChoice>?): List<HomeRowChoice> {
        val present = natural.distinct()
        if (stored.isNullOrEmpty()) return present.map { HomeRowChoice(it, false) }
        val presentSet = present.toHashSet()
        val result = stored.filterTo(ArrayList(present.size)) { it.id in presentSet }
        if (result.size == present.size) return result
        val placed = result.mapTo(HashSet()) { it.id }
        for ((index, id) in present.withIndex()) {
            if (!placed.add(id)) continue
            // After the row that precedes it in Home's own order (already placed: rows are walked in that order).
            val at = if (index == 0) 0 else result.indexOfFirst { it.id == present[index - 1] } + 1
            result.add(at, HomeRowChoice(id, false))
        }
        return result
    }

    /** Home's [rows] as the viewer arranged them; [rows] itself when that changes nothing. */
    fun apply(rows: List<CatalogRow>, stored: List<HomeRowChoice>?): List<CatalogRow> {
        if (stored.isNullOrEmpty() || rows.isEmpty()) return rows
        val groups = LinkedHashMap<String, MutableList<CatalogRow>>(rows.size * 2)
        for (row in rows) groups.getOrPut(idOf(row)) { ArrayList(1) } += row
        val out = ArrayList<CatalogRow>(rows.size)
        for (choice in arrange(groups.keys.toList(), stored)) if (!choice.hidden) out += groups.getValue(choice.id)
        return if (out.size == rows.size && out.indices.all { out[it] === rows[it] }) rows else out
    }

    /**
     * What to store after the viewer changed the rows present to [order]: [order], with the choices for rows not
     * present now from [previous] (at most [MaxAbsent]) each kept in its place (right after the row it followed), so
     * a row that is briefly missing (an inserted row still loading, an addon turned off) comes back where it was.
     * Null (nothing stored) when that is Home's own order with nothing hidden and nothing remembered.
     */
    fun stored(order: List<HomeRowChoice>, previous: List<HomeRowChoice>?, natural: List<String>): List<HomeRowChoice>? {
        val presentIds = order.mapTo(HashSet()) { it.id }
        val absent = previous.orEmpty().filter { it.id !in presentIds }.take(MaxAbsent)
        val untouched = absent.isEmpty() && order.none { it.hidden } && order.map { it.id } == natural.distinct()
        if (untouched) return null
        if (absent.isEmpty()) return order
        val keep = absent.mapTo(HashSet()) { it.id }
        val result = order.toMutableList()
        var after: String? = null
        for (choice in previous.orEmpty()) when (choice.id) {
            in keep -> {
                result.add(if (after == null) 0 else result.indexOfFirst { it.id == after } + 1, choice)
                after = choice.id
            }
            in presentIds -> after = choice.id
        }
        return result
    }

    fun toggle(order: List<HomeRowChoice>, id: String): List<HomeRowChoice> =
        order.map { if (it.id == id) it.copy(hidden = !it.hidden) else it }

    /** [id] moved by [delta] places (-1 up, 1 down); unchanged at either end. */
    fun move(order: List<HomeRowChoice>, id: String, delta: Int): List<HomeRowChoice> {
        val from = order.indexOfFirst { it.id == id }
        val to = from + delta
        if (from < 0 || to !in order.indices) return order
        return order.toMutableList().apply { add(to, removeAt(from)) }
    }
}

/**
 * Names for rows a feature inserts, as the "Home rows" page lists them. A feature that adds a Home row calls
 * [register] once (in `onStart`, or when its transform is created) with the key it passes to [FeatureRows.row]:
 * `HomeRowLabels.register("watchlist", source = "Your lists")`. Without it the page shows the row's own heading and
 * "Kleer" as its source.
 */
internal object HomeRowLabels {
    private class Label(val name: String?, val source: String)
    private val labels = ConcurrentHashMap<String, Label>()

    /** [key] as given to [FeatureRows.row] (or the whole `kleer-feature:` row key); [name] replaces the row's heading on the page. */
    fun register(key: String, source: String, name: String? = null) { labels[rowKey(key)] = Label(name, source) }

    fun source(rowKey: String): String? = labels[rowKey]?.source
    fun name(rowKey: String): String? = labels[rowKey]?.name

    private fun rowKey(key: String) = if (key.startsWith(FeatureRows.AddonKey + ":")) key else FeatureRows.AddonKey + ":" + key
}
