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

/**
 * One block of search results under an optional heading. A plain title search is a single untitled section; a
 * search for a person splits into their movies, their series, then titles that only carry the name ("About ...").
 */
internal data class SearchSection(val key: String, val title: String?, val items: List<MediaItem>)

/**
 * Search results laid out for [query]. Addons such as Cinemeta match a search against cast and crew as well as
 * titles, but answer with titles alone, so a person is recognised by the answer itself: when most results carry
 * nothing of the query in their title, the query named someone in them. [all] decides that (so the result-type
 * filter cannot change the reading); [shown] is what the filter keeps.
 */
internal fun searchSections(all: List<MediaItem>, shown: List<MediaItem>, query: String): List<SearchSection> {
    val person = personInResults(all, query) ?: return listOf(SearchSection("results", null, rankSearchResults(shown, query)))
    val (about, credited) = shown.partition { titleMentions(it.name, query) }
    val byType = credited.groupBy { it.type }
    val types = listOf("movie", "series").filter { it in byType } + byType.keys.filter { it != "movie" && it != "series" }
    return buildList {
        for (type in types) add(SearchSection("person:type:$type", "${mediaTypePlural(type)} with $person", byType.getValue(type)))
        if (about.isNotEmpty()) add(SearchSection("person:about", "About $person", rankSearchResults(about, query)))
    }
}

/**
 * The person [query] names, spelled as the results spell it where a title carries the name ("tom hank" finds
 * "Tom Hanks: A League of His Own"), or null when the results read as a title search.
 */
internal fun personInResults(items: List<MediaItem>, query: String): String? {
    val words = matchWords(query)
    if (words.isEmpty() || items.size < 4) return null
    val (about, others) = items.partition { titleMentions(it.name, query) }
    if (others.size < 3 || others.size * 2 < items.size) return null
    return about.firstNotNullOfOrNull { spelledInTitle(it.name, words) }
        ?: words.joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }
}

/** Whether [title] carries [query]: every meaningful word, allowing a typo or two and a dropped space ("spiderman"). */
internal fun titleMentions(title: String, query: String): Boolean {
    val q = matchWords(query)
    if (q.isEmpty()) return true
    val t = matchWords(title)
    if (q.joinToString("") in t.joinToString("")) return true
    val key = q.filter { it !in MinorWords }.ifEmpty { q }
    return key.all { word -> t.any { wordMatches(word, it) } }
}

private val MinorWords = setOf("the", "a", "an", "of", "and", "in", "on", "to", "with")

private fun matchWords(text: String): List<String> =
    java.text.Normalizer.normalize(text.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        .replace(Regex("[^a-z0-9]+"), " ").trim().split(' ').filter { it.isNotEmpty() }

private fun wordMatches(query: String, title: String): Boolean {
    if (query == title || (query.length >= 3 && title.startsWith(query))) return true
    if (query.length < 4) return false
    val allowed = if (query.length < 8) 1 else 2
    return editDistance(query, title) <= allowed || (title.length > query.length && editDistance(query, title.take(query.length)) <= allowed)
}

private fun editDistance(a: String, b: String): Int {
    if (kotlin.math.abs(a.length - b.length) > 2) return 3
    var previous = IntArray(b.length + 1) { it }
    for (i in 1..a.length) {
        val current = IntArray(b.length + 1)
        current[0] = i
        for (j in 1..b.length) current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        previous = current
    }
    return previous[b.length]
}

/** The run of words in [title] that spells [words] one after another, in the title's own case, if there is one. */
private fun spelledInTitle(title: String, words: List<String>): String? {
    val tokens = Regex("[\\p{L}\\p{N}'’.-]+").findAll(title).map { it.value }.toList()
    val folded = tokens.map { matchWords(it).joinToString("") }
    for (start in 0..tokens.size - words.size) {
        if (words.indices.all { i -> folded[start + i].isNotEmpty() && wordMatches(words[i], folded[start + i]) })
            return tokens.subList(start, start + words.size).joinToString(" ").trimEnd('.', '-', '\'', '’')
    }
    return null
}

/** One distinct piece of artwork per genre, taken from titles already loaded for Home. */
internal fun genreArtwork(rows: List<CatalogRow>, genres: List<String>): Map<String, String> {
    val items = rows.asSequence().flatMap { it.items.asSequence() }.distinctBy { it.type to it.id }.toList()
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
