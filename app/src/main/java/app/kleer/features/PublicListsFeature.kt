package app.kleer.features

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.stringPreferencesKey
import app.kleer.addons.HandoffForm
import app.kleer.addons.SendFromPhoneAction
import app.kleer.core.CatalogRow
import app.kleer.features.keys.KeyCheck
import app.kleer.features.keys.KeyChecker
import app.kleer.features.keys.Service
import app.kleer.features.keys.ServiceHttp
import app.kleer.features.keys.ServiceKeys
import app.kleer.features.keys.serviceKeys
import app.kleer.settings.collectAsState
import app.kleer.settings.profileKeyName
import app.kleer.ui.ButtonSize
import app.kleer.ui.ButtonVariant
import app.kleer.ui.CinemaButton
import app.kleer.ui.CinemaListRow
import app.kleer.ui.CinemaStyle
import app.kleer.ui.CinemaText
import app.kleer.ui.FeedbackTone
import app.kleer.ui.FieldInput
import app.kleer.ui.InlineBanner
import app.kleer.ui.TvSafeTextField
import app.kleer.ui.restorationFocus
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A profile's lists on Home, in the order they were added (Home rows moves them). */
internal fun publicListsKey(profile: String) = stringPreferencesKey(profileKeyName(profile, "public_lists"))

/** What reading a list gave. */
internal sealed interface ListFetch {
    data class Read(val list: CachedList) : ListFetch
    /** The service has no such list, or it is private. */
    data object NotFound : ListFetch
    /** A TMDB list with no TMDB key on this device. */
    data object NeedsKey : ListFetch
    /** TMDB refused the key. */
    data object KeyRefused : ListFetch
    /** Offline, timed out, too many requests or a server error. */
    data object Unreachable : ListFetch
    /** Read, but nothing in it Kleer can open (no films or series with an IMDb id). */
    data object Empty : ListFetch
}

/**
 * Reads lists and keeps what was read: in memory ([cached], what Home draws) and one small file per list in the
 * app's private files, so Home's first draw after a restart comes from disk, never the network.
 *
 * Budget: MDBList, one request per list (its public export, at most [PublicLists.MaxTitles] titles, no key). TMDB, one
 * request for the list's first page, then one `external_ids` request per title whose IMDb id is not known yet (four at
 * a time; known ids are kept with the list, so a refresh asks only for new titles). A list is read again when it is
 * older than 12 hours, after Home has loaded, one list after another.
 *
 * What is sent: the list's own id, and to TMDB the viewer's TMDB key. Nothing about the viewer, profile or device.
 */
internal object PublicListsStore {
    @Volatile private var dir: File? = null
    @Volatile internal var http: ServiceHttp? = null
    @Volatile internal var clock: () -> Long = System::currentTimeMillis
    /** Lists read this run (or from disk), by [ListRef.id]. */
    val cached = MutableStateFlow<Map<String, CachedList>>(emptyMap())
    /** Lists being read now, by [ListRef.id]. */
    val reading = MutableStateFlow<Set<String>>(emptySet())
    private val loadedFromDisk = ConcurrentHashMap.newKeySet<String>()

    fun useFolder(folder: File?) { dir = folder }

    @androidx.annotation.VisibleForTesting fun resetForTests(folder: File? = null) {
        dir = folder; http = null; clock = System::currentTimeMillis
        cached.value = emptyMap(); reading.value = emptySet(); loadedFromDisk.clear()
    }

    private fun file(id: String) = dir?.let { File(it, "$id.json") }

    /** Puts the saved copy of each list in [cached] (once per list per run). Off the main thread. */
    suspend fun loadFromDisk(lists: List<ListRef>) = withContext(Dispatchers.IO) {
        val found = lists.filter { loadedFromDisk.add(it.id) && it.id !in cached.value }.mapNotNull { list ->
            file(list.id)?.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
                ?.let(PublicLists::decodeCached)?.let { list.id to it }
        }
        if (found.isNotEmpty()) cached.update { now -> found.toMap().filterKeys { it !in now } + now }
    }

    fun forget(list: ListRef) {
        cached.update { it - list.id }
        loadedFromDisk.remove(list.id)
        runCatching { file(list.id)?.delete() }
    }

