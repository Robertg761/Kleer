package app.kleer.features

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.datastore.preferences.core.booleanPreferencesKey
import app.kleer.core.LibraryEntry
import app.kleer.settings.collectAsState
import app.kleer.settings.profileKeyName
import app.kleer.ui.CinemaChip

/** The Library's "Unwatched" view filter, per profile on this device. Independent of "Hide watched titles". */
internal fun libraryUnwatchedKey(profile: String) = booleanPreferencesKey(profileKeyName(profile, "library_unwatched"))

/** A remembered on/off choice and how to change it. */
internal class LibraryToggle(val on: Boolean, val set: (Boolean) -> Unit)

/** The "Unwatched" filter of the profile watching now; outside the shell (a screen shown alone) only for the visit. */
@Composable internal fun rememberLibraryUnwatched(): LibraryToggle {
    val host = LocalFeatureHost.current
    if (host == null) {
        var on by rememberSaveable { mutableStateOf(false) }
        return LibraryToggle(on) { on = it }
    }
    val profile = host.env.rememberProfileId()
    val on by host.settings.collectAsState(libraryUnwatchedKey(profile), false)
    return LibraryToggle(on) { host.settings.set(libraryUnwatchedKey(profile), it) }
}

/** [titles] without the finished ones when [unwatched] is on. */
internal fun libraryUnwatchedView(titles: List<LibraryEntry>, unwatched: Boolean): List<LibraryEntry> =
    if (unwatched) titles.filterNot(WatchedTitles::isFinished) else titles

/** The chip, beside the Library's type chips. */
@Composable internal fun LibraryUnwatchedChip(toggle: LibraryToggle, modifier: Modifier = Modifier) =
    CinemaChip("Unwatched", toggle.on, { toggle.set(!toggle.on) }, modifier)
