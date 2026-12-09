package app.kleer.features

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import app.kleer.browse.BrowseUiState
import app.kleer.browse.BrowseViewModel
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
    /** One card in Settings, after Playback and before Addons. */
    val settings: SettingsSlot? get() = null
    /** Full-screen pages, opened by id with [FeatureEnv.openPane]. */
    val panes: List<FeaturePane> get() = emptyList()
    /** Hide titles from browse lists (Home rows and hero, catalog pages, Search, More like this). */
    val filters: List<ContentFilter> get() = emptyList()
    /** Extra buttons on a title page's action row. */
    val titleActions: List<TitleAction> get() = emptyList()
}

/** Every module, in the order their Settings cards and title buttons appear. Lanes never edit this list. */
internal val FeatureModules: List<FeatureModule> =
    listOf(SourcesFeatures, HomeFeatures, LibraryFeatures, TitlePageFeatures, AccountFeatures, PlatformFeatures)

// ---- what every feature surface can reach ----

/** What a Settings card, a page and a title button can all reach. */
internal interface FeatureEnv {
    val television: Boolean
    val core: CoreFacade
    /** This device's settings (created on first use). */
    val settings: AppSettings
    /** The profile watching now (see `currentProfileId`). Not observed: use [profileIds] or `rememberProfileId()`. */
    val profileId: String
    /** [profileId] as it changes. */
    fun profileIds(): Flow<String>
    val playback: PlaybackController
    /** Opens one of the feature pages by its [FeaturePane.id]. Back returns here. An unknown id does nothing. */
    fun openPane(id: String)
    /** A short message at the bottom of the screen, the app's usual toast; with [undo], it offers Undo. */
    fun showMessage(text: String, undo: (() -> Unit)? = null)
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
    /** Unique among all modules' pages; prefix it with the feature's name ("downloads", "downloads-settings"). */
    val id: String
    /** The page. Use [FeaturePaneScaffold] so it looks like the other full-screen pages. */
    @Composable fun Content(env: FeaturePaneEnv)
}

internal interface FeaturePaneEnv : FeatureEnv {
    val model: BrowseViewModel
    /** The browse state now (observed when read in composition). */
    val state: BrowseUiState
    /** Leaves the page: to where it was opened from. */
    fun back()
    /** Opens a title's page; Back from it returns to this page as it was left (keep focus with `restorationFocus`). */
    fun openTitle(type: String, id: String)
    /** Starts a video on its best source, as a Home card does; Back from the player returns to this page. */
    fun play(type: String, metaId: String, videoId: String)
}

// ---- browse filters ----

/** A way to hide titles from browse lists. [create] runs once per browse model, before any list is shown. */
internal interface ContentFilter {
    fun create(env: ContentFilterEnv): LiveContentFilter
}

/** A filter at work. A plain `object` can be both: `object F : ContentFilter, LiveContentFilter { override fun create(env) = this }`. */
internal interface LiveContentFilter {
    /** False: [hides] is never asked and lists are left exactly as they are. */
    val active: StateFlow<Boolean>
    /** Emits when what [hides] answers may have changed while active (a title watched, a rating arrived, another profile). */
    val changes: Flow<Unit> get() = emptyFlow()
    /** Called on the main thread for every title of every list while active: keep it quick, read only memory. */
    fun hides(item: MediaItem): Boolean
}

/** What a filter can read. [scope] lives as long as the browse model; collect in it. */
internal class ContentFilterEnv(val core: CoreFacade, val scope: CoroutineScope, private val context: Context?) {
    /** This device's settings. */
    val settings: AppSettings by lazy {
        context?.let { app.kleer.settings.AppSettingsRuntime.get(it) } ?: app.kleer.settings.AppSettings.inMemory(scope)
    }
    fun profileId(): String = app.kleer.settings.currentProfileId(core)
    fun profileIds(): Flow<String> = app.kleer.settings.profileIdFlow(core)
}

// ---- title page buttons ----

/** One extra button on a title page, after Save and Watched (and More). */
internal interface TitleAction {
    /** Unique among all title actions: keeps a remote's focus on the button when Back returns to the page. */
    val key: String
    /** The button for [target] now, or null for none. Read state here; it is observed. */
    @Composable fun button(target: TitleTarget, env: FeatureEnv): TitleButton?
}

/** The title whose page is showing, and for a series the episode Resume or Play would start (null if none). */
internal class TitleTarget(val media: MediaItem, val episode: VideoInfo?)

/** [description] is what a screen reader says, naming the title ("Download The Bear"). */
internal class TitleButton(val label: String, val icon: ImageVector, val description: String, val onClick: () -> Unit)

// ---- the registry ----

/** Pages are routed as `feature:<id>` among the shell's panes. */
internal const val FeaturePanePrefix = "feature:"
internal fun featurePaneRoute(id: String) = FeaturePanePrefix + id
/** `pane in FeaturePaneRoutes`: whether a shell pane is a feature page. */
internal object FeaturePaneRoutes { operator fun contains(pane: String) = pane.startsWith(FeaturePanePrefix) }

internal object FeatureRegistry {
    @Volatile private var replacement: List<FeatureModule>? = null
    /** [FeatureModules], or what a test installed. */
    val modules: List<FeatureModule> get() = replacement ?: FeatureModules

    /** Tests only: run with these modules in place of the app's; null puts the app's back. */
    fun installForTests(modules: List<FeatureModule>?) { replacement = modules }

    fun pane(id: String): FeaturePane? = modules.firstNotNullOfOrNull { module -> module.panes.firstOrNull { it.id == id } }
    /** The page a shell route (`feature:<id>`) shows, or null when no module has it (any more). */
    fun paneForRoute(route: String): FeaturePane? = if (route in FeaturePaneRoutes) pane(route.removePrefix(FeaturePanePrefix)) else null

    /** The browse filters of every module, started for one browse model; [BrowseFilters.None] when there are none. */
    fun browseFilters(core: CoreFacade, context: Context?): BrowseFilters {
        val filters = modules.flatMap { it.filters }
        if (filters.isEmpty()) return BrowseFilters.None
        return BrowseFilters { scope -> ContentFilterEnv(core, scope, context).let { env -> filters.map { it.create(env) } } }
    }
}
