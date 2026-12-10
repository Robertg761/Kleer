package app.kleer.features

import app.kleer.browse.BrowseViewModel
import app.kleer.core.CatalogRow
import app.kleer.core.CoreSnapshot
import app.kleer.core.MediaItem
import app.kleer.ui.TvShellDriver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The viewer's Home rows through the browse model: identity when untouched, order and hiding, inserted rows obeying. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HomeRowsArrangementTest {
    private fun row(id: String) = CatalogRow("$id-key", "addon", "movie", id, id, listOf(MediaItem(id, "movie", "T", payload = kotlinx.serialization.json.JsonObject(emptyMap()))), false)
    private val a = row("a"); private val b = row("b"); private val c = row("c")
    private val home = listOf(a, b, c)

    /** Inserts a row at the top, as a later Home feature (history, lists, upcoming) would. */
    private object Inserts : HomeRowsTransform {
        val inserted = FeatureRows.row("upcoming", "Upcoming", "series", emptyList(), loading = true)
        override fun create(env: ContentFilterEnv) = object : LiveHomeRows {
            override val active = MutableStateFlow(true)
            override fun apply(rows: List<CatalogRow>) = listOf(inserted) + rows
        }
    }

    private class Harness(vararg transforms: HomeRowsTransform) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val core = TvShellDriver.standInCore()
        val env = ContentFilterEnv(core, scope, null)
        val live = transforms.toList().sortedBy { it is ArrangesHomeRows }.map { it.create(env) }
        val source = MutableStateFlow(CoreSnapshot())
        val model = BrowseViewModel(source, { }, scope, contentFilters = BrowseFilters(emptyList(), live))
        val state get() = model.state.value
        val key = homeRowsKey(env.profileId())
        fun store(vararg choices: HomeRowChoice) = env.settings.set(key, HomeRowLayout.encode(choices.toList()))
        init { kotlinx.coroutines.runBlocking { env.settings.awaitLoaded() } }
    }

    private fun id(row: CatalogRow) = HomeRowLayout.idOf(row)

    @Test fun untouchedHomeIsTheCoresOwn() {
        val h = Harness(HomeRowsArrangement)
        h.model.openHome()
        h.source.value = CoreSnapshot(catalogRows = home)
        assertSame(home, h.state.catalogRows)
    }

    @Test fun storedChoicesOrderAndHideHomeRowsAndResetPutsThemBack() {
        val h = Harness(HomeRowsArrangement)
        h.model.openHome()
        h.source.value = CoreSnapshot(catalogRows = home)
        h.store(HomeRowChoice(id(c), false), HomeRowChoice(id(a), false), HomeRowChoice(id(b), true))
        assertEquals(listOf(c, a), h.state.catalogRows)
        // New snapshots (a row finishing loading) keep the order.
        val c2 = c.copy(items = c.items + MediaItem("c2", "movie", "T", payload = kotlinx.serialization.json.JsonObject(emptyMap())))
        h.source.value = CoreSnapshot(catalogRows = listOf(a, b, c2))
        assertEquals(listOf(c2, a), h.state.catalogRows)
        h.env.settings.set(h.key, null)
        assertEquals(listOf(a, b, c2), h.state.catalogRows)
    }

    @Test fun aRowAnotherFeatureInsertsObeysTheOrderEvenFromAnEarlierPlaceInTheList() {
        // The arranger is listed first here; the registry's rule still runs it last.
        val h = Harness(HomeRowsArrangement, Inserts)
        h.model.openHome()
        h.source.value = CoreSnapshot(catalogRows = home)
        assertEquals(listOf(Inserts.inserted, a, b, c), h.state.catalogRows)
        h.store(HomeRowChoice(id(a), false), HomeRowChoice(id(Inserts.inserted), true))
        assertEquals(listOf(a, b, c), h.state.catalogRows)
        h.store(HomeRowChoice(id(b), false), HomeRowChoice(id(Inserts.inserted), false))
        // Rows not stored come right after the row that precedes them in Home's own order.
        assertEquals(listOf(b, c, Inserts.inserted, a), h.state.catalogRows)
    }

    @Test fun theRegistryRunsArrangersAfterEveryOtherModulesTransforms() {
        val first = object : FeatureModule { override val homeRows = listOf<HomeRowsTransform>(HomeRowsArrangement) }
        val later = object : FeatureModule { override val homeRows = listOf<HomeRowsTransform>(Inserts) }
        FeatureRegistry.installForTests(listOf(first, later))
        try {
            val core = TvShellDriver.standInCore()
            val source = MutableStateFlow(CoreSnapshot())
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val filters = FeatureRegistry.browseFilters(core, null)
            val model = BrowseViewModel(source, { }, scope, contentFilters = filters)
            model.openHome()
            HomeRowsSession.watching.value = 1
            source.value = CoreSnapshot(catalogRows = home)
            // The arranger was given the row the later module inserted.
            assertEquals(listOf(Inserts.inserted, a, b, c), HomeRowsSession.offered.value)
        } finally { HomeRowsSession.watching.value = 0; FeatureRegistry.installForTests(null) }
    }

    @Test fun whileThePageShowsTheRowsHomeCouldShowAreOffered() {
        val h = Harness(HomeRowsArrangement, Inserts)
        h.model.openHome()
        h.source.value = CoreSnapshot(catalogRows = home)
        HomeRowsSession.offered.value = null
        HomeRowsSession.watching.value = 1
        try {
            assertEquals(listOf(Inserts.inserted, a, b, c), HomeRowsSession.offered.value)
        } finally { HomeRowsSession.watching.value = 0 }
    }

    @Test fun onACustomisedProfileThePageStillSeesTheInsertedRowAndAnEditKeepsItsPlace() {
        val h = Harness(HomeRowsArrangement, Inserts)
        h.store(HomeRowChoice(id(c), false), HomeRowChoice(id(Inserts.inserted), false), HomeRowChoice(id(a), false), HomeRowChoice(id(b), true))
        h.model.openHome()
        h.source.value = CoreSnapshot(catalogRows = home)
        assertEquals(listOf(c, Inserts.inserted, a), h.state.catalogRows)
        HomeRowsSession.offered.value = null
        HomeRowsSession.watching.value = 1
        try {
            // Opening the page (nothing stored changed) still hands it Home's rows, the inserted one included.
            val offered = HomeRowsSession.offered.value!!
            assertTrue(Inserts.inserted in offered)
            // One edit (move `a` up) as the page makes it: the inserted row keeps its saved place.
            val natural = offered.map(HomeRowLayout::idOf).distinct()
            val stored = HomeRowLayout.decode(h.env.settings.get(h.key))
            val order = HomeRowLayout.move(HomeRowLayout.arrange(natural, stored), id(a), -1)
            h.env.settings.set(h.key, HomeRowLayout.encode(HomeRowLayout.stored(order, stored, natural)))
            assertEquals(listOf(c, a, Inserts.inserted), h.state.catalogRows)
        } finally { HomeRowsSession.watching.value = 0; HomeRowsSession.offered.value = null }
    }

    @Test fun thePageSeesHomesRowsWhileACatalogPageShows() {
        val h = Harness(HomeRowsArrangement, Inserts)
        h.store(HomeRowChoice(id(b), false))
        h.model.openHome()
        h.source.value = CoreSnapshot(catalogRows = home)
        h.model.openCatalog("addon", "movie", "a", emptyMap())
        HomeRowsSession.offered.value = null
        HomeRowsSession.watching.value = 1
        try {
            assertEquals(listOf(Inserts.inserted, a, b, c), HomeRowsSession.offered.value)
        } finally { HomeRowsSession.watching.value = 0; HomeRowsSession.offered.value = null }
    }

    @Test fun withSettingsAlreadyReadHomesFirstRowsAreArrangedAtOnce() {
        val settings = app.kleer.settings.AppSettings.inMemory()
        app.kleer.settings.AppSettingsRuntime.install(settings)
        try {
            kotlinx.coroutines.runBlocking { settings.awaitLoaded() }
            // A scope whose work never runs: only what create() does at once counts.
            val paused = CoroutineScope(SupervisorJob() + object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {}
            })
            val env = ContentFilterEnv(TvShellDriver.standInCore(), paused, org.robolectric.RuntimeEnvironment.getApplication())
            settings.set(homeRowsKey(env.profileId()), HomeRowLayout.encode(listOf(HomeRowChoice(id(c), false), HomeRowChoice(id(a), true))))
            val live = HomeRowsArrangement.create(env)
            assertEquals(listOf(c, b), live.apply(home))
        } finally { app.kleer.settings.AppSettingsRuntime.install(null) }
    }
}
