package app.kleer.features

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.stringPreferencesKey
import app.kleer.core.CoreFacade
import app.kleer.ui.ButtonSize
import app.kleer.ui.ButtonVariant
import app.kleer.ui.CinemaButton
import app.kleer.ui.CinemaListRow
import app.kleer.ui.CinemaTextField
import app.kleer.ui.EmptyState
import app.kleer.ui.restorationFocus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where the section's list stands. */
internal sealed interface RdListState<out T> {
    data object Loading : RdListState<Nothing>
    class Ready<T>(val items: List<T>) : RdListState<T> { override fun toString() = "Ready([private])" }
    class Problem(val problem: RealDebridProblem) : RdListState<Nothing> { override fun toString() = "Problem($problem)" }
}

/**
 * The account's ready files, fetched when the section opens and on Refresh, kept in memory for the session (no links:
 * a hoster link is unrestricted only when a file is chosen). No background polling.
 */
internal class RealDebridLibrary(private val api: (String) -> RealDebridApi = { RealDebridApi(it) },
    private val io: CoroutineDispatcher = Dispatchers.IO) {
    private val torrentState = MutableStateFlow<RdListState<RdTorrent>?>(null)
    val torrents: StateFlow<RdListState<RdTorrent>?> = torrentState
    private val packs = HashMap<String, MutableStateFlow<RdListState<RdFile>?>>()

    fun pack(id: String): StateFlow<RdListState<RdFile>?> = packs.getOrPut(id) { MutableStateFlow(null) }

    /** Loads the list unless it is already here ([force]: Refresh). */
    suspend fun load(token: String, force: Boolean = false) {
        if (!force && torrentState.value is RdListState.Ready) return
        torrentState.value = RdListState.Loading
        torrentState.value = attempt { api(token).readyTorrents() }
    }

    suspend fun open(token: String, id: String, force: Boolean = false) {
        val state = packs.getOrPut(id) { MutableStateFlow(null) }
        if (!force && state.value is RdListState.Ready) return
        state.value = RdListState.Loading
        state.value = attempt { RealDebridFiles.playable(api(token).torrentInfo(id)) }
    }

    /** The direct link of [file], asked now (links expire). */
    suspend fun link(token: String, file: RdFile): Result<String> = withContext(io) {
        try { Result.success(api(token).unrestrict(requireNotNull(file.link))) }
        catch (e: RealDebridException) { Result.failure(e) }
    }

    fun forget() { torrentState.value = null; packs.clear() }

    private suspend fun <T> attempt(block: () -> List<T>): RdListState<T> = withContext(io) {
        try { RdListState.Ready(block()) }
        catch (e: CancellationException) { throw e }
        catch (e: RealDebridException) { RdListState.Problem(e.problem) }
        catch (_: Exception) { RdListState.Problem(RealDebridProblem.Failed) }
    }

    companion object { @Volatile var shared = RealDebridLibrary() }
}

/** Finds the viewer's token: first from an installed addon's configuration, then a pasted one. Never logged. */
internal object RealDebridKeys {
    @Volatile var forTests: (suspend (FeatureEnv) -> String?)? = null

    /** Whether the last look found a key: lets the Library draw its button at once (TV focus can return to it). */
    @Volatile var known: Boolean = false

    suspend fun find(env: FeatureEnv): String? = (forTests?.invoke(env) ?: fromAddons(env.core)
        ?: RealDebridKey.normalize(runCatching { env.secrets.get(RealDebridKey.SECRET) }.getOrNull())).also { known = it != null }

    /** The installed addons last looked at, and what they gave: asked again only when the addons change. */
    private var looked: Pair<List<String>, String?>? = null

    private suspend fun fromAddons(core: CoreFacade): String? {
        val addons = core.state.value.addons.filter { it.supportsConfiguration && it.enabled }
        val keys = addons.map { it.key }
        looked?.takeIf { it.first == keys }?.let { return it.second }
        val urls = addons.mapNotNull { runCatching { core.configurationUrl(it.key) }.getOrNull() }
        return RealDebridKey.discover(urls).also { looked = keys to it }
    }
}

