package app.kleer.features

import app.kleer.core.LibraryEntry
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** One episode of a followed series with a release date. [released] is the addon's own text (ISO date or instant). */
internal data class ScheduledEpisode(val season: Int, val episode: Int, val title: String, val released: String) {
    /** The calendar day it airs on, in [zone]. A date with no time of day (midnight UTC, or a bare date) is that day. */
    fun day(zone: ZoneId): LocalDate? = UpcomingSchedule.day(released, zone)
    val label: String get() = "S$season E$episode"
}

/** What is known of one followed series: its episodes from 14 days ago to 30 days ahead, and the next unaired one. */
internal data class SeriesSchedule(val id: String, val name: String, val poster: String?, val checkedAt: Long,
    val ended: Boolean, val episodes: List<ScheduledEpisode>)

/** A profile's schedule cache: one entry per followed series that was checked. */
internal data class ScheduleCache(val series: Map<String, SeriesSchedule>) {
    fun encode(): String = buildJsonObject {
        put("v", 1)
        putJsonArray("series") {
            series.values.forEach { s ->
                add(buildJsonObject {
                    put("id", s.id); put("name", s.name); s.poster?.let { put("poster", it) }
                    put("checkedAt", s.checkedAt); put("ended", s.ended)
                    put("episodes", buildJsonArray {
                        s.episodes.forEach { e -> add(buildJsonObject {
                            put("s", e.season); put("e", e.episode); put("t", e.title); put("r", e.released) }) }
                    })
                })
            }
        }
    }.toString()

