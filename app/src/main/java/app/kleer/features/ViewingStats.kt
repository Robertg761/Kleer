package app.kleer.features

import app.kleer.core.LibraryEntry
import java.time.LocalDate
import java.time.ZoneId

/** A length of time, and whether part of it is estimated (counted from "last watched" dates, not from the log). */
internal data class StatTime(val ms: Long, val estimated: Boolean)

internal data class TopTitle(val id: String, val type: String, val name: String, val poster: String?, val ms: Long)

internal data class GenreShare(val name: String, val ms: Long, val share: Float)

/** "Your year", from the viewing log only; every part is null when the log has nothing for it. */
internal data class YearReview(val year: Int, val busiestMonth: Pair<Int, Long>?, val longestDay: Pair<LocalDate, Long>?,
    val topSeries: TopTitle?, val firstTitle: Pair<LocalDate, TopTitle>?, val partial: Boolean) {
    val empty: Boolean get() = busiestMonth == null && longestDay == null && topSeries == null && firstTitle == null
}

internal data class ViewingTotals(
    /** All the time watched, from the synced history: the same on every device. */
    val allTime: Long,
    val thisYear: StatTime, val thisMonth: StatTime,
    val filmsFinished: Int, val episodesFinished: Int,
    val filmMs: Long, val seriesMs: Long,
    val topTitles: List<TopTitle>,
    /** The first day the log counted on this device. */
    val since: LocalDate,
    val review: YearReview,
)

/**
 * The numbers on the Viewing stats page, worked out from the synced history (exact, the same on every device) and the
 * on-device viewing log (dated). Pure: no clock, no storage.
 */
internal object ViewingStatsMath {
    fun totals(library: List<LibraryEntry>, log: List<ViewingLogEntry>, sinceDay: Int, today: LocalDate,
        zone: ZoneId, topCount: Int = 10): ViewingTotals {
        val history = library.filter { it.overallWatchedMs > 0 || it.timesWatched > 0 || it.watchedVideos > 0 }
        val byId = history.associateBy { it.id }
        val since = LocalDate.ofEpochDay(sinceDay.toLong())
        fun title(id: String, type: String, ms: Long): TopTitle {
            val entry = byId[id] ?: library.firstOrNull { it.id == id }
            return TopTitle(id, entry?.type ?: type, entry?.name?.takeIf { it.isNotBlank() } ?: "Untitled", entry?.poster, ms)
        }
        fun period(start: LocalDate): StatTime {
            val startDay = start.toEpochDay()
            val logged = log.filter { it.day >= startDay && it.day <= today.toEpochDay() }.sumOf { it.ms }
            if (!start.isBefore(since)) return StatTime(logged, false)
            // Before the log began: the titles last watched in the period, before the log, counted whole. An estimate.
            val from = start.atStartOfDay(zone).toInstant().toEpochMilli()
            val until = since.atStartOfDay(zone).toInstant().toEpochMilli()
            val loggedIds = log.filter { it.day >= startDay }.map { it.id }.toSet()
            val estimate = history.filter { it.lastWatchedAt in from until until && it.id !in loggedIds }.sumOf { it.overallWatchedMs }
            // The log does not cover the whole period: never shown as exact.
            return StatTime(logged + estimate, true)
        }
        val films = history.filter { it.type == "movie" }
        val series = history.filter { it.type != "movie" }
        val top = history.filter { it.overallWatchedMs > 0 }.sortedWith(compareByDescending<LibraryEntry> { it.overallWatchedMs }.thenBy { it.id })
            .take(topCount).map { TopTitle(it.id, it.type, it.name.ifBlank { "Untitled" }, it.poster, it.overallWatchedMs) }
        return ViewingTotals(
            allTime = history.sumOf { it.overallWatchedMs },
            thisYear = period(today.withDayOfYear(1)), thisMonth = period(today.withDayOfMonth(1)),
            filmsFinished = films.count { it.timesWatched > 0 || it.watched },
            episodesFinished = series.sumOf { if (it.watchedVideos > 0) it.watchedVideos else it.timesWatched },
            filmMs = films.sumOf { it.overallWatchedMs }, seriesMs = series.sumOf { it.overallWatchedMs },
            topTitles = top, since = since,
            review = review(log, today, since, ::title))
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
        val first = if (!covered) null else year.minWithOrNull(compareBy<ViewingLogEntry> { it.day }.thenByDescending { it.ms })
            ?.let { LocalDate.ofEpochDay(it.day.toLong()) to title(it.id, it.type, it.ms) }
        return YearReview(today.year, busiest, longest, series, first, partial = !covered)
    }

    /** Up to [count] genres, weighted by the time watched of each title whose genres are known. */
    fun genres(top: List<TopTitle>, known: Map<String, List<String>>, count: Int = 5): List<GenreShare> {
        val weights = HashMap<String, Long>()
        top.forEach { t -> known[t.id].orEmpty().distinct().forEach { g -> weights[g] = (weights[g] ?: 0) + t.ms } }
        val max = weights.values.maxOrNull()?.takeIf { it > 0 } ?: return emptyList()
        return weights.entries.sortedWith(compareByDescending<Map.Entry<String, Long>> { it.value }.thenBy { it.key }).take(count)
            .map { GenreShare(it.key, it.value, it.value.toFloat() / max) }
    }

    /** "12 h 5 min", "45 min", "under a minute"; with [estimated], "About 12 h". */
    fun words(ms: Long, estimated: Boolean = false): String {
        val minutes = ms / 60_000
        val text = when {
            minutes < 1 -> return if (estimated) "Under a minute (estimated)" else "Under a minute"
            minutes < 60 -> "$minutes min"
            estimated -> "${minutes / 60} h"
            minutes % 60 == 0L -> "${minutes / 60} h"
            else -> "${minutes / 60} h ${minutes % 60} min"
        }
        return if (estimated) "About $text" else text
    }
}
