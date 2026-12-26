package app.kleer.features

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.stringPreferencesKey
import app.kleer.core.CoreFacade
import app.kleer.playback.DirectSource
import app.kleer.settings.profileKeyName
import app.kleer.ui.FieldInput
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

    /** A hash of the token the lists were fetched with: another key (another account) never sees them. */
    private var tokenHash: String? = null
    private fun keep(token: String) {
        val hash = hashOf(token)
        if (tokenHash != null && tokenHash != hash) forget()
        tokenHash = hash
    }

    /** Loads the list unless it is already here ([force]: Refresh). */
    suspend fun load(token: String, force: Boolean = false) {
        keep(token)
        if (!force && torrentState.value is RdListState.Ready) return
        torrentState.value = RdListState.Loading
        torrentState.value = attempt { api(token).readyTorrents() }
    }

    suspend fun open(token: String, id: String, force: Boolean = false) {
        keep(token)
        val state = packs.getOrPut(id) { MutableStateFlow(null) }
        if (!force && state.value is RdListState.Ready) return
        state.value = RdListState.Loading
        state.value = attempt { RealDebridFiles.playable(api(token).torrentInfo(id)) }
    }

    /**
     * The direct link of [file], asked now (links expire). Fails with [WrongFile] when Real-Debrid names another file
     * than the one chosen. Never throws (other than cancellation).
     */
    suspend fun link(token: String, file: RdFile): Result<String> = try {
        withContext(io) {
            val link = file.link ?: throw RealDebridException(RealDebridProblem.Failed)
            val got = api(token).unrestrictFile(link)
            if (got.filename != null && !got.filename.equals(file.name, ignoreCase = true)) throw WrongFile()
            Result.success(got.download)
        }
    } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }

    /** Real-Debrid's link is for another file than the one chosen. */
    class WrongFile : Exception("WrongFile")

    fun forget() { torrentState.value = null; packs.clear(); tokenHash = null }

    private suspend fun <T> attempt(block: () -> List<T>): RdListState<T> = withContext(io) {
        try { RdListState.Ready(block()) }
        catch (e: CancellationException) { throw e }
        catch (e: RealDebridException) { RdListState.Problem(e.problem) }
        catch (_: Exception) { RdListState.Problem(RealDebridProblem.Failed) }
    }

    companion object {
        @Volatile var shared = RealDebridLibrary()
        internal fun hashOf(token: String): String = java.security.MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

/** Who may see the section. Every profile for now; a kids or PIN feature sets [rule] to hide it for a profile. */
internal object RealDebridSection {
    @Volatile var rule: (profileId: String) -> Boolean = { true }
    fun allowed(profileId: String): Boolean = rule(profileId)
}

/** Finds the viewer's token: first from an installed addon's configuration, then a pasted one. Never logged. */
internal object RealDebridKeys {
    @Volatile var forTests: (suspend (FeatureEnv) -> String?)? = null

    /** Whether the last look found a key: lets the Library draw its button at once (TV focus can return to it). */
    @Volatile var known: Boolean = false

    suspend fun find(env: FeatureEnv): String? = candidates(env).firstOrNull()

    /** Keys to try, in order: a pasted key first (the viewer chose it), then an installed addon's. */
    suspend fun candidates(env: FeatureEnv): List<String> {
        val pasted = RealDebridKey.normalize(runCatching { env.secrets.get(RealDebridKey.SECRET) }.getOrNull())
        val found = forTests?.invoke(env) ?: fromAddons(env.core)
        return listOfNotNull(pasted, found).distinct().also { known = it.isNotEmpty() }
    }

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

/** Starts a file in Kleer's player as a direct source (FeaturePaneEnv.playDirect); tests put a recorder here. */
internal fun interface RealDebridPlayer {
    fun play(env: FeaturePaneEnv, source: DirectSource)
    companion object {
        val Direct = RealDebridPlayer { env, source -> env.playDirect(source) }
        @Volatile var current: RealDebridPlayer = Direct
    }
}

/** Where each file was left, per profile (one profile's places never show on another). */
internal fun realDebridResumeKey(profileId: String) = stringPreferencesKey(profileKeyName(profileId, "real_debrid_places"))

internal fun problemWords(problem: RealDebridProblem): Pair<String, String> = when (problem) {
    RealDebridProblem.BadKey -> "Real-Debrid did not accept the key" to "Paste a new key in Settings > Browsing, or set up Comet again."
    RealDebridProblem.Refused -> "Real-Debrid refused this request" to "Check your account on real-debrid.com, then choose Refresh."
    RealDebridProblem.RateLimited -> "Real-Debrid asked Kleer to slow down" to "Wait a minute, then choose Refresh."
    RealDebridProblem.Offline -> "Can't reach Real-Debrid" to "Check the connection, then choose Refresh."
    RealDebridProblem.Failed -> "Real-Debrid didn't answer properly" to "Try Refresh in a moment."
}

/** In the Library, at the end of its chips: opens the section. Shown only when [rememberRealDebridButtonShown]. */
@Composable internal fun RealDebridLibraryButton(modifier: Modifier = Modifier) {
    val env = LocalFeatureHost.current?.env ?: return
    CinemaButton("Real-Debrid", { env.openPane(RealDebridPane.id) }, modifier, variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
}

/** Whether the Library shows the Real-Debrid button: the profile may see the section and a key is known. */
@Composable internal fun rememberRealDebridButtonShown(): Boolean {
    val env = LocalFeatureHost.current?.env ?: return false
    // Read again once the settings are read: the rule refuses until then (a kids profile is not known before).
    val loaded by env.settings.loaded.collectAsState()
    if (!RealDebridSection.allowed(env.rememberProfileId()) || !loaded) return false
    val hasKey by produceState(RealDebridKeys.known, env) { value = RealDebridKeys.find(env) != null }
    return hasKey
}

/** The section: the account's ready torrents (no argument), or one torrent's files (its id). */
internal object RealDebridPane : FeaturePane {
    override val id = "real-debrid"
    @Composable override fun Content(env: FeaturePaneEnv) {
        val library = RealDebridLibrary.shared
        val scope = rememberCoroutineScope()
        val profile = env.rememberProfileId()
        if (!RealDebridSection.allowed(profile)) { LaunchedEffect(Unit) { env.back() }; return }
        var token by remember(env) { mutableStateOf<String?>(null) }
        val torrentId = env.argument
        val state by (if (torrentId == null) library.torrents else library.pack(torrentId)).collectAsState()
        var focus by rememberSaveable { mutableStateOf("") }
        // Wait for the list before choosing an initial row. A saved selection (including Refresh)
        // takes priority on Back, or if the viewer moved while the list was loading.
        @Composable fun rowFocus(key: String, first: Boolean) = restorationFocus(key, {
            if (env.television && first && focus.isEmpty()) key else focus
        }) { focus = it }
        val resume = remember(env, profile) {
            RealDebridResume({ env.settings.get(realDebridResumeKey(profile)) }, { env.settings.set(realDebridResumeKey(profile), it) })
        }
        // The file being unrestricted now: one at a time, and its row says so.
        var getting by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(env, torrentId) {
            // A pasted key first; when Real-Debrid rejects a key, the next one is tried.
            val keys = RealDebridKeys.candidates(env)
            if (keys.isEmpty()) { token = ""; return@LaunchedEffect }
            for ((index, key) in keys.withIndex()) {
                token = key
                if (torrentId == null) library.load(key, force = index > 0) else library.open(key, torrentId, force = index > 0)
                val now = (if (torrentId == null) library.torrents.value else library.pack(torrentId).value) as? RdListState.Problem
                if (now?.problem != RealDebridProblem.BadKey) break
            }
        }
        fun refresh() { val key = token?.takeIf { it.isNotEmpty() } ?: return
            scope.launch { if (torrentId == null) library.load(key, force = true) else library.open(key, torrentId, force = true) } }
        val name = (library.torrents.value as? RdListState.Ready)?.items?.firstOrNull { it.id == torrentId }
        FeaturePaneScaffold(if (torrentId == null) "Your Real-Debrid files" else name?.let { ReadableName.of(it.filename, it.bytes).headline } ?: "Files",
            env, subtitle = if (torrentId == null) "Ready to play, newest first" else null) {
            item(key = "refresh") {
                val noRows = state is RdListState.Problem || (state as? RdListState.Ready<*>)?.items?.isEmpty() == true
                CinemaButton("Refresh", ::refresh, rowFocus("refresh", noRows), variant = ButtonVariant.Ghost,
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
                    itemsIndexed(s.items as List<RdTorrent>, key = { _, it -> it.id }) { index, torrent ->
                        val readable = ReadableName.of(torrent.filename, torrent.bytes)
                        CinemaListRow(readable.headline, rowFocus(torrent.id, index == 0).widthIn(max = 640.dp).fillMaxWidth(),
                            supporting = readable.detail, onClick = { env.openPane(RealDebridPane.id, torrent.id) })
                    }
                } else {
                    @Suppress("UNCHECKED_CAST")
                    itemsIndexed(s.items as List<RdFile>, key = { _, it -> "f" + it.id }) { index, file ->
                        val fileId = RealDebridResume.fileId(torrentId, file.id)
                        val readable = ReadableName.of(file.name, file.bytes)
                        val place = resume.place(fileId)
                        val supporting = when {
                            file.link == null -> "Can't be played: Real-Debrid packed it with other files"
                            getting == fileId -> "Getting the file…"
                            else -> listOfNotNull(readable.detail, "Watched".takeIf { place?.finished == true },
                                place?.takeIf { it.resumable }?.let { "Resumes at " + clock(it.positionMs) }).joinToString(" · ")
                        }
                        CinemaListRow(readable.headline, rowFocus(fileId, index == 0).widthIn(max = 640.dp).fillMaxWidth(),
                            supporting = supporting, onClick = {
                                val key = token?.takeIf { it.isNotEmpty() } ?: return@CinemaListRow
                                if (file.link == null) { env.showMessage("This file can't be played from Real-Debrid"); return@CinemaListRow }
                                if (getting != null) return@CinemaListRow
                                getting = fileId
                                scope.launch {
                                    try {
                                        library.link(key, file).onSuccess { link ->
                                            val from = place?.takeIf { it.resumable }?.positionMs ?: 0
                                            RealDebridPlayer.current.play(env, DirectSource(link, readable.headline, readable.detail, from, fileId,
                                                fileName = file.name,
                                                onProgress = { at ->
                                                    // Played to the end: kept as finished, so the row says "Watched".
                                                    val position = if (at.ended && at.durationMs > 0) at.durationMs else at.positionMs
                                                    resume.record(at.stableId, position, at.durationMs)
                                                },
                                                refresh = { library.link(key, file).getOrNull() }))
                                        }.onFailure { error -> env.showMessage(linkProblem(error)) }
                                    } finally { getting = null }
                                }
                            })
                    }
                }
            }
        }
    }

    private fun linkProblem(error: Throwable): String = when (error) {
        is RealDebridLibrary.WrongFile -> "Real-Debrid gave a different file. Choose Refresh, then try again."
        is RealDebridException -> problemWords(error.problem).first
        else -> problemWords(RealDebridProblem.Failed).first
    }

    private fun clock(ms: Long): String { val s = ms / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }
}

/** Settings > Browsing: paste a Real-Debrid key, when no installed addon carries one. */
internal object RealDebridKeyPane : FeaturePane {
    override val id = "real-debrid-key"
    @Composable override fun Content(env: FeaturePaneEnv) {
        if (!RealDebridSection.allowed(env.rememberProfileId())) { LaunchedEffect(Unit) { env.back() }; return }
        val scope = rememberCoroutineScope()
        var text by remember { mutableStateOf("") }
        var saved by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(env) { saved = RealDebridKey.normalize(env.secrets.get(RealDebridKey.SECRET)) }
        FeaturePaneScaffold("Real-Debrid key", env, subtitle = saved?.let { "Saved: " + RealDebridKey.masked(it) }
            ?: "Get it from real-debrid.com/apitoken. It is sent only to Real-Debrid.") {
            item(key = "field") {
                // A password keyboard (never learns the key). On a TV the typed text shows, so a 40-character key
                // typed with the remote can be checked.
                CinemaTextField(text, { text = it }, "API key", Modifier.widthIn(max = 640.dp).fillMaxWidth(),
                    visualTransformation = if (env.television) VisualTransformation.None else PasswordVisualTransformation(),
                    imeAction = ImeAction.Done, input = FieldInput.Password)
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
