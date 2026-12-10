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

A module overrides only what it adds. Anything left alone draws nothing, changes nothing and costs nothing.

```kotlin
internal object HomeFeatures : FeatureModule {
    override val settings: List<SettingsSlot> = listOf(BrowsingSettings)     // cards in Settings, in list order
    override val panes: List<FeaturePane> = listOf(ListPage)                  // full-screen pages
    override val filters: List<ContentFilter> = listOf(HideWatched)           // hide titles from browse lists
    override val homeRows: List<HomeRowsTransform> = listOf(MyListsRows)      // add, remove, reorder Home rows
    override val titleActions: List<TitleAction> = listOf(TrailerAction)      // buttons on a title page
    override val episodeActions: List<EpisodeAction> = listOf(DownloadEpisode) // lines in an episode's hold sheet
    override fun onStart(env: FeatureStartEnv) { /* once per process */ }
}
```

## What every env gives you (`FeatureEnv`)

- `television`, `core`, `playback` (`PlaybackController`)
- `settings` (`AppSettings`, below) and `secrets` (`SecretStore`, below)
- `profileId` (now) and `profileIds()` (a flow; in a composable use `env.rememberProfileId()`)
- `openPane(id, argument = null)`: opens a page (below)
- `showMessage(text, undo = null)`: the app's usual toast at the bottom; with `undo` it offers Undo. It is cleared
  when the player shows and does not come back after.

`ContentFilterEnv` (filters and Home rows transforms) has `core`, `scope`, `settings`, `secrets`, `profileId()`,
`profileIds()`. `FeatureStartEnv` (`onStart`) has `context` (application), `core`, `playback`, `television`, `scope`,
`settings`, `secrets`, `profileId()`, `profileIds()` and `openPane(id, argument)` (through the inbox).

## Device settings (`app.kleer.settings.AppSettings`)

Device-only (never synced) key/value settings in `datastore/app.preferences_pb`. Playback preferences stay where they
are. Never put a token or key here: use `secrets`.

```kotlin
private val HideWatchedKey = booleanPreferencesKey("hide_watched")                  // a device-wide value
fun hideWatchedKey(profile: String) = booleanPreferencesKey(profileKeyName(profile, "hide_watched")) // per profile

env.settings.get(key)                   // T? now (null when unset, or stored with another type); reads one key, no copy
env.settings.get(key, false)            // with a default
env.settings.flow(key, false)           // Flow<T>: emits only after the file is read, then on a change of this key
env.settings.collectAsState(key, false) // State<T> in a composable
env.settings.set(key, true)             // null removes; memory changes at once, the file is written in the background
env.settings.awaitLoaded()              // suspends until the file has been read
env.settings.loaded                     // StateFlow<Boolean>
```

`get` answers the default until the file has been read (a few milliseconds after first use); `flow` does not emit
before then. Writes reach the file in the order of the `set` calls; changes made while a write runs go together in
one edit. A failed write keeps the value in memory for the rest of the run and is logged (class name only).
`currentProfileId(core)` is the profile watching now: its id when signed in, the main profile's id when none is chosen,
`"guest"` otherwise.

## Secrets (`app.kleer.features.SecretStore`)

For tokens and keys that must not sit in plain text (an access token, a service key). Encrypted with AES-GCM under an
Android Keystore key, through the core's own private storage (`CoreStorage`, never backed up), under names prefixed
`feature_secret_` so they never meet the core's own entries.

```kotlin
scope.launch {
    try {
        env.secrets.set("simkl-token", token)   // names: letters, digits, _ and -, at most 60; null removes
    } catch (e: IllegalStateException) {
        env.showMessage("Couldn't save your sign-in. Try again.") // on a page; never log the token
    }
    val token: String? = env.secrets.get("simkl-token") // null when unset or unreadable (sign in again)
}
```

Both are `suspend` (they move to the IO dispatcher). `set` throws `IllegalStateException` when it could not store.
Never log a secret. Tests: `SecretStore.inMemory()`, or `SecretStoreRuntime.install(SecretStore.inMemory())`.

## A Settings card

```kotlin
object BrowsingSettings : SettingsSlot {
    override val id = "browsing"                            // unique, letters and dashes
    @Composable override fun shows(env: SettingsSlotEnv) = true // false: no card, no heading, no gap, no focus stop
    @Composable override fun Content(env: SettingsSlotEnv) {
        val on by env.settings.collectAsState(hideWatchedKey(env.rememberProfileId()), false)
        SettingsCard("Browsing") {
            CinemaListRow("Hide watched titles", supporting = if (on) "On" else "Off", role = Role.Switch,
                trailing = { Switch(on, null) }, onClick = { env.settings.set(hideWatchedKey(env.profileId), !on) })
            CinemaListRow("My lists", env.opener("lists"), onClick = { env.openPane("lists") })
        }
    }
}
```

Cards appear after Playback and before Addons, module by module, each module's in list order. `SettingsCard` and
`ChoiceRow` are the same helpers the Playback card uses. A row that opens a page carries `env.opener(paneId)`: Back
from that page returns to Settings with TV focus on that row.

## A page, with an argument