    companion object {
        val Empty = ScheduleCache(emptyMap())
        fun decode(text: String): ScheduleCache? = runCatching {
            val root = Json.parseToJsonElement(text) as JsonObject
            fun JsonObject.text(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
            val list = (root["series"] as JsonArray).mapNotNull { element ->
                val o = element as? JsonObject ?: return@mapNotNull null
                val id = o.text("id") ?: return@mapNotNull null
                SeriesSchedule(id, o.text("name") ?: return@mapNotNull null, o.text("poster"),
                    (o["checkedAt"] as? JsonPrimitive)?.longOrNull ?: 0, o.text("ended") == "true",
                    (o["episodes"] as? JsonArray).orEmpty().mapNotNull { ep ->
                        val e = ep as? JsonObject ?: return@mapNotNull null
                        ScheduledEpisode((e["s"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null,
                            (e["e"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null, e.text("t").orEmpty(),
                            e.text("r") ?: return@mapNotNull null)
                    })
            }
            ScheduleCache(list.associateBy { it.id })
        }.getOrNull()
    }
}

/** A followed series' newest episode the profile has not watched, released in the last 14 days. */
internal data class NewEpisode(val seriesId: String, val name: String, val poster: String?, val episode: ScheduledEpisode, val day: LocalDate)

/** One line of the Upcoming page. */
internal data class CalendarEntry(val day: LocalDate, val seriesId: String, val name: String, val poster: String?, val episode: ScheduledEpisode)

/**
 * The rules of "Upcoming episodes", kept pure for tests.
 *
 * Followed series: a series (IMDb id) in the profile's Library, or one the profile watched an episode of (it has a
 * current episode or a watched mark) with its last change in the last 12 months. At most the 40 most recently touched.
 */
internal object UpcomingSchedule {
    const val DAY_MS = 24L * 60 * 60 * 1000
    const val FOLLOW_WINDOW_MS = 365 * DAY_MS
    const val MAX_FOLLOWED = 40
    const val REFRESH_MS = 12 * 60 * 60 * 1000L
    const val ENDED_REFRESH_MS = 7 * DAY_MS
    const val PER_RUN = 10
    const val NEW_DAYS = 14L
    const val AHEAD_DAYS = 30L
    const val RECENT_DAYS = 7L
    private val IMDB = Regex("tt\\d{5,10}")
    private val NEW_YORK: ZoneId = ZoneId.of("America/New_York")

    fun followed(library: List<LibraryEntry>, now: Long): List<LibraryEntry> = library
        .filter { it.type == "series" && IMDB.matches(it.id) }
        .filter { it.inLibrary || ((it.videoId != null || it.watched) && it.modifiedAt > 0 && now - it.modifiedAt <= FOLLOW_WINDOW_MS) }
        .sortedByDescending { it.modifiedAt }
        .take(MAX_FOLLOWED)

    /** Which followed series to check this run: never checked first, then the oldest checks, newest-touched first; at most [PER_RUN]. */
    fun due(followed: List<LibraryEntry>, cache: ScheduleCache, now: Long): List<LibraryEntry> = followed
        .filter { entry ->
            val known = cache.series[entry.id] ?: return@filter true
            val age = now - known.checkedAt
            age < 0 || age >= if (known.ended) ENDED_REFRESH_MS else REFRESH_MS
        }
        .take(PER_RUN)

    /** The calendar day of an addon's release text in [zone]; null when it cannot be read. */
    fun day(released: String, zone: ZoneId): LocalDate? = runCatching {
        if (released.length == 10) return@runCatching LocalDate.parse(released)
        val instant = Instant.parse(released)
        // Cinemeta writes an air date without a time of day as midnight UTC or midnight New York (05:00Z, 04:00Z in
        // summer): that is the calendar day wherever the viewer is. Any other time is a real moment, shown in the device's zone.
        if (instant.epochSecond % 86_400 == 0L) return@runCatching LocalDate.ofEpochDay(instant.epochSecond / 86_400)
        val newYork = instant.atZone(NEW_YORK)
        if (newYork.toLocalTime() == java.time.LocalTime.MIDNIGHT) newYork.toLocalDate() else instant.atZone(zone).toLocalDate()
    }.getOrNull()

    /**
     * A series' schedule from its metadata (`meta` of `meta/series/<id>.json`): specials (season 0) and episodes without
     * a date are left out; kept are the episodes from [NEW_DAYS] ago to [AHEAD_DAYS] ahead, and the next unaired one.
     */
    fun build(meta: JsonObject, now: Long, zone: ZoneId): SeriesSchedule? {
        fun JsonObject.text(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val id = meta.text("id") ?: return null
        val name = meta.text("name") ?: return null
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val all = (meta["videos"] as? JsonArray).orEmpty().mapNotNull { v ->
            val o = v as? JsonObject ?: return@mapNotNull null
            val season = (o["season"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
            val episode = ((o["episode"] ?: o["number"]) as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
            if (season <= 0) return@mapNotNull null
            val released = o.text("released") ?: o.text("firstAired") ?: return@mapNotNull null
            val day = day(released, zone) ?: return@mapNotNull null
            Triple(ScheduledEpisode(season, episode, o.text("name") ?: o.text("title") ?: "", released), day, season * 10_000 + episode)
        }.distinctBy { it.third }.sortedBy { it.third }
        val next = all.filter { it.second > today }.minByOrNull { it.second }
        val kept = all.filter { it.second >= today.minusDays(NEW_DAYS) && it.second <= today.plusDays(AHEAD_DAYS) } + listOfNotNull(next)
        val ended = meta.text("status")?.equals("Ended", ignoreCase = true) == true
        return SeriesSchedule(id, name, meta.text("poster")?.takeIf { it.startsWith("https://") }, now, ended,
            kept.distinctBy { it.third }.sortedBy { it.third }.map { it.first })
    }

    /** Season and episode the profile is on for [entry] (`tt…:season:episode`), or null. */
    private fun position(entry: LibraryEntry?): Pair<Int, Int>? {
        val parts = entry?.videoId?.split(':') ?: return null
        if (parts.size < 3) return null
        return (parts[parts.size - 2].toIntOrNull() ?: return null) to (parts.last().toIntOrNull() ?: return null)
    }

    /**
     * True when the profile has watched [episode]. The core keeps one current episode per series and moves it to the
     * next episode when one finishes, so an episode before the current one is watched, and the current one is not
     * finished. A series marked watched with no current episode counts episodes that aired before that mark as watched.
     */
    fun watched(entry: LibraryEntry?, episode: ScheduledEpisode, zone: ZoneId): Boolean {
        entry ?: return false
        val at = position(entry)
        if (at == null) {
            if (!entry.watched) return false
            val aired = episode.day(zone) ?: return true
            return entry.modifiedAt > 0 && aired.atStartOfDay(zone).toInstant().toEpochMilli() <= entry.modifiedAt
        }
        return episode.season * 10_000 + episode.episode < at.first * 10_000 + at.second
    }

    /** The newest released, unwatched episode of a followed series, aired in the last [NEW_DAYS] days. */
    fun newEpisode(schedule: SeriesSchedule, entry: LibraryEntry?, now: Long, zone: ZoneId): NewEpisode? {
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return schedule.episodes.mapNotNull { e -> e.day(zone)?.let { e to it } }
            .filter { (_, d) -> d <= today && d > today.minusDays(NEW_DAYS) }
            .filter { (e, _) -> !watched(entry, e, zone) }
            .maxByOrNull { (e, _) -> e.season * 10_000 + e.episode }
            ?.let { (e, d) -> NewEpisode(schedule.id, schedule.name, schedule.poster, e, d) }
    }

    /** Every new episode of the followed series, newest first; at most one per series. */
    fun newEpisodes(cache: ScheduleCache, library: List<LibraryEntry>, now: Long, zone: ZoneId): List<NewEpisode> {
        val followed = followed(library, now).associateBy { it.id }
        return cache.series.values.filter { it.id in followed }
            .mapNotNull { newEpisode(it, followed[it.id], now, zone) }
            .sortedWith(compareByDescending<NewEpisode> { it.day }.thenByDescending { followed[it.seriesId]?.modifiedAt ?: 0 })
    }

    /** The Upcoming page: episodes from [RECENT_DAYS] ago to [AHEAD_DAYS] ahead, by day, then series name. */
    fun calendar(cache: ScheduleCache, library: List<LibraryEntry>, now: Long, zone: ZoneId): List<CalendarEntry> {
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val followed = followed(library, now).mapTo(HashSet()) { it.id }
        return cache.series.values.filter { it.id in followed }.flatMap { s ->
            s.episodes.mapNotNull { e -> e.day(zone)?.let { CalendarEntry(it, s.id, s.name, s.poster, e) } }
        }.filter { it.day > today.minusDays(RECENT_DAYS + 1) && it.day <= today.plusDays(AHEAD_DAYS) }
            .sortedWith(compareBy<CalendarEntry> { it.day }.thenBy { it.name.lowercase() }.thenBy { it.episode.season }.thenBy { it.episode.episode })
    }

    /** "Today", "Yesterday", "3 days ago" (for a new episode). */
    fun ago(day: LocalDate, today: LocalDate): String = when (val days = today.toEpochDay() - day.toEpochDay()) {
        0L -> "Today"; 1L -> "Yesterday"; else -> "$days days ago"
    }

    /** "Today", "Tomorrow", "Yesterday", else "Fri 12 Dec" in [locale]. */
    fun heading(day: LocalDate, today: LocalDate, locale: Locale): String = when (day.toEpochDay() - today.toEpochDay()) {
        0L -> "Today"; 1L -> "Tomorrow"; -1L -> "Yesterday"
        else -> day.dayOfWeek.getDisplayName(TextStyle.SHORT, locale) + " " + day.format(DateTimeFormatter.ofPattern("d MMM", locale))
    }
}

/**
 * The query other features use (for example "hide watched titles", to keep a finished series that has a new episode):
 * answers from the current profile's schedule cache in memory and its library, never from the network. Main thread.
 */
object UpcomingEpisodes {
    internal class Snapshot(val profile: String, val cache: ScheduleCache, val library: () -> List<LibraryEntry>,
        val clock: () -> Long, val zone: () -> ZoneId)
    internal val state = kotlinx.coroutines.flow.MutableStateFlow<Snapshot?>(null)
    private val current: Snapshot? get() = state.value

    /** True when [seriesId] has an episode released in the last 14 days that this profile has not watched. */
    fun hasUnwatchedRelease(seriesId: String): Boolean {
        val s = current ?: return false
        val schedule = s.cache.series[seriesId] ?: return false
        return UpcomingSchedule.newEpisode(schedule, s.library().firstOrNull { it.id == seriesId }, s.clock(), s.zone()) != null
    }

    /** Epoch milliseconds (start of its day in the device's zone) of the newest released episode known for [seriesId], or null. */
    fun latestReleased(seriesId: String): Long? {
        val s = current ?: return null
        val zone = s.zone(); val today = Instant.ofEpochMilli(s.clock()).atZone(zone).toLocalDate()
        return s.cache.series[seriesId]?.episodes?.mapNotNull { it.day(zone) }?.filter { it <= today }?.maxOrNull()
            ?.atStartOfDay(zone)?.toInstant()?.toEpochMilli()
    }
}
