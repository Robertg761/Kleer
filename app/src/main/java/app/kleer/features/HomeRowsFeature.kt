package app.kleer.features

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.kleer.browse.shelfTitle
import app.kleer.core.CatalogRow
import app.kleer.settings.collectAsState
import app.kleer.ui.ButtonSize
import app.kleer.ui.ButtonVariant
import app.kleer.ui.CinemaButton
import app.kleer.ui.CinemaIconButton
import app.kleer.ui.CinemaListRow
import app.kleer.ui.CinemaStyle
import app.kleer.ui.CinemaText
import app.kleer.ui.KleerIcons
import app.kleer.ui.restorationFocus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch

/** What the "Home rows" page and the arrangement share while the page shows. */
internal object HomeRowsSession {
    /** How many "Home rows" pages show now: while any does, the arrangement reports the rows it is given. */
    val watching = MutableStateFlow(0)
    /** Home's rows as the arrangement last received them (after every other transform, before its own work). */
    val offered = MutableStateFlow<List<CatalogRow>?>(null)
}

/**
 * Puts Home's rows in the viewer's order and leaves out the ones they hid. It runs after every other Home rows
 * transform ([ArrangesHomeRows]), so rows other features insert obey it too. Always active, so it always knows the
 * rows Home was last given (one reference kept): the page lists them even when the profile is customised or a
 * catalog page is showing. While the profile has not customised Home it hands the rows back as they are.
 */
internal object HomeRowsArrangement : HomeRowsTransform, ArrangesHomeRows {
    override fun create(env: ContentFilterEnv): LiveHomeRows = Live(env)

    @OptIn(ExperimentalCoroutinesApi::class)
    private class Live(env: ContentFilterEnv) : LiveHomeRows {
        @Volatile private var choices: List<HomeRowChoice>? = null
        /** Home's rows as this arrangement last received them (after every other transform, before its own work). */
        @Volatile private var last: List<CatalogRow>? = null
        private var watching = false
        override val active = MutableStateFlow(true)
        private val changed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        override val changes = changed

        init {
            // Settings already read (the usual case: the app reads them before the shell starts): Home's very first
            // rows are arranged, so nothing reorders on screen.
            if (env.settings.loaded.value) choices = HomeRowLayout.decode(env.settings.get(homeRowsKey(env.profileId())))
            env.scope.launch {
                combine(env.profileIds().flatMapLatest { env.settings.flow(homeRowsKey(it), "") }, HomeRowsSession.watching) { text, watching ->
                    HomeRowLayout.decode(text) to (watching > 0)
                }.collect { (stored, nowWatching) ->
                    val before = choices
                    val wasWatching = watching
                    choices = stored
                    watching = nowWatching
                    // The page just opened: give it Home's rows at once (also while a catalog page shows), then work
                    // Home again so it has the newest.
                    if (nowWatching && !wasWatching) last?.let { HomeRowsSession.offered.value = it }
                    if (before != stored || nowWatching != wasWatching) changed.tryEmit(Unit)
                }
            }
        }

        override fun apply(rows: List<CatalogRow>): List<CatalogRow> {
            last = rows
            if (HomeRowsSession.watching.value > 0) HomeRowsSession.offered.value = rows
            return HomeRowLayout.apply(rows, choices)
        }
    }
}

/**
 * The "Home rows" page: every row Home can show, in the viewer's order. OK (a tap) shows or hides a row; the arrows
 * beside it move it up or down and keep focus on the arrow, so pressing again keeps moving the same row.
 */
internal object HomeRowsPage : FeaturePane {
    override val id = "home-rows"

