# Feature seams

Each lane owns one module file in `app/src/main/java/app/kleer/features/` and adds new files beside it. Never edit
`FeatureModule.kt` (the interfaces and the registry list) or another lane's module.

| Lane | Module file |
| --- | --- |
| Sources | `SourcesFeatures.kt` |
| Home | `HomeFeatures.kt` |
| Library | `LibraryFeatures.kt` |
| Title page | `TitlePageFeatures.kt` |
| Account | `AccountFeatures.kt` |
| Platform | `PlatformFeatures.kt` |

A module overrides only what it adds. Anything left alone draws nothing and costs nothing.

```kotlin
internal object HomeFeatures : FeatureModule {
    override val settings: SettingsSlot = HideWatchedSettings        // one card in Settings
    override val panes: List<FeaturePane> = listOf(WatchlistPage)     // full-screen pages
    override val filters: List<ContentFilter> = listOf(HideWatched)   // hide titles from browse lists
    override val titleActions: List<TitleAction> = listOf(TrailerAction) // buttons on a title page
}
```

## What every env gives you (`FeatureEnv`)

`television`, `core`, `settings` (`AppSettings`), `profileId` (now) and `profileIds()` (a flow; in a composable use
`env.rememberProfileId()`), `playback` (`PlaybackController`), `openPane(id)`, and `showMessage(text, undo)` (the
app's usual toast at the bottom; with `undo` it offers Undo).

## Device settings (`app.kleer.settings.AppSettings`)

Device-only (never synced) key/value settings in `datastore/app.preferences_pb`. Playback preferences stay where they are.

```kotlin
private val HideWatchedKey = booleanPreferencesKey("hide_watched")                  // a device-wide value
fun hideWatchedKey(profile: String) = booleanPreferencesKey(profileKeyName(profile, "hide_watched")) // per profile

env.settings.get(key)                   // T? now (null when unset, or stored with another type)
env.settings.get(key, false)            // with a default
env.settings.flow(key, false)           // Flow<T>, emits on a change of this key
env.settings.collectAsState(key, false) // State<T> in a composable
env.settings.set(key, true)             // null removes; memory changes at once, the file is written in the background
```

Values are empty until the file has been read (`loaded`), a few milliseconds after first use. `currentProfileId(core)`
is the profile watching now: its id when signed in, the main profile's id when none is chosen, `"guest"` otherwise.

## A Settings card

```kotlin
object HideWatchedSettings : SettingsSlot {
    override val id = "hide-watched"                        // unique, letters and dashes
    @Composable override fun shows(env: SettingsSlotEnv) = true // false: no card, no heading, no gap, no focus stop
    @Composable override fun Content(env: SettingsSlotEnv) {
        val on by env.settings.collectAsState(hideWatchedKey(env.rememberProfileId()), false)
        SettingsCard("Browsing") {
            CinemaListRow("Hide watched titles", supporting = if (on) "On" else "Off", role = Role.Switch,
                trailing = { Switch(on, null) }, onClick = { env.settings.set(hideWatchedKey(env.profileId), !on) })
            CinemaListRow("Watchlist", env.opener("watchlist"), onClick = { env.openPane("watchlist") })
        }
    }
}
```

Cards appear after Playback and before Addons, in module order. `SettingsCard` and `ChoiceRow` are the same helpers
the Playback card uses. A row that opens a page carries `env.opener(paneId)`: Back from that page returns to Settings
with TV focus on that row.

## A page

```kotlin
object WatchlistPage : FeaturePane {
    override val id = "watchlist"   // unique among all modules' pages
    @Composable override fun Content(env: FeaturePaneEnv) {
        var focus by rememberSaveable { mutableStateOf("first") }
        FeaturePaneScaffold("Watchlist", env, subtitle = "Titles saved for later") {
            items(titles, key = { it.id }) { item ->
                CinemaButton(item.name, { env.openTitle(item.type, item.id) },
                    restorationFocus(item.id, { focus }) { focus = it })
            }
        }
    }
}
```

`FeaturePaneEnv` adds `model` (`BrowseViewModel`), `state` (`BrowseUiState`, observed), `back()`,
`openTitle(type, id)` and `play(type, metaId, videoId)` (the same quick play as a Home card).

The shell shows a page as the pane `feature:<id>`, full screen like Open torrent: no TV rail, no phone tab bar, the
phone's top inset applied, system Back handled. Open one from anywhere with `env.openPane(id)`; from content inside a
section (a Home row, the Library), use `LocalFeatureHost.current?.env?.openPane(id)`. An unknown id does nothing;
a page whose module is gone (state restored from an older build) falls back to Home.

Back and focus:
- From a page, Back returns to where it was opened: Settings (TV focus on the `opener` row), a section's content (its
  usual focus memory, as after a title page), a title page (on the button that opened it), or another page.
