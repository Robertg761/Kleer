package app.kleer.features

import app.kleer.core.LibraryEntry
import app.kleer.core.watchedVideoCount
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * A title in "Most watched" or behind "Top genres". [weight] only orders titles (an estimate from the synced history,
 * or real playing time from the log): it is never shown as hours. [caption] is a count the history knows ("12
 * episodes", "Watched 3 times"), or null.
 */
internal data class TopTitle(val id: String, val type: String, val name: String, val poster: String?, val weight: Long,
    val caption: String? = null)

internal data class GenreShare(val name: String, val weight: Long, val share: Float)

/** "Your year", from the viewing log only; every part is null when the log has nothing for it. */
internal data class YearReview(val year: Int, val busiestMonth: Pair<Int, Long>?, val longestDay: Pair<LocalDate, Long>?,
    val topSeries: TopTitle?, val firstTitle: Pair<LocalDate, TopTitle>?, val partial: Boolean) {
    val empty: Boolean get() = busiestMonth == null && longestDay == null && topSeries == null && firstTitle == null
}

/**
 * The numbers on the Viewing stats page.
 * - Hours ([logged], [thisMonth], [thisYear], [filmMs], [seriesMs]) come only from the on-device viewing log: real
 *   playing time since [since]. A period the log began inside counts from [since] only ([monthPartial], [yearPartial]).
 * - Counts ([filmsFinished], [episodesFinished]) and the order of [topTitles] come from the synced history.
 */
internal data class ViewingTotals(
    val since: LocalDate,
    val logged: Long, val thisMonth: Long, val thisYear: Long,
    val monthPartial: Boolean, val yearPartial: Boolean,
    val filmMs: Long, val seriesMs: Long,
    val filmsFinished: Int, val episodesFinished: Int,
    val topTitles: List<TopTitle>,
    /** The titles "Top genres" is weighted by, and whether that weight is the log's playing time. */
    val genreTitles: List<TopTitle>, val genresFromLog: Boolean,
    val review: YearReview,
) {
    val empty: Boolean get() = logged <= 0 && filmsFinished == 0 && episodesFinished == 0 && topTitles.isEmpty()
}

/**
 * Watched-mark counts per raw bitfield, so a page built again (a library change while it is open) inflates only the
 * fields that changed. Called off the main thread only.
 */
internal object WatchedCounts {
    private const val MAX = 512
    private val cache = object : LinkedHashMap<String, Int>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?) = size > MAX
    }
    /** How many fields were actually counted (tests). */
    @Volatile var counted = 0L; private set
    @Synchronized fun of(field: String?): Int {
        if (field.isNullOrEmpty()) return 0
        return cache.getOrPut(field) { counted++; watchedVideoCount(field) }
    }
}

/** Pure: no clock, no storage. Runs off the main thread (it counts Watched marks). */
internal object ViewingStatsMath {
    /** The log must hold this many days before "Top genres" is weighted by it rather than by the history. */
    const val GENRES_FROM_LOG_DAYS = 30

    /**
     * The synced history's best guess of how much of a title was watched, for ordering only. Upstream adds each
     * finished video's time to the overall figure twice (once as it plays, once when the next video starts), all but
     * the one watched last; halving overall plus the current video's time undoes that for a series.
     */
    fun estimate(entry: LibraryEntry): Long =
        if (entry.type == "movie") entry.overallWatchedMs else (entry.overallWatchedMs + entry.timeWatchedMs) / 2