    @Composable override fun Content(env: FeaturePaneEnv) {
        DisposableEffect(Unit) {
            HomeRowsSession.watching.update { it + 1 }
            onDispose { if (HomeRowsSession.watching.updateAndGet { it - 1 } == 0) HomeRowsSession.offered.value = null }
        }
        val profile = env.rememberProfileId()
        val key = remember(profile) { homeRowsKey(profile) }
        val text by env.settings.collectAsState(key, "")
        val offered by HomeRowsSession.offered.collectAsState()
        val state = env.state
        // Until Home has passed its rows through here (a catalog page was showing), the core's own rows stand in.
        val rows = offered ?: env.core.state.value.takeIf { it.selectedCatalog == null }?.catalogRows.orEmpty()
        val byId = remember(rows) { rows.groupBy(HomeRowLayout::idOf) }
        val natural = remember(rows) { rows.map(HomeRowLayout::idOf).distinct() }
        val stored = remember(text) { HomeRowLayout.decode(text) }
        val order = remember(natural, stored) { HomeRowLayout.arrange(natural, stored) }
        var focus by rememberSaveable { mutableStateOf("") }
        val list = rememberLazyListState()
        /** The order as stored right now (not as last drawn), so two quick presses both count. */
        fun latest(): Pair<List<HomeRowChoice>, List<HomeRowChoice>?> {
            val now = HomeRowLayout.decode(env.settings.get(key))
            return HomeRowLayout.arrange(natural, now) to now
        }
        fun change(edit: (List<HomeRowChoice>) -> List<HomeRowChoice>) {
            val (current, previous) = latest()
            val next = edit(current)
            if (next != current) env.settings.set(key, HomeRowLayout.encode(HomeRowLayout.stored(next, previous, natural)))
        }
        // A row moved with the arrows stays on screen with its focused arrow (the list does not follow a relocated item).
        var moved by remember(profile) { mutableStateOf<String?>(null) }
        LaunchedEffect(order, moved) {
            val id = moved ?: return@LaunchedEffect
            // The settings flow may still be delivering the new order. Wait for its layout, and keep
            // the request alive through the scroll. Clearing an effect key early cancels the scroll.
            if (order != latest().first) return@LaunchedEffect
            withFrameNanos { }
            if (order.any { it.id == id }) HomeRowsScroll.reveal(list, id, order.map { it.id })
            moved = null
        }

        var editing by remember(profile) { mutableStateOf<String?>(null) }
        var draft by remember(profile) { mutableStateOf("") }
        editing?.let { id ->
            app.kleer.ui.CinemaSheet("Customize row", { editing = null }) { dismiss ->
                app.kleer.ui.CinemaTextField(draft, { draft = it.take(48) }, "Row name", Modifier.fillMaxWidth())
                app.kleer.ui.SheetRow("Save name", {
                    env.settings.set(Comfort.label(profile, id), draft.trim().ifEmpty { null })
                    dismiss()
                })
                app.kleer.ui.SheetRow("Pin to top", {
                    change { order -> order.sortedByDescending { it.id == id }.map { if (it.id == id) it.copy(hidden = false) else it } }
                    moved = id
                    dismiss()
                })
                app.kleer.ui.SheetRow("Restore original name", { env.settings.set(Comfort.label(profile, id), null); dismiss() })
            }
        }
        FeaturePaneScaffold("Home rows", env, subtitle = "Each profile has its own Home.", state = list) {
            item(key = "how") {
                CinemaText(if (env.television) "OK shows or hides a row. The arrows beside it move it up or down."
                    else "Tap a row to show or hide it. The arrows move it up or down.",
                    Modifier.widthIn(max = 640.dp).fillMaxWidth(), muted = true, style = CinemaStyle.BodyM)
            }
            if (order.isEmpty()) item(key = "none") {
                CinemaText(if (state.catalogLoading) "Loading your rows…" else "Home has no rows yet. Install a catalog addon to add some.",
                    Modifier.widthIn(max = 640.dp).fillMaxWidth(), style = CinemaStyle.BodyM)
            }
            items(order, key = { it.id }) { choice ->
                val row = byId[choice.id]?.firstOrNull() ?: return@items
                val custom by env.settings.collectAsState(Comfort.label(profile, choice.id), "")
                val name = custom.ifBlank { null } ?: HomeRowLabels.name(row.key) ?: shelfTitle(row.name, row.type).heading
                val source = if (FeatureRows.isFeatureRow(row)) HomeRowLabels.source(row.key) ?: "Kleer"
                    else state.addons.firstOrNull { it.key == row.addonKey }?.displayName ?: "Addon"
                val index = order.indexOf(choice)
                Row(Modifier.widthIn(max = 640.dp).fillMaxWidth().animateItem(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.weight(1f)) {
                        CinemaListRow(name, restorationFocus("row:" + choice.id, { focus }) { focus = it }
                            .then(if (index == 0 && env.television) app.kleer.ui.rememberFocusOnAppear(focus.isEmpty()) else Modifier),
                            supporting = source + " · " + (if (choice.hidden) "Hidden" else "Shown"), role = Role.Switch,
                            trailing = { Switch(!choice.hidden, null) }, onClick = {
                                val current = latest().first
                                val now = current.firstOrNull { it.id == choice.id }
                                if (now != null && !now.hidden && current.count { !it.hidden } <= 1) env.showMessage("Keep at least one row on Home.")
                                else change { HomeRowLayout.toggle(it, choice.id) }
                            })
                    }
                    CinemaIconButton(KleerIcons.Tune, "Customize $name", { draft = custom; editing = choice.id }, size = ButtonSize.Compact)
                    CinemaIconButton(KleerIcons.ArrowUpward, "Move $name up", { moved = choice.id; change { HomeRowLayout.move(it, choice.id, -1) } },
                        restorationFocus("up:" + choice.id, { focus }) { focus = it }, size = ButtonSize.Compact)
                    CinemaIconButton(KleerIcons.ArrowDownward, "Move $name down", { moved = choice.id; change { HomeRowLayout.move(it, choice.id, 1) } },
                        restorationFocus("down:" + choice.id, { focus }) { focus = it }, size = ButtonSize.Compact)
                }
            }
            item(key = "footer") {
                CinemaText("Continue watching always comes first. Hidden rows are not drawn, so Home has less to show.",
                    Modifier.widthIn(max = 640.dp).fillMaxWidth(), muted = true, style = CinemaStyle.BodyS)
            }
            if (stored != null) item(key = "reset") {
                Row(Modifier.widthIn(max = 640.dp).fillMaxWidth()) {
                    CinemaButton("Reset to the usual order", {
                        env.settings.set(key, null)
                        focus = order.firstOrNull()?.let { "row:" + it.id } ?: ""
                    }, restorationFocus("reset", { focus }) { focus = it }, variant = ButtonVariant.Secondary)
                }
            }
        }
    }
}