    /** Reads [list] from its service now and, when it has titles, keeps it. */
    suspend fun fetch(list: ListRef, keys: ServiceKeys): ListFetch {
        reading.update { it + list.id }
        try {
            val result = withContext(Dispatchers.IO) {
                when (list.source) {
                    ListSource.MdbList -> readMdbList(list)
                    ListSource.Tmdb -> readTmdb(list, keys)
                }
            }
            if (result is ListFetch.Read) {
                cached.update { it + (list.id to result.list) }
                withContext(Dispatchers.IO) {
                    runCatching {
                        val target = file(list.id) ?: return@runCatching
                        target.parentFile?.mkdirs()
                        val temp = File(target.parentFile, target.name + ".tmp")
                        temp.writeText(PublicLists.encodeCached(result.list))
                        if (!temp.renameTo(target)) { target.delete(); temp.renameTo(target) }
                    }
                }
            }
            return result
        } finally { reading.update { it - list.id } }
    }

    private suspend fun get(url: String, headers: Map<String, String> = emptyMap()) = (http ?: ServiceHttp.current).get(url, headers)

    private suspend fun readMdbList(list: ListRef): ListFetch {
        val (user, slug) = list.ref.split('/', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        val encode = { s: String -> URLEncoder.encode(s, "UTF-8") }
        val answer = get("https://mdblist.com/lists/${encode(user)}/${encode(slug)}/json?limit=${PublicLists.MaxTitles}")
        return when (answer.status) {
            in 200..299 -> {
                val titles = answer.body?.let(PublicLists::mdbListTitles) ?: return ListFetch.Unreachable
                val name = cached.value[list.id]?.name ?: PublicLists.nameFromSlug(slug)
                if (titles.isEmpty()) ListFetch.Empty else ListFetch.Read(CachedList(clock(), name, titles))
            }
            404, 410 -> ListFetch.NotFound
            else -> ListFetch.Unreachable
        }
    }

    private suspend fun readTmdb(list: ListRef, keys: ServiceKeys): ListFetch {
        val key = keys.get(Service.Tmdb) ?: return if (keys.state(Service.Tmdb).value?.check == KeyCheck.NotAccepted) ListFetch.KeyRefused else ListFetch.NeedsKey
        val bearer = KeyChecker.looksLikeBearer(key)
        val auth = if (bearer) "" else "api_key=" + URLEncoder.encode(key.trim(), "UTF-8") + "&"
        val headers = if (bearer) mapOf("Authorization" to "Bearer ${key.trim()}") else emptyMap()
        val answer = get("https://api.themoviedb.org/3/list/${list.ref}?${auth}page=1", headers)
        when (answer.status) {
            in 200..299 -> if (keys.state(Service.Tmdb).value?.check != KeyCheck.Accepted) keys.markChecked(Service.Tmdb, accepted = true)
            401 -> { keys.markChecked(Service.Tmdb, accepted = false); return ListFetch.KeyRefused }
            404 -> return ListFetch.NotFound
            else -> return ListFetch.Unreachable
        }
        val (name, entries) = answer.body?.let(PublicLists::tmdbList) ?: return ListFetch.Unreachable
        val known = cached.value[list.id]?.titles.orEmpty().filter { it.tmdbId != null }.associateBy { it.type + it.tmdbId }
        val gate = Semaphore(4)
        val titles = coroutineScope {
            entries.map { entry ->
                async {
                    known[entry.type + entry.tmdbId]?.let { return@async it.copy(name = entry.name, poster = entry.poster ?: it.poster) }
                    val path = if (entry.type == "movie") "movie" else "tv"
                    val ids = gate.withPermit { get("https://api.themoviedb.org/3/$path/${entry.tmdbId}/external_ids" + (if (bearer) "" else "?" + auth.trimEnd('&')), headers) }
                    val imdb = ids.body?.takeIf { ids.status in 200..299 }?.let(PublicLists::imdbOf) ?: return@async null
                    ListTitle(imdb, entry.type, entry.name, entry.poster ?: PublicLists.metahubPoster(imdb), entry.tmdbId)
                }
            }.awaitAll().filterNotNull().distinctBy { it.imdb }
        }
        return if (titles.isEmpty()) ListFetch.Empty else ListFetch.Read(CachedList(clock(), name, titles))
    }
}

/** The app's words for what happened, for the "Lists on Home" page. */
internal object PublicListsCopy {
    const val BadLink = "That link is not an MDBList or TMDB list. Open the list in a browser and copy its address, for example mdblist.com/lists/name/list or themoviedb.org/list/123."
    const val NeedsKey = "A TMDB list needs your TMDB key. Add it in Settings, under Service keys, then paste the link again."
    const val KeyRefused = "TMDB did not accept your TMDB key. Replace it in Settings, under Service keys."
    const val Already = "That list is on Home already."
    const val TooMany = "This profile has ${PublicLists.MaxLists} lists already. Remove one to add another."
    const val Empty = "That list has no films or series Kleer can show."
    const val Reading = "Reading the list…"
    fun notFound(source: ListSource) = "${source.displayName} has no public list at that link. Check the link, and that the list is public."
    fun unreachable(source: ListSource) = "Kleer could not reach ${source.displayName}. Check the connection and try again."
    fun added(name: String) = "Added “$name”. It shows as a row on Home."
    fun of(fetch: ListFetch, source: ListSource) = when (fetch) {
        is ListFetch.Read -> added(fetch.list.name)
        ListFetch.NotFound -> notFound(source)
        ListFetch.NeedsKey -> NeedsKey
        ListFetch.KeyRefused -> KeyRefused
        ListFetch.Unreachable -> unreachable(source)
        ListFetch.Empty -> Empty
    }
    /** The line under a list on the page. */
    fun status(saved: SavedList, cached: CachedList?, reading: Boolean, tmdbUsable: Boolean): String = when {
        saved.list.source == ListSource.Tmdb && !tmdbUsable -> "TMDB · Hidden from Home until a TMDB key is added in Service keys"
        cached != null -> "${saved.list.source.displayName} · ${cached.titles.size} titles"
        reading -> "${saved.list.source.displayName} · Reading…"
        else -> "${saved.list.source.displayName} · Not read yet. Kleer tries again on the next start."
    }
}

/**
 * Adds [text]'s list to [profile]'s lists: reads it first, so a bad link, a private list or a missing key is said at
 * once and nothing is saved. Returns whether it was added and what to tell the viewer.
 */
internal suspend fun addPublicList(text: String, profile: String, settings: app.kleer.settings.AppSettings, keys: ServiceKeys): Pair<Boolean, String> {
    val list = PublicLists.parse(text) ?: return false to PublicListsCopy.BadLink
    val key = publicListsKey(profile)
    val saved = PublicLists.decodeSaved(settings.get(key))
    if (saved.any { it.list.id == list.id }) return false to PublicListsCopy.Already
    if (saved.size >= PublicLists.MaxLists) return false to PublicListsCopy.TooMany
    if (list.source == ListSource.Tmdb && keys.get(Service.Tmdb) == null)
        return false to if (keys.state(Service.Tmdb).value?.check == KeyCheck.NotAccepted) PublicListsCopy.KeyRefused else PublicListsCopy.NeedsKey
    val fetch = PublicListsStore.fetch(list, keys)
    if (fetch !is ListFetch.Read) return false to PublicListsCopy.of(fetch, list.source)
    // Read again now: another add may have finished meanwhile.
    val now = PublicLists.decodeSaved(settings.get(key))
    if (now.none { it.list.id == list.id }) settings.set(key, PublicLists.encodeSaved(now + SavedList(list, fetch.list.name)))
    return true to PublicListsCopy.added(fetch.list.name)
}

/** Removes [list] from [profile]'s lists. Its saved copy stays (small, and another profile may have the same list). */
internal fun removePublicList(list: ListRef, profile: String, settings: app.kleer.settings.AppSettings): SavedList? {
    val key = publicListsKey(profile)
    val saved = PublicLists.decodeSaved(settings.get(key))
    val gone = saved.firstOrNull { it.list.id == list.id } ?: return null
    settings.set(key, PublicLists.encodeSaved(saved - gone).ifEmpty { null })
    return gone
}

/**
 * Each of the profile's lists as a Home row, after "New episodes" and before the addons' rows (the Home rows page
 * moves or hides them like any row). Rows come from [PublicListsStore.cached]; a list not read yet shows the usual
 * loading shelf while it is read, and is left out when reading failed. A TMDB list is left out while there is no
 * usable TMDB key.
 */
internal class PublicListRowsTransform(
    private val settleMs: Long = 8_000,
    private val homeWaitMs: Long = 30_000,
) : HomeRowsTransform {
    override fun create(env: ContentFilterEnv): LiveHomeRows = Live(env)

    @OptIn(ExperimentalCoroutinesApi::class)
    private inner class Live(private val env: ContentFilterEnv) : LiveHomeRows {
        private val rows = MutableStateFlow<List<CatalogRow>>(emptyList())
        override val active = MutableStateFlow(false)
        override val changes: Flow<Unit> = rows.map { }
        private val refreshed = HashSet<String>()

        init {
            val lists = env.profileIds().flatMapLatest { env.settings.flow(publicListsKey(it), "") }
                .map(PublicLists::decodeSaved).distinctUntilChanged()
            val tmdb = env.serviceKeys.state(Service.Tmdb).map { it?.usable == true }
            env.scope.launch {
                combine(lists, PublicListsStore.cached, PublicListsStore.reading, tmdb) { saved, cached, reading, tmdbUsable ->
                    saved.mapNotNull { s ->
                        if (s.list.source == ListSource.Tmdb && !tmdbUsable) return@mapNotNull null
                        HomeRowLabels.register(s.list.rowKey, "${s.list.source.displayName} list", s.name)
                        val titles = cached[s.list.id]?.titles
                        when {
                            !titles.isNullOrEmpty() -> FeatureRows.row(s.list.rowKey, s.name, "", titles.map(ListTitle::toMedia),
                                seeAllPane = PublicListsPage.id)
                            s.list.id in reading -> FeatureRows.row(s.list.rowKey, s.name, "", emptyList(), loading = true)
                            else -> null
                        }
                    }
                }.distinctUntilChanged().collect { next -> rows.value = next; active.value = next.isNotEmpty() }
            }
            env.scope.launch {
                var first = true
                lists.collect { saved ->
                    PublicListsStore.loadFromDisk(saved.map { it.list })
                    if (first) {
                        first = false
                        // Home first: the lists are read again once its own rows have arrived.
                        withTimeoutOrNull(homeWaitMs) { env.core.state.first { s -> s.catalogRows.isNotEmpty() && s.catalogRows.none { it.loading } } }
                        delay(settleMs)
                    }
                    refresh(saved)
                }
            }
        }

        /** Reads each stale list once per run, one after another. */
        private suspend fun refresh(saved: List<SavedList>) {
            for (s in saved) {
                if (!refreshed.add(s.list.id)) continue
                if (!PublicLists.stale(PublicListsStore.cached.value[s.list.id], PublicListsStore.clock())) continue
                if (s.list.source == ListSource.Tmdb && env.serviceKeys.get(Service.Tmdb) == null) { refreshed.remove(s.list.id); continue }
                withTimeoutOrNull(60_000) { PublicListsStore.fetch(s.list, env.serviceKeys) }
            }
        }

        override fun apply(rows: List<CatalogRow>): List<CatalogRow> {
            val mine = this.rows.value
            if (mine.isEmpty()) return rows
            val keys = mine.mapTo(HashSet()) { it.key }
            return mine + rows.filterNot { it.key in keys }
        }
    }
}

/** The app's list rows. */
internal val PublicListRows: HomeRowsTransform = PublicListRowsTransform()

/**
 * "Lists on Home": paste a public MDBList or TMDB list's link (on a TV, from a phone) and it becomes a Home row; each
 * list can be removed here, and moved or hidden on the Home rows page. Per profile.
 */
internal object PublicListsPage : FeaturePane {
    override val id = "public-lists"

