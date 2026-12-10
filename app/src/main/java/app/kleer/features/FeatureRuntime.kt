package app.kleer.features

import android.content.Context
import app.kleer.core.CatalogRow
import app.kleer.core.CoreFacade
import app.kleer.core.MediaItem
import app.kleer.playback.PlaybackController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

// ---- Home rows a module inserts ----

/**
 * Rows a [LiveHomeRows] inserts with titles it supplies itself. Such a row is marked by its [CatalogRow.addonKey]
 * ([AddonKey]): Home draws it like any other shelf; its "See all" opens a feature page when [row] was given one,
 * otherwise it has none; it never feeds the billboard unless [row] was told to.
 */
internal object FeatureRows {
    const val AddonKey = "kleer-feature"
    private const val HERO = "hero"
    private const val NO_HERO = "-"

    /**
     * A Home row: [key] unique among the module's rows (plain letters, digits and dashes), [name] its heading, [type]
     * "movie" or "series" (or "" for a mix: the heading then shows as it is). [loading] and [error] show as for any
     * row. [seeAllPane] (and [seeAllArgument]) is the page its "See all" opens; [feedsHero] lets it fill the billboard
     * when it is the first row with titles.
     */
    fun row(key: String, name: String, type: String, items: List<MediaItem>, loading: Boolean = false,
        error: app.kleer.core.CoreError? = null, seeAllPane: String? = null, seeAllArgument: String? = null,
        feedsHero: Boolean = false): CatalogRow =
        CatalogRow(key = "$AddonKey:$key", addonKey = AddonKey, type = type,
            catalogId = (if (feedsHero) HERO else NO_HERO) + "\n" + (seeAllPane?.let { featurePaneRoute(it, seeAllArgument) } ?: ""),
            name = name, items = items, loading = loading, error = error)

    fun isFeatureRow(row: CatalogRow) = row.addonKey == AddonKey
    /** Whether [row] may fill the billboard: every addon row does; an inserted one only when it said so. */
    fun feedsHero(row: CatalogRow) = !isFeatureRow(row) || row.catalogId.substringBefore('\n') == HERO
    /** For an inserted row, what its "See all" does: open its page through [FeatureInbox], or null for no See all. */
    fun seeAll(row: CatalogRow): (() -> Unit)? {
        val route = row.catalogId.substringAfter('\n', "").takeIf { it.isNotEmpty() } ?: return null
        return { FeatureInbox.open(featurePaneId(route), featurePaneArgument(route)) }
    }
}

// ---- outside entry ----

/**
 * How code outside the shell (a notification tap, a finished download, a message from another device) asks for a
 * feature page. The shell takes the request when it shows; while the player, "finding a source" or "Who's watching?"
 * shows, or no shell is showing, the request waits (only the newest one is kept) and is taken when the shell is back
 * on a page it may leave. An unknown page id is dropped when taken.
 */
internal object FeatureInbox {
    class Request(val id: String, val argument: String?)
    private val mutable = MutableStateFlow<Request?>(null)
    /** The request waiting, read by the shell. */
    val pending: StateFlow<Request?> = mutable.asStateFlow()
    /** Asks the shell to open [id] with [argument]. Any thread. */
    fun open(id: String, argument: String? = null) { mutable.value = Request(id, argument) }
    /** The shell took [request]. */
    internal fun taken(request: Request) { mutable.compareAndSet(request, null) }
}

// ---- process lifetime ----

/** Calls every module's [FeatureModule.onStart] once per process. */
internal object FeatureStarter {
    private val started = AtomicBoolean(false)

    /** Called by the shell when it is first composed (the core is ready then). Does nothing after the first time. */
    fun startOnce(context: Context, core: CoreFacade, playback: PlaybackController, television: Boolean) {
        if (!started.compareAndSet(false, true)) return
        val modules = FeatureRegistry.modules
        if (modules.isEmpty()) return
        val env = FeatureStartEnv(context.applicationContext, core, playback, television,
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
        for (module in modules) module.onStart(env)
    }

    @androidx.annotation.VisibleForTesting fun resetForTests() { started.set(false) }
}