- A title opened with `openTitle` returns to the page on Back. The page's saved state (`rememberSaveable`, its list
  scroll) is kept; keep TV focus with a saved key and `restorationFocus`, as above. A fresh visit starts over.
- Playback started with `play` returns to the page on Back.

## A browse filter

Hides titles from Home rows and the hero, catalog and genre pages, Search results and More like this. Never from the
Library or Continue watching.

```kotlin
object HideWatched : ContentFilter {
    override fun create(env: ContentFilterEnv): LiveContentFilter = object : LiveContentFilter {
        private val watched = MutableStateFlow(emptySet<String>())
        override val active = MutableStateFlow(false)
        override val changes: Flow<Unit> = watched.map { }   // the answers changed while active
        init {
            env.scope.launch { env.profileIds().flatMapLatest { env.settings.flow(hideWatchedKey(it), false) }.collect { active.value = it } }
            env.scope.launch { env.core.state.map { s -> s.library.filter { it.watched }.map { it.id }.toSet() }.distinctUntilChanged().collect { watched.value = it } }
        }
        override fun hides(item: MediaItem) = item.id in watched.value   // main thread, per title: memory only
    }
}
```

`create` runs once per browse model; `env.scope` lives as long as it. While `active` is false, `hides` is never asked
and every list is the core's own. A row that loses every title is an ordinary empty row.

## A title page button

```kotlin
object TrailerAction : TitleAction {
    override val key = "trailer"   // unique; keeps TV focus on the button when Back returns to the page
    @Composable override fun button(target: TitleTarget, env: FeatureEnv): TitleButton? {
        val url = trailerOf(target.media) ?: return null   // null: no button for this title
        return TitleButton("Trailer", Icons.Default.PlayArrow, "Play the trailer of ${target.media.name}") { env.openPane("trailer") }
    }
}
```

Buttons come after Save, Watched and More, in module order: TV pills in the action row (Left/Right between them,
Down to the page), compact buttons on a phone. `target.episode` is the episode Resume would continue, else the first
one Play would start (null for a film). There is no per-episode seam: an episode row's hold or long press toggles
Watched directly and has no menu to add to.

## Tests

Install test-only modules and put the app's back afterwards:

```kotlin
@Before fun install() = FeatureRegistry.installForTests(listOf(MyTestModule()))
@After fun tearDown() { driver.close(); FeatureRegistry.installForTests(null) }
```

Drive the TV shell with `TvShellDriver` and `TvShellDriver.standInCore()` (see `TvFeatureSeamsTest`), a phone with
`PhoneShell` (see `PhoneFeatureSeamsTest`), and settings with `AppSettings.inMemory()` or
`AppSettingsRuntime.install(AppSettings.inMemory())`. Test a filter at the model: pass
`contentFilters = BrowseFilters(listOf(myLiveFilter))` to `BrowseViewModel`'s internal constructor (see
`BrowseFiltersTest`). Add any new rendered test class to the end of the arm64 exclude list in `app/build.gradle.kts`.
