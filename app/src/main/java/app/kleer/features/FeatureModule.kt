package app.kleer.features

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import app.kleer.browse.BrowseUiState
import app.kleer.browse.BrowseViewModel
import app.kleer.core.CatalogRow
import app.kleer.core.CoreFacade
import app.kleer.core.MediaItem
import app.kleer.core.VideoInfo
import app.kleer.playback.PlaybackController
import app.kleer.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

/**
 * What one lane adds to the app. Each lane owns one module file (an `object` listed in [FeatureModules]) and overrides
 * only what it contributes; everything left alone adds nothing and costs nothing. See docs/feature-seams.md.
 */
internal interface FeatureModule {
    /** Cards in Settings, after Playback and before Addons, in list order. */
    val settings: List<SettingsSlot> get() = emptyList()
    /** Full-screen pages, opened by id with [FeatureEnv.openPane]. */
    val panes: List<FeaturePane> get() = emptyList()
    /** Hide titles from browse lists (Home rows and hero, catalog pages, Search, More like this). */
    val filters: List<ContentFilter> get() = emptyList()
    /** Add, remove and reorder Home's rows (Home only: not Search, not a catalog's See all page). */
    val homeRows: List<HomeRowsTransform> get() = emptyList()
    /** Extra buttons on a title page's action row. */
    val titleActions: List<TitleAction> get() = emptyList()
    /** Actions for one episode row of a series (held or long-pressed). */
    val episodeActions: List<EpisodeAction> get() = emptyList()
    /**
     * Called once per process, when the app's core is ready (the first time the shell is shown), on the main thread.
     * Start long-lived work in [FeatureStartEnv.scope]. Keep it quick: it runs before the first frame of Home.
     */
    fun onStart(env: FeatureStartEnv) {}
}

/** Every module, in the order their Settings cards and title buttons appear. Lanes never edit this list. */
internal val FeatureModules: List<FeatureModule> =
    listOf(SourcesFeatures, HomeFeatures, LibraryFeatures, TitlePageFeatures, AccountFeatures, PlatformFeatures)

// ---- what every feature surface can reach ----

/** What a Settings card, a page, a title button and an episode action can all reach. */
internal interface FeatureEnv {
    val television: Boolean
    val core: CoreFacade
    /** This device's settings (created on first use). */
    val settings: AppSettings
    /** Tokens and keys that must not sit in plain text (created on first use). */
    val secrets: SecretStore
    /** The profile watching now (see `currentProfileId`). Not observed: use [profileIds] or `rememberProfileId()`. */
    val profileId: String
    /** [profileId] as it changes. */
    fun profileIds(): Flow<String>
    val playback: PlaybackController
    /**
     * Opens one of the feature pages by its [FeaturePane.id], with an optional [argument] the page reads as
     * [FeaturePaneEnv.argument] (kept across process death: keep it short, an id not a payload). Back returns here.
     * Does nothing for an unknown id, while the player, "finding a source" or "Who's watching?" shows, and when that
     * page with that argument is already the one showing.
     */
    fun openPane(id: String, argument: String? = null)
    /** A short message at the bottom of the screen, the app's usual toast; with [undo], it offers Undo. */
    fun showMessage(text: String, undo: (() -> Unit)? = null)
}

/** Where a device a feature runs on is: phones only, televisions only, or both. */
internal enum class Placement { Everywhere, PhoneOnly, TelevisionOnly;
    fun shows(television: Boolean) = when (this) { Everywhere -> true; PhoneOnly -> !television; TelevisionOnly -> television }
}

// ---- process lifetime ----

/** What [FeatureModule.onStart] gets. Everything here lives as long as the process. */
internal class FeatureStartEnv(
    /** The application context (never an activity). */
    val context: Context,
    val core: CoreFacade,
    val playback: PlaybackController,
    val television: Boolean,
    /** Lives as long as the process; work here survives the activity. Main dispatcher, supervisor job. */
    val scope: CoroutineScope,
) {
    /** This device's settings. */
    val settings: AppSettings by lazy { app.kleer.settings.AppSettingsRuntime.get(context) }
    /** Tokens and keys that must not sit in plain text. */
    val secrets: SecretStore by lazy { SecretStoreRuntime.get(context) }
    fun profileId(): String = app.kleer.settings.currentProfileId(core)
    fun profileIds(): Flow<String> = app.kleer.settings.profileIdFlow(core)
    /** Asks the shell to open a page; see [FeatureInbox]. */
    fun openPane(id: String, argument: String? = null) = FeatureInbox.open(id, argument)
}

// ---- Settings ----

