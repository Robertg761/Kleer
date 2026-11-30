package app.kleer.browse

import app.kleer.core.MediaItem
import app.kleer.core.VideoInfo
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

internal fun episodeLabel(video: VideoInfo): String = buildList {
    video.season?.let { add("S$it") }
    video.episode?.let { add("E$it") }
    add(video.title)
}.joinToString(" · ")

internal fun nextEpisode(media: MediaItem?, currentId: String?, now: Instant = Instant.now()): VideoInfo? {
    if (media?.type != "series" || currentId == null) return null
    val current = media.videos.firstOrNull { it.id == currentId } ?: return null
    if ((current.season ?: 0) <= 0 || current.episode == null) return null
    val ordered = media.videos.filter { (it.season ?: 0) > 0 && it.episode != null }
        .distinctBy { it.id }.sortedWith(compareBy<VideoInfo> { it.season }.thenBy { it.episode })
    val candidate = ordered.getOrNull(ordered.indexOfFirst { it.id == currentId } + 1) ?: return null
    val release = candidate.released?.let { raw ->
        runCatching { Instant.parse(raw) }.getOrNull()
            ?: runCatching { LocalDate.parse(raw).atStartOfDay().toInstant(ZoneOffset.UTC) }.getOrNull()
    }
    return candidate.takeUnless { release?.isAfter(now) == true }
}

/** The regular episode just before the current one, across season boundaries; null for specials and the first episode. */
internal fun previousEpisode(media: MediaItem?, currentId: String?): VideoInfo? {
    if (media?.type != "series" || currentId == null) return null
    val ordered = media.videos.filter { (it.season ?: 0) > 0 && it.episode != null }
        .distinctBy { it.id }.sortedWith(compareBy<VideoInfo> { it.season }.thenBy { it.episode })
    val index = ordered.indexOfFirst { it.id == currentId }
    return if (index > 0) ordered[index - 1] else null
}

/**
 * One row of the in-player episode list. [label] is the one-line form ("E3 · Title"); the picker's rows draw [number],
 * [title], the [thumbnail] still, [overview] and [airDate] ("Mar 2, 2019", or "Premieres Mar 2, 2030") separately.
 */
data class PlayerEpisode(val id: String, val label: String, val current: Boolean, val watched: Boolean, val upcoming: Boolean,
    val number: Int? = null, val title: String = "", val thumbnail: String? = null, val overview: String? = null,
    val airDate: String? = null)

/** One season in the player's episode picker. [number] is null for videos that carry no season at all. */
data class PlayerSeason(val number: Int?, val label: String, val episodes: List<PlayerEpisode>) {
    /** The season of the episode that is playing: the one the picker opens on. */
    val current: Boolean get() = episodes.any { it.current }
}

/**
 * Every season of the playing series in the title page's order (regular seasons, then Specials), each in episode order,
 * for switching episodes without leaving the player. Empty when the title is not a series, the playing video is not one
 * of its episodes, or there is nothing else to switch to.
 */
internal fun playerSeasons(media: MediaItem?, currentId: String?, now: Instant = Instant.now(),
    locale: java.util.Locale = java.util.Locale.getDefault()): List<PlayerSeason> {
    if (media?.type != "series" || currentId == null) return emptyList()
    val videos = media.videos.distinctBy { it.id }
    if (videos.size < 2 || videos.none { it.id == currentId }) return emptyList()
    val numbered = orderedSeasons(videos)
    return (numbered + listOf(null)).mapNotNull { season ->
        val episodes = videos.filter { it.season == season }
            .sortedWith(compareBy<VideoInfo>({ it.episode ?: Int.MAX_VALUE }, { it.released.orEmpty() }))
        if (episodes.isEmpty()) return@mapNotNull null
        PlayerSeason(season, season?.let(::seasonLabel) ?: if (numbered.isEmpty()) "Episodes" else "Other", episodes.map { video ->
            val label = listOfNotNull(video.episode?.let { "E$it" }, video.title.takeIf(String::isNotBlank)).joinToString(" · ")
            val release = video.released?.let { raw ->
                runCatching { Instant.parse(raw) }.getOrNull()
                    ?: runCatching { LocalDate.parse(raw).atStartOfDay().toInstant(ZoneOffset.UTC) }.getOrNull()
            }
            PlayerEpisode(video.id, label.ifEmpty { "Episode" }, video.id == currentId, video.watched, release?.isAfter(now) == true,
                number = video.episode, title = video.title.trim(), thumbnail = video.thumbnail ?: media.background ?: media.poster,
                overview = video.overview?.trim()?.takeIf { it.isNotEmpty() }, airDate = formatAirDate(video.released, now, locale))
        })
    }
}

