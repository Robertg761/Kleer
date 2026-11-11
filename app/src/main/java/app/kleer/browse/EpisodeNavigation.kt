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

/** One row of the in-player episode list. */
data class PlayerEpisode(val id: String, val label: String, val current: Boolean, val watched: Boolean, val upcoming: Boolean)

/**
 * The season of the playing episode in episode order, for switching episodes without leaving the player.
 * Empty when the title is not a series, the playing video is unknown, or it is the season's only video.
 */
internal fun seasonEpisodes(media: MediaItem?, currentId: String?, now: Instant = Instant.now()): List<PlayerEpisode> {
    if (media?.type != "series" || currentId == null) return emptyList()
    val current = media.videos.firstOrNull { it.id == currentId } ?: return emptyList()
    val season = media.videos.filter { it.season == current.season }.distinctBy { it.id }
        .sortedWith(compareBy<VideoInfo>({ it.episode ?: Int.MAX_VALUE }, { it.released.orEmpty() }))
    if (season.size < 2) return emptyList()
    return season.map { video ->
        val label = listOfNotNull(video.episode?.let { "E$it" }, video.title.takeIf(String::isNotBlank)).joinToString(" · ")
        val release = video.released?.let { raw ->
            runCatching { Instant.parse(raw) }.getOrNull()
                ?: runCatching { LocalDate.parse(raw).atStartOfDay().toInstant(ZoneOffset.UTC) }.getOrNull()
        }
        PlayerEpisode(video.id, label.ifEmpty { "Episode" }, video.id == currentId, video.watched, release?.isAfter(now) == true)
    }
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
