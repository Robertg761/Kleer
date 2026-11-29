package app.kleer.browse

import app.kleer.core.AddonCatalog
import app.kleer.core.AddonInfo
import app.kleer.core.CatalogRow
import app.kleer.core.MediaItem

/** Lower is better: exact title, then prefix, then a word prefix, then a substring, then everything else. */
internal fun searchMatchRank(title: String, query: String): Int {
    val t = normalizeForMatch(title)
    val q = normalizeForMatch(query)
    if (q.isEmpty() || t.isEmpty()) return 4
    return when {
        t == q -> 0
        t.startsWith(q) -> 1
        t.split(' ').any { it.startsWith(q) } || t.contains(" $q") -> 2
        t.contains(q) -> 3
        else -> 4
    }
}

private fun normalizeForMatch(text: String): String {
    val cleaned = text.lowercase().map { if (it.isLetterOrDigit()) it else ' ' }.joinToString("")
        .trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    val withoutArticle = if (cleaned.size > 1 && cleaned.first() in setOf("the", "a", "an")) cleaned.drop(1) else cleaned
    return withoutArticle.joinToString(" ")
}

/** Merged search rows read best with the closest title matches first; ties keep the addons' own order. */
internal fun rankSearchResults(items: List<MediaItem>, query: String): List<MediaItem> =
    if (query.isBlank()) items else items.sortedBy { searchMatchRank(it.name, query) }

/** One distinct piece of artwork per genre, taken from titles already loaded for Home. */
internal fun genreArtwork(rows: List<CatalogRow>, genres: List<String>): Map<String, String> {
    val items = rows.asSequence().flatMap { it.items.asSequence() }.distinctBy { it.type + ":" + it.id }.toList()
    val used = HashSet<String>()
    val out = LinkedHashMap<String, String>()
    for (genre in genres) {
        val pick = items.firstNotNullOfOrNull { item ->
            val art = (item.background ?: item.poster)?.takeIf { it.isNotBlank() }
            if (art != null && art !in used && item.genres.any { it.equals(genre, ignoreCase = true) }) art else null
        } ?: continue
        used += pick
        out[genre] = pick
    }
    return out
}

internal class CatalogRef(val addonKey: String, val catalog: AddonCatalog)

/**
 * The catalog that best matches [current] for another media [type]: same addon, same catalog id and same name
 * score highest. Catalogs that need a mandatory filter are skipped, since they cannot open without input.
 */
internal fun catalogForType(addons: List<AddonInfo>, current: CatalogRef, type: String): CatalogRef? {
    if (current.catalog.type == type) return current
    val name = current.catalog.name.trim().lowercase()
    return addons.asSequence().filter { it.enabled }.flatMap { addon ->
        addon.catalogs.asSequence().filter { it.type == type && it.requiredExtras.isEmpty() && it.extra.none { e -> e.required } }
            .map { CatalogRef(addon.key, it) }
    }.maxByOrNull {
        (if (it.addonKey == current.addonKey) 2 else 0) + (if (it.catalog.id == current.catalog.id) 4 else 0) +
            (if (it.catalog.name.trim().lowercase() == name) 1 else 0)
    }
}

/** Media types reachable from the catalog page, in a stable movie-first order. */
internal fun discoverTypes(addons: List<AddonInfo>, current: CatalogRef): List<String> {
    val all = addons.asSequence().filter { it.enabled }.flatMap { it.catalogs.asSequence() }.map { it.type }
        .plus(current.catalog.type).distinct().toList()
    val order = listOf("movie", "series")
    return all.filter { catalogForType(addons, current, it) != null }
        .sortedBy { order.indexOf(it).let { index -> if (index < 0) order.size else index } }
}

/** Picker label for a catalog extra: sort-like extras read as "Sort", others as their capitalised name. */
internal fun extraPickerLabel(name: String): String {
    val lower = name.lowercase()
    return if (lower.contains("sort") || lower == "order" || lower == "orderby") "Sort"
    else name.replaceFirstChar { it.uppercase() }
}

/**
 * The picks (genre, sort, …) from the current catalog page that [target] can take as they are: the extra must be
 * declared there and, when it lists options, offer the same value (matched without case, written the target's way).
 * Switching Movies to Series keeps "Comedy" instead of starting the page over.
 */
internal fun carriedSelections(selections: Map<String, List<String>>, target: AddonCatalog): Map<String, List<String>> =
    selections.mapNotNull { (name, values) ->
        val extra = target.extra.firstOrNull { it.name == name && it.name != "skip" && it.name != "search" } ?: return@mapNotNull null
        val kept = if (extra.options.isEmpty()) values
            else values.mapNotNull { value -> extra.options.firstOrNull { it.equals(value, ignoreCase = true) } }
        val limited = kept.distinct().take(extra.optionsLimit.coerceAtLeast(1))
        if (limited.isEmpty()) null else name to limited
    }.toMap()

/** [catalogForType], but among equally good matches a catalog that keeps the current picks wins. */
internal fun catalogForType(addons: List<AddonInfo>, current: CatalogRef, type: String, selections: Map<String, List<String>>): CatalogRef? {
    if (current.catalog.type == type) return current
    val best = catalogForType(addons, current, type) ?: return null
    val wanted = selections.filterValues { it.isNotEmpty() }
    if (wanted.isEmpty() || carriedSelections(wanted, best.catalog).size == wanted.size) return best
    // The closest catalog would drop a pick (its genre list lacks it); take another of this type that keeps it all.
    return addons.asSequence().filter { it.enabled }.flatMap { addon ->
        addon.catalogs.asSequence().filter { it.type == type && it.requiredExtras.isEmpty() && it.extra.none { e -> e.required } }
            .map { CatalogRef(addon.key, it) }
    }.filter { carriedSelections(wanted, it.catalog).size == wanted.size }
        .sortedByDescending { (if (it.addonKey == current.addonKey) 2 else 0) + (if (it.catalog.id == current.catalog.id) 4 else 0) }
        .firstOrNull() ?: best
}
