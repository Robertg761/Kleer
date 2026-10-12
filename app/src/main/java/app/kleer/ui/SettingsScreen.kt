package app.kleer.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp

@Composable internal fun SettingsScreen(onAddons: () -> Unit, onImports: () -> Unit,
    restoreManageAddons: Boolean = false, onFocusRestored: () -> Unit = {}) {
    val listState = rememberLazyListState()
    val addonsFocus = remember { FocusRequester() }
    LaunchedEffect(restoreManageAddons) {
        if (restoreManageAddons) {
            listState.scrollToItem(4)
            withFrameNanos { }
            addonsFocus.requestFocus()
            onFocusRestored()
        }
    }
    LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        item { CinemaText("Settings & about", heading = true) }
        item { CinemaText("Private, on this device", heading = true); CinemaText("Your addons, saved titles and playback progress are stored locally. Account sync is not available in this build.", muted = true) }
        item { CinemaText("Playback", heading = true); CinemaText("Direct HTTP(S) and torrent video use the device player. Audio and subtitle tracks are selected during playback. External-player and casting support are not available in this build.", muted = true) }
        item { CinemaText("Your files", heading = true); CinemaAction("Open torrent", onClick = onImports) }
        item { CinemaText("Addons", heading = true); CinemaText("Manage catalog and source providers, their order and configuration.", muted = true); CinemaAction("Manage addons", Modifier.focusRequester(addonsFocus), onClick = onAddons) }
        item { CinemaText("Kleer · 0.1.0", muted = true) }
    }
}

