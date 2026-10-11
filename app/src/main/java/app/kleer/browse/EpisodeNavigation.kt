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