```kotlin
object ListPage : FeaturePane {
    override val id = "lists"   // unique among all modules' pages: letters, digits and dashes
    @Composable override fun Content(env: FeaturePaneEnv) {
        val listId = env.argument ?: "watchlist"         // what openPane was given
        var focus by rememberSaveable { mutableStateOf("first") }
        FeaturePaneScaffold("My lists", env, subtitle = listId) {
            items(titlesOf(listId), key = { it.id }) { item ->
                CinemaButton(item.name, { env.openTitle(item.type, item.id) },
                    restorationFocus(item.id, { focus }) { focus = it })
            }
        }
    }
}
// elsewhere: env.openPane("lists", "watchlist")
```

`FeaturePaneEnv` adds `argument` (`String?`), `model` (`BrowseViewModel`), `state` (`BrowseUiState`, observed),
`back()`, `openTitle(type, id)` and `play(type, metaId, videoId)` (the same quick play as a Home card).

The shell shows a page as the pane `feature:<id>[?<argument>][#<visit>]`, full screen like Open torrent: no TV rail,
no phone tab bar, the phone's top inset applied, system Back handled. The argument rides in the route, so it survives
process death: keep it short (an id, not a payload). Saved state (`rememberSaveable`, list scroll) is kept per page
and argument; the same page opened again deeper in the trail (A, a title, A again) is its own visit with its own
saved state. A page left by Back has its saved state dropped. From content inside a section (a Home row, the Library) open a page with
`LocalFeatureHost.current?.env?.openPane(id, argument)`.

`openPane` does nothing when:
- no module has that id;
- the player, "finding a source" or "Who's watching?" shows (use the inbox below to open one later);
- that page with that argument is the one showing already.

A page whose module is gone (state restored from an older build) falls back to the root, in whatever section was
showing.

Back and focus:
- From a page, Back returns to where it was opened: Settings (TV focus on the `opener` row), a section's content (its
  usual focus memory, as after a title page), a title page (on the button that opened it, also when that title was
  still loading), or another page.
- A title opened with `openTitle` returns to the page on Back. A cast name pressed on that title searches the person;
  Back returns to the title, Back again to the page, and Back again to where the page was opened.
- Playback started with `play` returns to the page on Back. If it ends on the sources page (nothing to start, or the
  player failed), that page's button says "Back" and returns to the page.

## Outside entry (`FeatureInbox`) and `onStart`

`onStart(env)` runs once per process, on the main thread, the first time the shell shows (the core is ready then).
Start long-lived work in `env.scope` (main dispatcher, supervisor job, never cancelled). Keep it quick.
An `onStart` that throws is logged (class name only) and skipped, and work in `env.scope` that throws is logged and
ends there: neither stops the app or the other modules. Still catch your own failures: a module whose work ended this
way stays stopped until the next start.

```kotlin
override fun onStart(env: FeatureStartEnv) {
    env.scope.launch { env.playback.state.map { it.phase }.distinctUntilChanged().collect { phase -> scrobble(phase) } }
}
// a notification tap, a finished download, a message from another device (any thread):
FeatureInbox.open("downloads", episodeId)
```

The shell takes the request when it shows. While the player, "finding a source", the sources page or "Who's
watching?" shows, or no shell is showing, the request waits and is taken as soon as the shell is on something it may
leave; only the newest waiting request is kept. A request is good for a minute: one still waiting after that is
dropped, so a request made while Kleer was in the background does not open much later. Pass
`FeatureInbox.open(id, argument, goodForMillis = ...)` for another limit (`Long.MAX_VALUE`: no limit), and
`FeatureInbox.clear()` withdraws the waiting request. A request for an unknown page is dropped when taken.

## A browse filter

Hides titles from Home rows and the hero, catalog and genre pages, Search results and More like this. Never from the
Library or Continue watching. A filter that should leave Search alone (its results and its trending suggestions)
says `override val appliesToSearch = false`; the default is true, and a safety filter (a kids limit) keeps it.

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

`create` runs once per browse model; `env.scope` lives as long as it. Keep state in the object `create` returns (not
in a shared `object`: a second browse model would share it). While `active` is false, `hides` is never asked and every
list is the core's own. Emit `changes` freely: the browse model waits 50 ms after a change before re-filtering and merges
whatever arrives meanwhile, so 200 ratings arriving one by one cause at most about 20 re-filters a second, however
they are spread (in tests under `Dispatchers.Unconfined` a change is worked at once instead). On Home a row that had titles and has none left is left out; a row still loading or failed stays. On a
catalog page and in Search an emptied row stays (Search leaves out empty sections itself).

A safety filter (a kids limit) must start with `active = true` and hide what it is unsure of until its settings are
read: `env.scope.launch { env.settings.awaitLoaded(); ready = true; changed.emit(Unit) }`, with `hides` returning
true while `!ready`.

## Home rows (`HomeRowsTransform`)

Adds, removes and reorders Home's rows (not Search results, not a catalog's See all page). Applied before the
filters, in module order. Search's "trending" suggestions are drawn from Home's rows, so they see the result too.