/**
 * The season of the playing episode in episode order. Empty when the title is not a series, the playing video is
 * unknown, or it is the season's only video.
 */
internal fun seasonEpisodes(media: MediaItem?, currentId: String?, now: Instant = Instant.now()): List<PlayerEpisode> =
    playerSeasons(media, currentId, now).firstOrNull { it.current }?.episodes?.takeIf { it.size >= 2 }.orEmpty()

/** What a picker row is called: "3. Title", "Episode 3" when the episode has no title of its own, or the bare title. */
internal fun PlayerEpisode.heading(): String = when {
    number != null && title.isNotEmpty() && !title.equals("Episode $number", ignoreCase = true) -> "$number. $title"
    number != null -> "Episode $number"
    else -> title.ifEmpty { "Episode" }
}

/** Season numbers for the chip row: regular seasons ascending, then Season 0 ("Specials") last. */
internal fun orderedSeasons(videos: List<VideoInfo>): List<Int> =
    videos.mapNotNull { it.season }.distinct().sortedWith(compareBy<Int> { it <= 0 }.thenBy { it })

internal fun seasonLabel(season: Int): String = if (season <= 0) "Specials" else "Season $season"

private fun parseReleaseDate(raw: String): LocalDate? =
    runCatching { Instant.parse(raw).atOffset(ZoneOffset.UTC).toLocalDate() }.getOrNull()
        ?: runCatching { LocalDate.parse(raw.take(10)) }.getOrNull()

/** "Mar 2, 2019" for aired episodes, "Premieres Mar 2, 2019" for future ones. Null when the date is unusable. */
internal fun formatAirDate(raw: String?, now: Instant = Instant.now(), locale: java.util.Locale = java.util.Locale.getDefault()): String? {
    val date = raw?.trim()?.takeIf { it.isNotEmpty() }?.let(::parseReleaseDate) ?: return null
    val text = date.format(java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM).withLocale(locale))
    return if (date.isAfter(now.atOffset(ZoneOffset.UTC).toLocalDate())) "Premieres $text" else text
}

/**
 * The episode a viewer with no progress should start with: the first regular episode in season/episode order,
 * or the first listed video when the show has no numbering. Specials (season 0) only count as a last resort.
 */
internal fun firstEpisode(media: MediaItem?): VideoInfo? {
    val videos = media?.videos?.distinctBy { it.id }.orEmpty()
    if (videos.isEmpty()) return null
    val numbered = videos.filter { (it.season ?: 1) > 0 }
        .sortedWith(compareBy<VideoInfo>({ it.season ?: 1 }, { it.episode ?: Int.MAX_VALUE }))
    return numbered.firstOrNull() ?: videos.first()
}

/** "Play S1 · E1" for numbered episodes, plain "Play" otherwise. */
internal fun playEpisodeLabel(video: VideoInfo?): String {
    if (video == null) return "Play"
    val tag = listOfNotNull(video.season?.takeIf { it > 0 }?.let { "S$it" }, video.episode?.let { "E$it" }).joinToString(" · ")
    return if (tag.isEmpty()) "Play" else "Play $tag"
}

/**
 * How long a settled load with no title is held as a skeleton before it is declared a failure when the core
 * reported no explicit error. The core clears its loading flag a frame or two before the title lands.
 */
internal const val DetailsFailureGraceMs = 1_500L

/** Failure UI only for a settled load that either carries an explicit DETAILS error or outlived the grace period. */
internal fun showDetailsFailure(hasMedia: Boolean, loading: Boolean, explicitError: Boolean, graceElapsed: Boolean) =
    !hasMedia && !loading && (explicitError || graceElapsed)
