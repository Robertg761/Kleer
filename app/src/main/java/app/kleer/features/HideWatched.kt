package app.kleer.features

import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.semantics.Role
import androidx.datastore.preferences.core.booleanPreferencesKey
import app.kleer.core.LibraryEntry
import app.kleer.core.MediaItem
import app.kleer.settings.collectAsState
import app.kleer.settings.profileKeyName
import app.kleer.ui.CinemaListRow
import app.kleer.ui.KleerIcons
import app.kleer.ui.SettingsCard
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** "Hide watched titles", per profile, off unless chosen. */
internal fun hideWatchedKey(profile: String) = booleanPreferencesKey(profileKeyName(profile, "hide_watched"))

/** Drops finished titles ([WatchedTitles]) from Home rows and catalog pages while the profile's switch is on. */
internal object HideWatchedTitles : ContentFilter {
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun create(env: ContentFilterEnv): LiveContentFilter = HideWatchedFilter(env.scope,
        env.profileIds().flatMapLatest { env.settings.flow(hideWatchedKey(it), false) },
        env.core.state.map { it.library }, SeriesNews.changes)
}

/**
 * The filter at work. [switch] is the profile's setting as it changes; [library] the core's library (every profile
 * switch brings the new profile's). While the switch is off nothing is read or worked out. While on, the finished set
 * is rebuilt on [work] only when the library list itself changes, and [changes] fires only when the set does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class HideWatchedFilter(scope: CoroutineScope, switch: Flow<Boolean>, library: Flow<List<LibraryEntry>>,
    seriesNews: Flow<Int> = flowOf(0), work: CoroutineDispatcher = Dispatchers.Default) : LiveContentFilter {
    private val finished = MutableStateFlow(emptySet<String>())
    override val active = MutableStateFlow(false)
    override val changes: Flow<Unit> = finished.drop(1).map { }
    /** Search (results and trending suggestions) still finds a finished title. */
    override val appliesToSearch: Boolean get() = false

    /** The finished titles' ids now (empty while the switch is off). */
    val finishedIds: Set<String> get() = finished.value

    init {
        scope.launch {
            switch.distinctUntilChanged().flatMapLatest { on ->
                if (!on) flowOf(false to emptySet())
                // The projection keeps the same list instance while the library is unchanged.
                else combine(library.distinctUntilChanged { a, b -> a === b }, seriesNews) { list, _ -> list }
                    .map { true to WatchedTitles.finishedIds(it) }.flowOn(work)
            }.collect { (on, ids) ->
                // The set first, so the switch turning on never shows a list worked against the last profile's set.
                finished.value = ids
                active.value = on
            }
        }
    }

    override fun hides(item: MediaItem): Boolean = item.id in finished.value
}

/** Settings: the "Browsing" card with the switch. */
internal object BrowsingSettings : SettingsSlot {
    override val id = "browsing"
    @Composable override fun Content(env: SettingsSlotEnv) {
        val profile = env.rememberProfileId()
        val on by env.settings.collectAsState(hideWatchedKey(profile), false)
        SettingsCard("Browsing", footer = "For this profile. Your Library and Continue watching still show everything.") {
            CinemaListRow("Hide watched titles", supporting = if (on) "Films you have watched, and series you are caught up on, are left out of Home and catalogs" else "Off",
                icon = KleerIcons.VisibilityOff, role = Role.Switch, trailing = { Switch(on, null) },
                onClick = { env.settings.set(hideWatchedKey(profile), !on) })
            // Moves into the shared Service keys card when the lanes are joined.
            val saved by produceState<String?>(null) { value = RealDebridKey.normalize(env.secrets.get(RealDebridKey.SECRET)) }
            // The key is the phone's or TV's, not the profile's: a profile without Real-Debrid (kids) cannot change it.
            if (RealDebridSection.allowed(profile)) CinemaListRow("Real-Debrid key", env.opener(RealDebridKeyPane.id),
                supporting = saved?.let { RealDebridKey.masked(it) } ?: "For Your Real-Debrid files, when Comet isn't set up",
                onClick = { env.openPane(RealDebridKeyPane.id) })
            DownloadOverMobileRow(env)
        }
    }
}