```kotlin
object MyListsRows : HomeRowsTransform {
    override fun create(env: ContentFilterEnv): LiveHomeRows = object : LiveHomeRows {
        private val titles = MutableStateFlow<List<MediaItem>?>(null)       // null: still loading
        override val active = MutableStateFlow(false)
        override val changes: Flow<Unit> = titles.map { }
        init { env.scope.launch { titles.value = fetchWatchlist(); active.value = true } }
        override fun apply(rows: List<CatalogRow>): List<CatalogRow> {
            val mine = FeatureRows.row("watchlist", "Watchlist", "movie", titles.value.orEmpty(),
                loading = titles.value == null, seeAllPane = "lists", seeAllArgument = "watchlist")
            return listOf(mine) + rows.filterNot { it.key in hiddenKeys }       // keep the instances you pass through
        }
    }
}
```

`apply` runs on the main thread with memory only; return `rows` itself when nothing changes. While `active` is false
it is never called and Home's rows are the core's own. Rows from the core are matched by `CatalogRow.key`.

A row you insert is made with `FeatureRows.row(key, name, type, items, loading = false, error = null,
seeAllPane = null, seeAllArgument = null, feedsHero = false)`:
- `key` unique among every module's rows: start it with your feature's name, e.g. `history-because-<id>` (letters,
  digits, dashes). Its `CatalogRow.key` is `kleer-feature:<key>`, which keeps TV focus memory on its cards like any
  row. A later row whose key was already used (by any module, or the same row returned twice) is left out of Home.
- `items`: a title listed twice (same type and id) is kept once, where it first appears.
- `type` is `"movie"` or `"series"` (it words the heading like other rows).
- See all: none, unless `seeAllPane` names a page (opened with `seeAllArgument`).
- The billboard: an inserted row never fills it unless `feedsHero = true` (and it is the first row with titles).
- `loading` shows the usual loading shelf. Do not pass `error`: its Retry asks the core, which knows nothing of your
  row. A row with no titles that is not loading shows "No results in this catalog.": leave it out of the list instead.
- Each title in `items` is an ordinary `MediaItem` (`id`, `type`, `name`, `poster`, ...): opening it opens its title
  page through the addons as any card does.

## A title page button

```kotlin
object TrailerAction : TitleAction {
    override val key = "trailer"   // unique; keeps TV focus on the button when Back returns to the page
    override val placement = Placement.Everywhere   // or Placement.PhoneOnly, Placement.TelevisionOnly
    @Composable override fun button(target: TitleTarget, env: FeatureEnv): TitleButton? {
        val url = trailerOf(target.media) ?: return null   // null: no button for this title
        return TitleButton("Trailer", Icons.Default.PlayArrow, "Play the trailer of ${target.media.name}") { env.openPane("trailer", url) }
    }
}
```

`target.episode` is the episode Resume would continue, else the first one Play would start (null for a film).

Where buttons go:
- Phone: compact buttons after Save, Watched (and More), in module order; the row wraps (three module buttons fit
  in portrait and landscape).
- Television: the action row has room for one more pill. When the title is being resumed (More is there anyway), or
  when exactly one module button draws, the first module button is the row's last stop (Left/Right, Down to the
  page). When two or more draw and the title is not being resumed, all of them go into the More sheet (More is then
  offered though nothing resumes). Every further button is in More.
- A saved TV focus on a module button that no longer draws falls back to the primary action at once.

## An episode action

```kotlin
object DownloadEpisode : EpisodeAction {
    override val key = "download-episode"
    override val placement = Placement.PhoneOnly
    override fun action(series: MediaItem, episode: VideoInfo, env: FeatureEnv): EpisodeActionItem? =
        if (isDownloaded(episode.id)) null else EpisodeActionItem("Download episode") { startDownload(series, episode) }
}
```

`action` is not composable: read memory only. When no module offers an action for an episode, holding OK or a long
press on its row ticks Watched as before. When one does, it opens a sheet: "Mark watched" (or "Mark unwatched")
first, then the modules' lines in module order. The phone's tick button always ticks.

## Tests

Install test-only modules and put the app's back afterwards:

```kotlin
@Before fun install() { FeatureRegistry.installForTests(listOf(MyTestModule())); FeatureStarter.resetForTests() }
@After fun tearDown() { driver.close(); FeatureRegistry.installForTests(null); FeatureStarter.resetForTests() }
```

Drive the TV shell with `TvShellDriver` and `TvShellDriver.standInCore()` (see `TvFeatureSeamsTest`), a phone with
`PhoneShell` (see `PhoneFeatureSeamsTest`), settings with `AppSettings.inMemory()` or
`AppSettingsRuntime.install(AppSettings.inMemory())` (`install(null)` goes back to the file's one instance), secrets
with `SecretStore.inMemory()`. Test a filter or Home rows transform at the model: pass
`contentFilters = BrowseFilters(listOf(myLiveFilter), listOf(myLiveHomeRows))` to `BrowseViewModel`'s internal
constructor (see `BrowseFiltersTest`). Sheets (More, the episode sheet) are dialogs a Robolectric remote cannot drive:
test that they open and what their lines do. Add any new rendered test class to the end of the arm64 exclude list in
`app/build.gradle.kts`.