/** One card in Settings. */
internal interface SettingsSlot {
    /** Unique among the modules' slots, plain letters and dashes: it keys the card and its rows' focus return. */
    val id: String
    /** False: no card at all (no heading, no gap, no focus stop). Read state here; it is observed. */
    @Composable fun shows(env: SettingsSlotEnv): Boolean = true
    /** The card itself: `SettingsCard("Title") { CinemaListRow(...); ChoiceRow(...) }`. */
    @Composable fun Content(env: SettingsSlotEnv)
}

internal interface SettingsSlotEnv : FeatureEnv {
    /**
     * Put on the row that opens [paneId] with [openPane]: Back from that page returns to Settings with a remote's
     * focus on this row. `CinemaListRow("Downloads", env.opener("downloads"), onClick = { env.openPane("downloads") })`
     */
    fun opener(paneId: String): Modifier
}

// ---- pages ----

/** A full-screen page, shown in place of everything else (no rail, no tab bar), like Open torrent or Account. */
internal interface FeaturePane {
    /** Unique among all modules' pages, plain letters, digits and dashes; prefix it with the feature's name ("downloads"). */
    val id: String
    /** The page. Use [FeaturePaneScaffold] so it looks like the other full-screen pages. */
    @Composable fun Content(env: FeaturePaneEnv)
}

internal interface FeaturePaneEnv : FeatureEnv {
    /** What [openPane] was given with this page's id (null for none). Saved state is kept per page and argument. */
    val argument: String?
    val model: BrowseViewModel
    /** The browse state now (observed when read in composition). */
    val state: BrowseUiState
    /** Leaves the page: to where it was opened from. */
    fun back()
    /** Opens a title's page; Back from it returns to this page as it was left (keep focus with `restorationFocus`). */
    fun openTitle(type: String, id: String)
    /** Starts a video on its best source, as a Home card does; Back from the player (or the sources page) returns here. */
    fun play(type: String, metaId: String, videoId: String)
    /**
     * Plays a link or a file on this device in Kleer's player, outside the catalog ([app.kleer.playback.DirectSource]):
     * one loading screen, no episode picker, Up next or Choose source; Back or Stop returns to this page.
     */
    fun playDirect(source: app.kleer.playback.DirectSource) {}
}

// ---- browse filters ----

/** A way to hide titles from browse lists. [create] runs once per browse model, before any list is shown. */
internal interface ContentFilter {
    fun create(env: ContentFilterEnv): LiveContentFilter
}

/**
 * A filter at work, one per browse model: keep its state in the instance [ContentFilter.create] returns (not in an
 * `object`, which a second browse model in the same process would share).
 */
internal interface LiveContentFilter {
    /**
     * False: [hides] is never asked and lists are left exactly as they are. A safety filter (a kids limit) starts true
     * and hides everything it is unsure of until its settings are read (`env.settings.awaitLoaded()`).
     */
    val active: StateFlow<Boolean>
    /** Emits when what [hides] answers may have changed while active. Bursts are merged: emit freely. */
    val changes: Flow<Unit> get() = emptyFlow()
    /** Called on the main thread for every title of every list while active: keep it quick, read only memory. */
    fun hides(item: MediaItem): Boolean
    /**
     * False: Search (its results and its trending suggestions) is left alone; Home, catalog pages and More like this
     * are still filtered. Keep the default (true) for a safety filter (a kids limit), which must also cover Search.
     */
    val appliesToSearch: Boolean get() = true
}

/** What a filter or a Home rows transform can read. [scope] lives as long as the browse model; collect in it. */
internal class ContentFilterEnv(val core: CoreFacade, val scope: CoroutineScope, private val context: Context?) {
    /** This device's settings. */
    val settings: AppSettings by lazy {
        context?.let { app.kleer.settings.AppSettingsRuntime.get(it) } ?: app.kleer.settings.AppSettings.inMemory(scope)
    }
    /** Tokens and keys that must not sit in plain text. */
    val secrets: SecretStore by lazy { context?.let { SecretStoreRuntime.get(it) } ?: SecretStore.inMemory() }
    fun profileId(): String = app.kleer.settings.currentProfileId(core)
    fun profileIds(): Flow<String> = app.kleer.settings.profileIdFlow(core)
}

// ---- Home rows ----

/** A way to add, remove and reorder Home's rows. [create] runs once per browse model. */
internal interface HomeRowsTransform {
    fun create(env: ContentFilterEnv): LiveHomeRows
}

/**
 * Marks a [HomeRowsTransform] that arranges the rows the other transforms made (the viewer's own order of Home):
 * such a transform runs after every other one, whatever its module's place.
 */
internal interface ArrangesHomeRows