/**
 * Starts a direct link in Kleer's player. Not wired yet: the player's start goes through the core, which needs a
 * catalog title (see the branch report). Returns false when it could not start.
 */
internal fun interface RealDebridPlayer {
    fun play(env: FeatureEnv, fileId: String, name: String, link: String, resumeMs: Long): Boolean
    companion object { @Volatile var current: RealDebridPlayer = RealDebridPlayer { _, _, _, _, _ -> false } }
}

internal fun realDebridResumeKey() = stringPreferencesKey("real_debrid_places")

internal fun problemWords(problem: RealDebridProblem): Pair<String, String> = when (problem) {
    RealDebridProblem.BadKey -> "Real-Debrid did not accept the key" to "Paste a new key in Settings > Browsing, or set up Comet again."
    RealDebridProblem.RateLimited -> "Real-Debrid asked Kleer to slow down" to "Wait a minute, then choose Refresh."
    RealDebridProblem.Offline -> "Can't reach Real-Debrid" to "Check the connection, then choose Refresh."
    RealDebridProblem.Failed -> "Real-Debrid didn't answer properly" to "Try Refresh in a moment."
}

/** In the Library, beside its chips: opens the section. Draws nothing for a viewer without a key. */
@Composable internal fun RealDebridLibraryButton(modifier: Modifier = Modifier) {
    val env = LocalFeatureHost.current?.env ?: return
    val hasKey by produceState(RealDebridKeys.known, env) { value = RealDebridKeys.find(env) != null }
    if (!hasKey) return
    CinemaButton("Real-Debrid", { env.openPane(RealDebridPane.id) }, modifier, variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
}

/** The section: the account's ready torrents (no argument), or one torrent's files (its id). */
internal object RealDebridPane : FeaturePane {
    override val id = "real-debrid"
    @Composable override fun Content(env: FeaturePaneEnv) {
        val library = RealDebridLibrary.shared
        val scope = rememberCoroutineScope()
        val token by produceState<String?>(null, env) { value = RealDebridKeys.find(env) ?: "" }
        val torrentId = env.argument
        val state by (if (torrentId == null) library.torrents else library.pack(torrentId)).collectAsState()
        var focus by rememberSaveable { mutableStateOf("first") }
        val resume = remember(env) { RealDebridResume({ env.settings.get(realDebridResumeKey()) }, { env.settings.set(realDebridResumeKey(), it) }) }
        LaunchedEffect(token, torrentId) {
            val key = token?.takeIf { it.isNotEmpty() } ?: return@LaunchedEffect
            if (torrentId == null) library.load(key) else library.open(key, torrentId)
        }
        fun refresh() { val key = token?.takeIf { it.isNotEmpty() } ?: return
            scope.launch { if (torrentId == null) library.load(key, force = true) else library.open(key, torrentId, force = true) } }
        val name = (library.torrents.value as? RdListState.Ready)?.items?.firstOrNull { it.id == torrentId }
        FeaturePaneScaffold(if (torrentId == null) "Your Real-Debrid files" else name?.let { ReadableName.of(it.filename, it.bytes).headline } ?: "Files",
            env, subtitle = if (torrentId == null) "Ready to play, newest first" else null) {
            item(key = "refresh") {
                CinemaButton("Refresh", ::refresh, restorationFocus("refresh", { focus }) { focus = it }, variant = ButtonVariant.Ghost,
                    size = ButtonSize.Compact, icon = Icons.Default.Refresh)
            }
            when (val s = state) {
                null, RdListState.Loading -> if (token == "") item(key = "no-key") {
                    EmptyState("No Real-Debrid key", "Set up Comet with Real-Debrid, or paste a key in Settings > Browsing.")
                } else item(key = "loading") { EmptyState("Loading your files", "Asking Real-Debrid…") }
                is RdListState.Problem -> item(key = "problem") {
                    val (title, message) = problemWords(s.problem)
                    EmptyState(title, message)
                }
                is RdListState.Ready<*> -> if (s.items.isEmpty()) item(key = "empty") {
                    EmptyState(if (torrentId == null) "Nothing in your Real-Debrid account yet" else "No video files here",
                        if (torrentId == null) "Files you add on real-debrid.com or another device show up here." else "This download holds no video Kleer can play.")
                } else if (torrentId == null) {
                    @Suppress("UNCHECKED_CAST")
                    items((s.items as List<RdTorrent>), key = { it.id }) { torrent ->
                        val readable = ReadableName.of(torrent.filename, torrent.bytes)
                        CinemaListRow(readable.headline, restorationFocus(torrent.id, { focus }) { focus = it }.widthIn(max = 640.dp).fillMaxWidth(),
                            supporting = readable.detail, onClick = { env.openPane(RealDebridPane.id, torrent.id) })
                    }
                } else {
                    @Suppress("UNCHECKED_CAST")
                    items((s.items as List<RdFile>), key = { "f" + it.id }) { file ->
                        val fileId = RealDebridResume.fileId(torrentId, file.id)
                        val readable = ReadableName.of(file.name, file.bytes)
                        val place = resume.place(fileId)
                        val supporting = listOfNotNull(readable.detail, "Watched".takeIf { place?.finished == true },
                            place?.takeIf { it.resumable }?.let { "Resumes at " + clock(it.positionMs) }).joinToString(" · ")
                        CinemaListRow(readable.headline, restorationFocus(fileId, { focus }) { focus = it }.widthIn(max = 640.dp).fillMaxWidth(),
                            supporting = supporting, onClick = {
                                val key = token?.takeIf { it.isNotEmpty() } ?: return@CinemaListRow
                                scope.launch {
                                    library.link(key, file).onSuccess { link ->
                                        val from = place?.takeIf { it.resumable }?.positionMs ?: 0
                                        if (!RealDebridPlayer.current.play(env, fileId, readable.headline, link, from))
                                            env.showMessage("Kleer's player can't take Real-Debrid files yet")
                                    }.onFailure { error -> env.showMessage(problemWords((error as? RealDebridException)?.problem ?: RealDebridProblem.Failed).first) }
                                }
                            })
                    }
                }
            }
        }
    }

    private fun clock(ms: Long): String { val s = ms / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }
}

/** Settings > Browsing: paste a Real-Debrid key, when no installed addon carries one. */
internal object RealDebridKeyPane : FeaturePane {
    override val id = "real-debrid-key"
    @Composable override fun Content(env: FeaturePaneEnv) {
        val scope = rememberCoroutineScope()
        var text by remember { mutableStateOf("") }
        var saved by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(env) { saved = RealDebridKey.normalize(env.secrets.get(RealDebridKey.SECRET)) }
        FeaturePaneScaffold("Real-Debrid key", env, subtitle = saved?.let { "Saved: " + RealDebridKey.masked(it) }
            ?: "Get it from real-debrid.com/apitoken. It is sent only to Real-Debrid.") {
            item(key = "field") {
                CinemaTextField(text, { text = it }, "API key", Modifier.widthIn(max = 640.dp).fillMaxWidth(),
                    visualTransformation = PasswordVisualTransformation(), imeAction = ImeAction.Done)
            }
            item(key = "save") {
                CinemaButton("Save", {
                    val key = RealDebridKey.normalize(text)
                    if (key == null) env.showMessage("That doesn't look like a Real-Debrid key")
                    else scope.launch {
                        runCatching { env.secrets.set(RealDebridKey.SECRET, key) }
                            .onSuccess { RealDebridLibrary.shared.forget(); saved = key; text = ""; env.showMessage("Real-Debrid key saved") }
                            .onFailure { env.showMessage("The key could not be saved. Try again.") }
                    }
                })
            }
            if (saved != null) item(key = "remove") {
                CinemaButton("Remove key", { scope.launch { runCatching { env.secrets.set(RealDebridKey.SECRET, null) }; RealDebridLibrary.shared.forget(); saved = null } },
                    variant = ButtonVariant.Ghost)
            }
        }
    }
}
