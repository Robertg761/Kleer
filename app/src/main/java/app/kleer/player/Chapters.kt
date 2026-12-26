package app.kleer.player

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.Modifier
import app.kleer.playback.Chapter
import app.kleer.playback.formatPlaybackTime

internal const val CHAPTERS = "Chapters"
internal val ChapterIcon: ImageVector get() = Icons.AutoMirrored.Filled.List

/** The chapter's own name, or "Chapter N" when the file gives none worth showing. */
internal fun chapterTitle(chapters: List<Chapter>, index: Int): String =
    chapters.getOrNull(index)?.title ?: "Chapter ${index + 1}"

/** The chapter playing at [positionMs]: the last one that started at or before it (the first before the first mark). */
internal fun currentChapterIndex(chapters: List<Chapter>, positionMs: Long): Int {
    if (chapters.isEmpty()) return -1
    val after = chapters.indexOfFirst { it.startMs > positionMs }
    return when (after) { -1 -> chapters.lastIndex; 0 -> 0; else -> after - 1 }
}

/** What the seek bubble says while seeking: the time, and the chapter's name when the file has chapters. */
internal fun seekBubbleText(chapters: List<Chapter>, positionMs: Long): String {
    val time = formatPlaybackTime(positionMs)
    if (chapters.isEmpty()) return time
    return "$time · ${chapterTitle(chapters, currentChapterIndex(chapters, positionMs))}"
}

/** Where the bar draws its marks: the start of every chapter after the first, as a fraction of [durationMs]. */
internal fun chapterMarks(chapters: List<Chapter>, durationMs: Long?): FloatArray {
    if (durationMs == null || durationMs <= 0 || chapters.size < 2) return FloatArray(0)
    return chapters.filter { it.startMs in 1 until durationMs }.map { (it.startMs.toDouble() / durationMs).toFloat() }.toFloatArray()
}

/**
 * The Chapters page of the player's menu: every chapter with its start time, the playing one marked and focused first.
 * Choosing one seeks there like any seek the viewer makes.
 */
@Composable
internal fun ChapterChoices(chapters: List<Chapter>, positionMs: Long, canSeek: Boolean, focusCurrent: (Boolean) -> Modifier,
    onChoose: (Long) -> Unit) {
    val current = currentChapterIndex(chapters, positionMs)
    chapters.forEachIndexed { index, chapter ->
        PanelRow(chapterTitle(chapters, index), { onChoose(chapter.startMs) }, focusCurrent(index == current),
            selected = index == current, enabled = canSeek, supporting = formatPlaybackTime(chapter.startMs))
    }
}