/** A Home rows transform at work, one per browse model. Applied before the content filters, in module order. */
internal interface LiveHomeRows {
    /** False: [apply] is never called and Home's rows are left exactly as they are. */
    val active: StateFlow<Boolean>
    /** Emits when what [apply] returns may have changed while active (bursts are merged). */
    val changes: Flow<Unit> get() = emptyFlow()
    /**
     * Home's rows as they should show, on the main thread: quick, memory only. Return [rows] itself when nothing
     * changes. Keep the instances of rows you pass through; make inserted rows with [FeatureRows.row].
     */
    fun apply(rows: List<CatalogRow>): List<CatalogRow>
}

// ---- title page buttons ----

/** One extra button on a title page, after Save and Watched (and More). */
internal interface TitleAction {
    /** Unique among all title actions: keeps a remote's focus on the button when Back returns to the page. */
    val key: String
    /** Where the button is offered at all. */
    val placement: Placement get() = Placement.Everywhere
    /**
     * The button for [target] now, or null for none. Read state here; it is observed. On a television only the first
     * module button drawn sits in the action row; the rest are in the page's More sheet.
     */
    @Composable fun button(target: TitleTarget, env: FeatureEnv): TitleButton?
}

/** The title whose page is showing, and for a series the episode Resume or Play would start (null if none). */
internal class TitleTarget(val media: MediaItem, val episode: VideoInfo?)

/** [description] is what a screen reader says, naming the title ("Download The Bear"). */
internal class TitleButton(val label: String, val icon: ImageVector, val description: String, val onClick: () -> Unit)

// ---- episode actions ----

/** One action for an episode row of a series, offered in the sheet that holding (long-pressing) the row opens. */
internal interface EpisodeAction {
    /** Unique among all episode actions. */
    val key: String
    val placement: Placement get() = Placement.Everywhere
    /** The action for [episode] of [series] now, or null for none. Not composable: read memory only. */
    fun action(series: MediaItem, episode: VideoInfo, env: FeatureEnv): EpisodeActionItem?
}

/** A line of the episode sheet: [label] ("Download episode"), run when chosen (the sheet closes first). */
internal class EpisodeActionItem(val label: String, val onClick: () -> Unit)

// ---- the registry ----

/**
 * Pages are routed as `feature:<id>[?<argument, URL-encoded>][#<visit>]` among the shell's panes: the argument rides
 * in the route so it survives process death, and the shell keeps saved state per route, so per page, argument and
 * (for a page opened again deeper in the trail) visit.
 */
internal const val FeaturePanePrefix = "feature:"
internal fun featurePaneRoute(id: String, argument: String? = null, visit: Int = 0): String =
    FeaturePanePrefix + id + (argument?.let { "?" + java.net.URLEncoder.encode(it, "UTF-8") } ?: "") + (if (visit > 0) "#$visit" else "")
/** A page route without its visit: the same page with the same argument. */
internal fun featurePaneBase(route: String): String = route.substringBefore('#')
/** The page id of a route. */
internal fun featurePaneId(route: String): String = featurePaneBase(route).removePrefix(FeaturePanePrefix).substringBefore('?')
/** The argument of a route, or null. */
internal fun featurePaneArgument(route: String): String? = featurePaneBase(route).substringAfter('?', "").takeIf { '?' in route }
    ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
/** `pane in FeaturePaneRoutes`: whether a shell pane is a feature page. */
internal object FeaturePaneRoutes { operator fun contains(pane: String) = pane.startsWith(FeaturePanePrefix) }

internal object FeatureRegistry {
    @Volatile private var replacement: List<FeatureModule>? = null
    /** [FeatureModules], or what a test installed. */
    val modules: List<FeatureModule> get() = replacement ?: FeatureModules

    /** Tests only: run with these modules in place of the app's; null puts the app's back. */
    @androidx.annotation.VisibleForTesting fun installForTests(modules: List<FeatureModule>?) { replacement = modules }

    fun pane(id: String): FeaturePane? = modules.firstNotNullOfOrNull { module -> module.panes.firstOrNull { it.id == id } }
    /** The page a shell route shows, or null when no module has it (any more). */
    fun paneForRoute(route: String): FeaturePane? = if (route in FeaturePaneRoutes) pane(featurePaneId(route)) else null

    /** The browse filters and Home rows transforms of every module, for one browse model; [BrowseFilters.None] when none. */
    fun browseFilters(core: CoreFacade, context: Context?): BrowseFilters {
        val filters = modules.flatMap { it.filters }
        val transforms = modules.flatMap { it.homeRows }.sortedBy { it is ArrangesHomeRows } // stable: arrangers last
        if (filters.isEmpty() && transforms.isEmpty()) return BrowseFilters.None
        return BrowseFilters { scope ->
            val env = ContentFilterEnv(core, scope, context)
            BrowseFilters.Parts(transforms.map { it.create(env) }, filters.map { it.create(env) })
        }
    }
}
