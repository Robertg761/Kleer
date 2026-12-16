package app.kleer.browse

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.kleer.playback.formatPlaybackTime
import app.kleer.ui.*

@Composable fun LibraryScreen(state: BrowseUiState, model: BrowseViewModel, onOpen: (String, String) -> Unit) {
    var focus by rememberSaveable { mutableStateOf("") }
    val saved = state.library.filter { it.inLibrary }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        item { CinemaText("Your library", heading = true); CinemaText("Saved here, ready when you are", muted = true) }
        if (saved.isEmpty()) item { CinemaText("Save a title from its details to find it here.", muted = true) }
        itemsIndexed(saved, key = { index, it -> "${it.type}:${it.id}:$index" }) { _, entry ->
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CinemaAction(entry.name, restorationFocus("${entry.type}:${entry.id}", focus) { focus = it }) { onOpen(entry.type, entry.id) }
                CinemaText(if (entry.watched) "Watched" else if (entry.positionMs > 0) "Continue from ${formatPlaybackTime(entry.positionMs)}" else entry.type, muted = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CinemaAction(if (entry.watched) "Mark unwatched" else "Mark watched") { model.setWatched(entry.type, entry.id, !entry.watched) }
                    CinemaAction("Remove") { model.setLibrary(entry.type, entry.id, false) }
                }
            }
        }
    }
}
