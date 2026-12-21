package app.kleer.browse

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import app.kleer.core.*
import app.kleer.features.*
import app.kleer.features.kids.KidsGate
import app.kleer.settings.collectAsState
import app.kleer.ui.*
import kotlinx.coroutines.launch

@Composable internal fun PosterActions(media: MediaItem, details: () -> Unit): (() -> Unit)? {
    val host = LocalFeatureHost.current ?: return null
    var open by remember(media.type, media.id) { mutableStateOf(false) }
    val entry = host.state().library.firstOrNull { it.type == media.type && it.id == media.id }
    val video = entry?.takeIf { it.canResume }?.videoId ?: if (media.type == "movie") media.id else media.videos.firstOrNull()?.id
    fun play() {
        if (video == null) details() else host.play(media.type, media.id, video)
    }
    if (open) {
        val first = remember { FocusRequester() }
        CinemaSheet(media.name, { open = false }, first) { dismiss ->
            if (video != null) SheetRow(if (entry?.canResume == true) "Resume" else "Play",
                { dismiss(); play() }, Modifier.focusRequester(first))
            SheetRow("Details", { dismiss(); details() }, if (video == null) Modifier.focusRequester(first) else Modifier)
            SheetRow(if (entry?.inLibrary == true) "Remove from library" else "Save to library", {
                dismiss()
                host.model.setLibrary(media.type, media.id, entry?.inLibrary != true)
            })
            SheetRow(if (entry?.watched == true) "Mark unwatched" else "Mark watched", {
                dismiss()
                host.model.setWatched(media.type, media.id, entry?.watched != true)
            })
        }
    }
    return {
        if (!KidsGate.refuses(media.type, media.id)) when (if (host.television) host.settings.get(Comfort.shortcut) else null) {
            "Play" -> play()
            "Details" -> details()
            else -> open = true
        }
    }
}

internal fun recentProgress(library: List<LibraryEntry>, tidy: Boolean, now: Long) =
    library.filter { it.canResume && (!tidy || it.modifiedAt <= 0 || now - it.modifiedAt <= 90L * 86400000) }
        .sortedByDescending { it.modifiedAt }

/** Bounded local suggestions. Remote catalog results keep their own ranking. */
internal fun similarTitle(query: String, title: String): Boolean {
    fun fold(text: String) = java.text.Normalizer.normalize(text.take(100), java.text.Normalizer.Form.NFD)
        .lowercase().filter { it.isLetterOrDigit() }
    val a = fold(query)
    val b = fold(title)
    if (a.length < 3) return false
    if (a in b) return true
    val limit = if (a.length >= 8) 2 else 1
    if (kotlin.math.abs(a.length - b.length) > limit) return false
    val row = IntArray(b.length + 1) { it }
    for (i in a.indices) {
        var diagonal = row[0]
        row[0] = i + 1
        for (j in b.indices) {
            val old = row[j+1]
            row[j+1] = minOf(old + 1, row[j] + 1, diagonal + if (a[i] == b[j]) 0 else 1)
            diagonal = old
        }
    }
    return row.last() <= limit
}

@Composable internal fun shelfName(row: CatalogRow): String? {
    val env = LocalFeatureHost.current?.env ?: return null
    return env.settings.collectAsState(Comfort.label(env.rememberProfileId(), HomeRowLayout.idOf(row)), "").value.ifBlank { null }
}

@Composable internal fun rememberShelfNavigation(items: List<MediaItem>, tv: Boolean,
    list: androidx.compose.foundation.lazy.LazyListState, more: Boolean): (MediaItem?) -> Modifier {
    if (!tv) return { Modifier }
    val wrap = preference(Comfort.wrap)
    val scope = rememberCoroutineScope()
    val targets = remember(items) { items.associateWith { FocusRequester() } }
    val pending = remember(items) { arrayOfNulls<kotlinx.coroutines.Job>(1) }
    return { item ->
        (if (item == null) Modifier else Modifier.focusRequester(targets.getValue(item))).onPreviewKeyEvent { event ->
            val direction = when (event.key) { Key.DirectionRight -> 1; Key.DirectionLeft -> -1; else -> 0 }
            if (direction == 0 || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            val repeat = event.nativeKeyEvent.repeatCount
            val index = if (item == null) items.size else items.indexOf(item)
            val next = when {
                index == (if (more) items.size else items.lastIndex) && direction > 0 && wrap && repeat == 0 -> 0
                repeat >= 6 && index + direction in items.indices ->
                    (index + direction * if (repeat >= 16) 5 else 3).coerceIn(items.indices)
                else -> return@onPreviewKeyEvent false
            }
            if (pending[0]?.isActive != true) pending[0] = scope.launch {
                if (list.layoutInfo.visibleItemsInfo.none { it.index == next }) list.scrollToItem(next)
                withFrameNanos { }
                runCatching { targets.getValue(items[next]).requestFocus() }
            }
            true
        }
    }
}