/** Keeps a moved row of the "Home rows" page fully on screen. */
internal object HomeRowsScroll {
    suspend fun reveal(list: LazyListState, id: String, ids: List<String>) {
        val info = list.layoutInfo
        val target = info.visibleItemsInfo.firstOrNull { it.key == id }
        if (target == null) {
            // Off screen: find its index from any row that shows.
            val anchor = info.visibleItemsInfo.firstOrNull { it.key is String && (it.key as String) in ids } ?: return
            list.animateScrollToItem((anchor.index - ids.indexOf(anchor.key) + ids.indexOf(id)).coerceAtLeast(0))
            return
        }
        // The pinned title bar covers the top of the list.
        val top = info.visibleItemsInfo.firstOrNull { it.key == "header" }?.let { it.offset + it.size } ?: info.viewportStartOffset
        val bottom = info.viewportEndOffset - info.afterContentPadding
        val below = target.offset + target.size - bottom
        val above = top - target.offset
        when {
            below > 0 -> list.animateScrollBy(below.toFloat())
            above > 0 -> list.animateScrollBy(-above.toFloat())
        }
    }
}

/** The "Home" card in Settings: opens the "Home rows" page. */
internal object HomeRowsSettings : SettingsSlot {
    override val id = "home"

    @Composable override fun Content(env: SettingsSlotEnv) {
        val text by env.settings.collectAsState(homeRowsKey(env.rememberProfileId()), "")
        val stored = remember(text) { HomeRowLayout.decode(text) }
        val hidden = stored.orEmpty().count { it.hidden }
        app.kleer.ui.SettingsCard("Viewing and controls") { ComfortSettings(env) }
        app.kleer.ui.SettingsCard("Home") {
            CinemaListRow("Home rows", env.opener(HomeRowsPage.id),
                supporting = when {
                    stored == null -> "Choose which rows show and their order"
                    hidden == 0 -> "Your own order"
                    hidden == 1 -> "Your own order, 1 row hidden"
                    else -> "Your own order, $hidden rows hidden"
                },
                onClick = { env.openPane(HomeRowsPage.id) })
            CinemaListRow("Upcoming episodes", env.opener(UpcomingPage.id), supporting = "What airs next for the series you follow",
                onClick = { env.openPane(UpcomingPage.id) })
            val lists = env.settings.collectAsState(publicListsKey(env.rememberProfileId()), "").value
            val count = remember(lists) { PublicLists.decodeSaved(lists).size }
            CinemaListRow("Lists on Home", env.opener(PublicListsPage.id),
                supporting = when (count) { 0 -> "Add a public MDBList or TMDB list as a row"; 1 -> "1 list"; else -> "$count lists" },
                onClick = { env.openPane(PublicListsPage.id) })
        }
    }
}