    fun totals(library: List<LibraryEntry>, log: List<ViewingLogEntry>, sinceDay: Int, today: LocalDate,
        topCount: Int = 10, count: (String?) -> Int = WatchedCounts::of): ViewingTotals {
        val since = LocalDate.ofEpochDay(sinceDay.toLong())
        val todayDay = today.toEpochDay()
        val logged = log.filter { it.day <= todayDay }
        fun sumFrom(start: LocalDate) = logged.filter { it.day >= start.toEpochDay() }.sumOf { it.ms }
        val monthStart = today.withDayOfMonth(1)
        val yearStart = today.withDayOfYear(1)
        val byId = library.associateBy { it.id }
        fun title(id: String, type: String, ms: Long): TopTitle {
            val entry = byId[id]
            return TopTitle(id, entry?.type ?: type, entry?.name?.takeIf { it.isNotBlank() } ?: "Untitled", entry?.poster, ms)
        }
        val episodesOf = HashMap<String, Int>()
        val series = library.filter { it.type != "movie" }
        series.forEach { s -> episodesOf[s.id] = count(s.watchedField).takeIf { it > 0 } ?: s.timesWatched }
        val top = library.map { it to estimate(it) }.filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<LibraryEntry, Long>> { it.second }.thenBy { it.first.id }).take(topCount)
            .map { (e, weight) -> TopTitle(e.id, e.type, e.name.ifBlank { "Untitled" }, e.poster, weight, caption(e, episodesOf[e.id] ?: 0)) }
        val fromLog = todayDay - since.toEpochDay() >= GENRES_FROM_LOG_DAYS && logged.isNotEmpty()
        val genreTitles = if (!fromLog) top else logged.filterNot { it.id.startsWith(app.kleer.playback.DIRECT_ID_PREFIX) }.groupBy { it.id }
            .map { (id, lines) -> title(id, lines.first().type, lines.sumOf { it.ms }) }
            .sortedWith(compareByDescending<TopTitle> { it.weight }.thenBy { it.id }).take(topCount)
        return ViewingTotals(
            since = since,
            logged = logged.sumOf { it.ms }, thisMonth = sumFrom(monthStart), thisYear = sumFrom(yearStart),
            monthPartial = since.isAfter(monthStart), yearPartial = since.isAfter(yearStart),
            filmMs = logged.filter { it.type == "movie" }.sumOf { it.ms }, seriesMs = logged.filter { it.type != "movie" }.sumOf { it.ms },
            filmsFinished = library.count { it.type == "movie" && (it.timesWatched > 0 || it.watched) },
            episodesFinished = series.sumOf { episodesOf[it.id] ?: 0 },
            topTitles = top, genreTitles = genreTitles, genresFromLog = fromLog,
            review = review(logged, today, since, ::title))
    }

    private fun caption(entry: LibraryEntry, episodes: Int): String? = when {
        entry.type != "movie" -> when { episodes == 1 -> "1 episode"; episodes > 1 -> "$episodes episodes"; else -> null }
        entry.timesWatched > 1 -> "Watched ${entry.timesWatched} times"
        entry.timesWatched == 1 || entry.watched -> "Watched"
        else -> null
    }

    private fun review(log: List<ViewingLogEntry>, today: LocalDate, since: LocalDate,
        title: (String, String, Long) -> TopTitle): YearReview {
        val start = today.withDayOfYear(1).toEpochDay()
        val year = log.filter { it.day >= start && it.day <= today.toEpochDay() }
        val days = year.groupBy { it.day }.mapValues { (_, lines) -> lines.sumOf { it.ms } }
        val months = year.groupBy { LocalDate.ofEpochDay(it.day.toLong()).monthValue }.mapValues { (_, lines) -> lines.sumOf { it.ms } }
        val busiest = months.entries.maxWithOrNull(compareBy<Map.Entry<Int, Long>> { it.value }.thenByDescending { it.key })?.toPair()
        val longest = days.entries.maxWithOrNull(compareBy<Map.Entry<Int, Long>> { it.value }.thenByDescending { it.key })
            ?.let { LocalDate.ofEpochDay(it.key.toLong()) to it.value }
        val series = year.filter { it.type != "movie" }.groupBy { it.id }.mapValues { (_, l) -> l.sumOf { it.ms } }
            .entries.maxWithOrNull(compareBy<Map.Entry<String, Long>> { it.value }.thenByDescending { it.key })
            ?.let { title(it.key, "series", it.value) }
        // Only when the log covers the whole year: otherwise the first one counted is not the year's first.
        val covered = !since.isAfter(today.withDayOfYear(1))
        // A file with no catalog title (a Real-Debrid file) counts in the hours but is never named as a title.
        val first = if (!covered) null else year.filterNot { it.id.startsWith(app.kleer.playback.DIRECT_ID_PREFIX) }.minWithOrNull(compareBy<ViewingLogEntry> { it.day }.thenByDescending { it.ms })
            ?.let { LocalDate.ofEpochDay(it.day.toLong()) to title(it.id, it.type, it.ms) }
        return YearReview(today.year, busiest, longest, series, first, partial = !covered)
    }

    /** Up to [count] genres, each weighted by the [TopTitle.weight] of the titles whose genres are known. */
    fun genres(titles: List<TopTitle>, known: Map<String, List<String>>, count: Int = 5): List<GenreShare> {
        val weights = HashMap<String, Long>()
        titles.forEach { t -> known[t.id].orEmpty().distinct().forEach { g -> weights[g] = (weights[g] ?: 0) + t.weight } }
        val max = weights.values.maxOrNull()?.takeIf { it > 0 } ?: return emptyList()
        return weights.entries.sortedWith(compareByDescending<Map.Entry<String, Long>> { it.value }.thenBy { it.key }).take(count)
            .map { GenreShare(it.key, it.value, it.value.toFloat() / max) }
    }

    /** Real playing time in words: "12 h 5 min", "45 min", "Under a minute"; nothing counted is "None yet". */
    fun words(ms: Long): String {
        val minutes = ms / 60_000
        return when {
            ms <= 0 -> "None yet"
            minutes < 1 -> "Under a minute"
            minutes < 60 -> "$minutes min"
            minutes % 60 == 0L -> "${minutes / 60} h"
            else -> "${minutes / 60} h ${minutes % 60} min"
        }
    }

    private val LongDay: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)
    private val ShortDay: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)

    /** The three headline labels: "Since 10 Dec 2026", "This month, since 10 Dec", "This year" (when fully covered). */
    fun loggedLabel(t: ViewingTotals) = "Since ${t.since.format(LongDay)}"
    fun monthLabel(t: ViewingTotals) = if (t.monthPartial) "This month, since ${t.since.format(ShortDay)}" else "This month"
    fun yearLabel(t: ViewingTotals) = if (t.yearPartial) "This year, since ${t.since.format(ShortDay)}" else "This year"

    /** The one plain line under the page: what it counts, and where each part comes from. */
    fun note(t: ViewingTotals): String {
        val genres = if (t.genresFromLog) "top genres from your hours here" else "top genres from your synced history"
        return "Hours are real playing time on this device since ${t.since.format(LongDay)}. Films and episodes finished " +
            "and Most watched come from your synced history, $genres."
    }
}