    @OptIn(ExperimentalLayoutApi::class)
    @Composable override fun Content(env: FeaturePaneEnv) {
        val profile = env.rememberProfileId()
        val key = remember(profile) { publicListsKey(profile) }
        val text by env.settings.collectAsState(key, "")
        val saved = remember(text) { PublicLists.decodeSaved(text) }
        val cached by PublicListsStore.cached.collectAsState()
        val reading by PublicListsStore.reading.collectAsState()
        val tmdbState by env.serviceKeys.state(Service.Tmdb).collectAsState()
        val tmdbUsable = tmdbState?.usable == true
        val scope = rememberCoroutineScope()
        var draft by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
        var focus by rememberSaveable { mutableStateOf("") }
        val pane = Modifier.widthIn(max = 640.dp).fillMaxWidth()
        androidx.compose.runtime.LaunchedEffect(saved) { PublicListsStore.loadFromDisk(saved.map { it.list }) }

        fun add(link: String) {
            if (busy) return
            busy = true; message = true to PublicListsCopy.Reading
            scope.launch {
                val result = try { addPublicList(link, profile, env.settings, env.serviceKeys) } finally { busy = false }
                message = result
                if (result.first) draft = ""
            }
        }

        FeaturePaneScaffold("Lists on Home", env, subtitle = "Each profile has its own lists.") {
            item(key = "add") {
                Column(pane, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    CinemaText("Paste the link of a public list from MDBList or TMDB, such as award winners. It shows as a row on Home.",
                        style = CinemaStyle.BodyM, muted = true)
                    TvSafeTextField(draft, { draft = it }, label = "List link", placeholder = "mdblist.com/lists/… or themoviedb.org/list/…",
                        input = FieldInput.Link, enabled = !busy, onClear = if (draft.isEmpty()) null else ({ draft = "" }),
                        onImeAction = { if (draft.isNotBlank()) add(draft) })
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        CinemaButton("Add list", { add(draft) }, variant = ButtonVariant.Primary, size = ButtonSize.Compact,
                            enabled = draft.isNotBlank() && !busy)
                        // A list link is long: on a TV a phone pastes it (the same one-time page as for keys and addons).
                        if (env.television) SendFromPhoneAction(true,
                            HandoffForm.Link("Send a list to Kleer", "Paste the link of a public MDBList or TMDB list and send it to the TV.", "List link"),
                            title = "Send a list link from your phone",
                            noNetwork = "This TV isn't on a home network Kleer can share. Type the link with the remote instead.",
                            enabled = !busy) { link -> add(link) }
                    }
                    if (!tmdbUsable) CinemaText("TMDB lists need your TMDB key: add it in Settings, under Service keys. MDBList lists need no key.",
                        style = CinemaStyle.BodyS, muted = true)
                    message?.let { (ok, words) ->
                        InlineBanner(words, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            tone = if (!ok) FeedbackTone.Error else if (words == PublicListsCopy.Reading) FeedbackTone.Info else FeedbackTone.Success)
                    }
                }
            }
            if (saved.isNotEmpty()) item(key = "heading") { CinemaText("Your lists", pane, style = CinemaStyle.TitleS) }
            items(saved, key = { "list:" + it.list.id }) { s ->
                val status = PublicListsCopy.status(s, cached[s.list.id], s.list.id in reading, tmdbUsable)
                Column(pane, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    CinemaListRow(s.name, restorationFocus("remove:" + s.list.id, { focus }) { focus = it }, supporting = status,
                        chevron = false, trailing = { CinemaText("Remove", style = CinemaStyle.BodyS, muted = true) }, onClick = {
                            val gone = removePublicList(s.list, profile, env.settings) ?: return@CinemaListRow
                            env.showMessage("Removed “${gone.name}” from Home", undo = {
                                val now = PublicLists.decodeSaved(env.settings.get(key))
                                if (now.none { it.list.id == gone.list.id }) env.settings.set(key, PublicLists.encodeSaved(now + gone))
                            })
                        })
                }
            }
            if (saved.isNotEmpty()) item(key = "how") {
                Column(pane, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    CinemaText(if (env.television) "OK on a list removes it from Home." else "Tap a list to remove it from Home.",
                        style = CinemaStyle.BodyS, muted = true)
                    CinemaButton("Move or hide rows", { env.openPane(HomeRowsPage.id) },
                        restorationFocus("home-rows", { focus }) { focus = it }, size = ButtonSize.Compact)
                }
            }
        }
    }
}
