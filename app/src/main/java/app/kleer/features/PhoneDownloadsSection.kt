package app.kleer.features

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import app.kleer.browse.rankedSources
import app.kleer.core.CoreCommand
import app.kleer.core.CoreFacade
import app.kleer.core.MediaItem
import app.kleer.core.VideoInfo
import app.kleer.settings.AppSettings
import app.kleer.settings.collectAsState
import app.kleer.ui.ButtonSize
import app.kleer.ui.ButtonVariant
import app.kleer.ui.CinemaButton
import app.kleer.ui.CinemaListRow
import app.kleer.ui.EmptyState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import app.kleer.playback.DirectSource
import java.io.File

internal fun downloadsKey() = stringPreferencesKey("phone_downloads")
/** Off: downloads wait for Wi-Fi (an unmetered network). Device-wide. */
internal val downloadOverMobileKey = booleanPreferencesKey("download_over_mobile_data")

/** Starts a finished download in Kleer's player as a local direct source (FeaturePaneEnv.playDirect); tests put a recorder here. */
internal fun interface DownloadPlayer {
    fun play(env: FeaturePaneEnv, source: DirectSource)
    companion object {
        val Direct = DownloadPlayer { env, source -> env.playDirect(source) }
        @Volatile var current: DownloadPlayer = Direct
    }
}

/**
 * A finished download as a direct source: the file on this phone (no connection needed, nothing sent to the core or
 * any addon), starting where it was left. Where the player leaves it is kept on the download ([DownloadStore.position]);
 * played to the end, it is kept as watched.
 */
internal fun downloadSource(record: DownloadRecord, file: File, store: DownloadStore, ended: () -> Unit = {}, changed: () -> Unit = {}): DirectSource =
    DirectSource(android.net.Uri.fromFile(file).toString(), record.title, record.episodeLabel, record.resumeAt ?: 0, record.key,
        fileName = file.name, onProgress = { at ->
            if (store.get(record.key)?.fileName != record.fileName) return@DirectSource
            store.position(at.stableId, if (at.ended && at.durationMs > 0) at.durationMs else at.positionMs, at.durationMs)
            changed()
            if (at.ended) ended()
        }, catalog = app.kleer.playback.NowPlaying(record.type, record.metaId, record.videoId))

/** The process's downloads: the store, the system's transfers, and starting one. */
internal object PhoneDownloads {
    @Volatile var transfers: Transfers? = null
    @Volatile var store: DownloadStore? = null
    /** Bumped when the list changes, so the Downloads page redraws. */
    val changes = MutableStateFlow(0)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun install(settings: AppSettings, transfers: Transfers) {
        this.transfers = transfers
        store = DownloadStore({ settings.get(downloadsKey()) }, { settings.set(downloadsKey(), it) })
    }

    /** Once per process, off the main thread: orphan files and records are put right. */
    fun reconcileAtStart(settings: AppSettings) {
        scope.launch {
            settings.awaitLoaded()
            val s = store ?: return@launch; val t = transfers ?: return@launch
            withContext(Dispatchers.IO) { s.reconcile(t) }
            changes.value++
        }
    }

    fun refresh(core: CoreFacade, settings: AppSettings) {
        val s = store ?: return; val t = transfers ?: return
        s.refresh(t) { expired -> scope.launch { start(core, settings, expired, again = true) } }
        changes.value++
    }

    /**
     * Picks the source (the one Play would start when it is a direct link), asks for its link now, and hands it to
     * the system. Answers the words to show.
     */
    suspend fun start(core: CoreFacade, settings: AppSettings, record: DownloadRecord, again: Boolean = false): String {
        val s = store ?: return "Downloads aren't available"
        val t = transfers ?: return "Downloads aren't available"
        val token = s.reserve(record.key, record.state == DownloadState.Failed, again)
            ?: return "Already handled in Downloads"
        return try {
            enqueue(core, settings, record, again, s, t, token).also { result ->
                if (again && s.owns(record.key, token)) s.settleRestart(record.key, result)
            }
        } finally { s.release(record.key, token) }
    }

    private suspend fun enqueue(core: CoreFacade, settings: AppSettings, record: DownloadRecord, again: Boolean,
        s: DownloadStore, t: Transfers, token: Any): String {
        if (!withContext(Dispatchers.IO) { t.online() }) return "No connection. Try again when the phone is online"
        var snapshot = core.state.value
        fun groups() = snapshot.streams.filter { it.type == record.type && it.videoId == record.videoId }
        if (again || groups().isEmpty() || groups().any { it.loading }) {
            core.dispatchWithResult(CoreCommand.LoadStreams(record.type, record.metaId, record.videoId, forceReload = again))
            snapshot = withTimeoutOrNull(15_000) { core.state.first { st ->
                val g = st.streams.filter { it.type == record.type && it.videoId == record.videoId }
                st.selectedVideoId == record.videoId && g.isNotEmpty() && g.none { it.loading } } } ?: core.state.value
        }
        val ceiling = settings.get(Comfort.quality, 0)
        val ranked = rankedSources(groups()).filter { ceiling == 0 || (it.display.quality.resolution ?: Int.MAX_VALUE) <= ceiling }
        val source = downloadableSource(ranked, null) { true }
        if (source == null) {
            changes.value++
            if (ceiling != 0) return "No direct download at ${ceiling}p or lower"
            return if (again) "The source's link expired" else "This source can't be downloaded"
        }
        val size = source.display.quality.sizeBytes
        if (!hasRoomFor(size, withContext(Dispatchers.IO) { t.freeBytes() })) return "Not enough space on the phone"
        val url = downloadUrl(source.stream)!!
        val name = DownloadRecord.fileNameFor(record.key + "/" + java.util.UUID.randomUUID(), url.substringBefore('?').substringAfterLast('.', "").takeIf { it.length in 2..4 })
        val mobile = settings.get(downloadOverMobileKey, false)
        val id = withContext(Dispatchers.IO) {
            if (!s.owns(record.key, token)) return@withContext -1L
            t.enqueue(TransferRequest(url, downloadHeaders(source.stream).orEmpty(), name, record.title, record.episodeLabel, mobile))
        }
        if (id < 0) return "The download could not start"
        val accepted = s.publish(record.copy(fileName = name, systemId = id, state = DownloadState.Queued, reason = null, bytes = 0,
            totalBytes = size ?: -1, createdAt = if (record.createdAt > 0) record.createdAt else System.currentTimeMillis()), token)
        if (!accepted) {
            withContext(Dispatchers.IO) { t.remove(id); t.deleteFile(name) }
            return "Download cancelled"
        }
        changes.value++
        return if (mobile) "Downloading ${record.title}" else "Downloading ${record.title} over Wi-Fi"
    }

    fun begin(env: FeatureEnv, type: String, media: MediaItem, episode: VideoInfo?) {
        val videoId = episode?.id ?: media.id
        val label = episode?.let { e -> if (e.season != null && e.episode != null) "S${e.season} E${e.episode} · ${e.title}" else e.title }
        val record = DownloadRecord(DownloadRecord.keyOf(type, media.id, videoId), type, media.id, videoId, media.name, label,
            media.poster, "", -1, DownloadState.Queued)
        val profile = env.profileId
        scope.launch {
            env.showMessage(start(env.core, env.settings, record))
            if (episode != null && env.settings.get(Comfort.next, false) && env.profileId == profile &&
                store?.get(record.key)?.state == DownloadState.Queued && app.kleer.features.kids.KidsGate.shows(type, media.id)) {
                val next = app.kleer.browse.nextEpisode(media, videoId)?.takeUnless { it.watched } ?: return@launch
                val key = DownloadRecord.keyOf(type, media.id, next.id)
                if (store?.get(key) == null) {
                    val following = record.copy(key = key, videoId = next.id, episodeLabel = app.kleer.browse.episodeLabel(next))
                    env.showMessage(start(env.core, env.settings, following))
                }
            }
        }
    }

    fun retry(env: FeatureEnv, record: DownloadRecord) {
        scope.launch { env.showMessage(start(env.core, env.settings, record.copy(attempts = 0))) }
    }

    /**
     * Plays a finished download from its file. A file that is gone (removed by hand, or the storage was wiped) turns
     * the download into a failed one the viewer can download again or remove; nothing is played.
     */
    fun play(env: FeaturePaneEnv, record: DownloadRecord) {
        if (app.kleer.features.kids.KidsGate.refuses(record.type, record.metaId)) return
        val s = store ?: return; val t = transfers ?: return
        val file = t.fileOf(record.fileName)
        if (file == null || !file.isFile) {
            s.update(record.key) { it.copy(state = DownloadState.Failed, reason = MissingFile, systemId = -1, bytes = 0) }
            changes.value++
            env.showMessage("This download is no longer on the phone")
            return
        }
        DownloadPlayer.current.play(env, downloadSource(record, file, s, ended = {
            scope.launch {
                if (env.settings.get(Comfort.delete, false) && s.get(record.key)?.fileName == record.fileName &&
                    app.kleer.features.kids.KidsGate.shows(record.type, record.metaId)) remove(record.key)
            }
        }) { changes.value++ })
    }

    /** Why a finished download can't play: its file is gone. */
    const val MissingFile = "The file is no longer on the phone"

    fun remove(key: String) {
        val s = store ?: return; val t = transfers ?: return
        val r = s.get(key) ?: return
        s.remove(key)
        changes.value++
        scope.launch(Dispatchers.IO) {
            if (r.systemId >= 0) t.remove(r.systemId)
            t.deleteFile(r.fileName)

        }
    }


}

/** A film's "Download" button on phones. */
internal object DownloadTitleAction : TitleAction {
    override val key = "download"
    override val placement = Placement.PhoneOnly
    @Composable override fun button(target: TitleTarget, env: FeatureEnv): TitleButton? {
        if (target.media.type != "movie" || PhoneDownloads.store == null) return null
        val revision by PhoneDownloads.changes.collectAsState()
        val existing = remember(revision, target.media.id) { PhoneDownloads.store?.get(target.media.id) }
        if (existing != null) return TitleButton("View in Downloads", app.kleer.ui.KleerIcons.Download,
            "View ${target.media.name} in Downloads") { env.openPane(DownloadsPane.id) }
        return TitleButton("Download", app.kleer.ui.KleerIcons.Download, "Download ${target.media.name} to watch offline") {
            PhoneDownloads.begin(env, "movie", target.media, null)
        }
    }
}

/** An episode's "Download" line in its hold sheet on phones. */
internal object DownloadEpisodeAction : EpisodeAction {
    override val key = "download-episode"
    override val placement = Placement.PhoneOnly
    override fun action(series: MediaItem, episode: VideoInfo, env: FeatureEnv): EpisodeActionItem? {
        val store = PhoneDownloads.store ?: return null
        if (store.get(DownloadRecord.keyOf("series", series.id, episode.id)) != null) return null
        return EpisodeActionItem("Download") { PhoneDownloads.begin(env, "series", series, episode) }
    }
}

/** The Library's "Downloads" button on phones (hidden on TV). */
@Composable internal fun DownloadsLibraryButton(modifier: Modifier = Modifier) {
    val env = LocalFeatureHost.current?.env ?: return
    if (env.television || PhoneDownloads.store == null) return
    CinemaButton("Downloads", { env.openPane(DownloadsPane.id) }, modifier, variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
}

/** The Downloads section: what is kept on this phone. */
internal object DownloadsPane : FeaturePane {
    override val id = "downloads"
    @Composable override fun Content(env: FeaturePaneEnv) {
        val tick by PhoneDownloads.changes.collectAsState()
        var poll by remember { mutableIntStateOf(0) }
        LaunchedEffect(Unit) { while (true) { withContext(Dispatchers.IO) { PhoneDownloads.store?.let { PhoneDownloads.refresh(env.core, env.settings) } }; poll++; delay(1_000) } }
        val store = PhoneDownloads.store
        // Downloads belong to the phone, not a profile: a kids profile sees (and plays) only the titles it may open.
        var lookups by remember { mutableIntStateOf(0) }
        LaunchedEffect(Unit) { app.kleer.features.kids.KidsGate.lookupChanges.collect { lookups++ } }
        val all = remember(tick, poll) { store?.all().orEmpty() }
        val list = remember(all, lookups) { app.kleer.features.kids.KidsGate.downloads(all) }
        val wanted = remember(all) { all.map { it.type to it.metaId }.distinct() }
        LaunchedEffect(wanted) { app.kleer.features.kids.KidsGate.want(wanted) }
        val used = remember(tick, poll) { store?.usedBytes() ?: 0 }
        var confirmation by remember { mutableStateOf<List<String>?>(null) }
        confirmation?.let { keys ->
            app.kleer.ui.CinemaSheet("Remove ${keys.size} downloads from this phone?", { confirmation = null }) { dismiss ->
                app.kleer.ui.CinemaText("This removes ${sizeWords(used)} across all profiles.")
                app.kleer.ui.SheetRow("Cancel", dismiss)
                app.kleer.ui.SheetRow("Remove all", {
                    dismiss()
                    val current = store?.all().orEmpty()
                    if (current.map { it.key } == keys && app.kleer.features.kids.KidsGate.downloads(current).size == keys.size)
                        keys.forEach(PhoneDownloads::remove)
                    else env.showMessage("Downloads changed. Review them before removing.")
                }, danger = true)
            }
        }
        FeaturePaneScaffold("Downloads", env, subtitle = if (list.isEmpty()) null else "${sizeWords(used)} used on this phone") {
            if (list.isEmpty()) item(key = "empty") {
                EmptyState("Nothing downloaded yet", "On a film’s page choose More → Download, or hold an episode and choose Download.")
            } else {
                item(key = "offline-note") {
                    EmptyState("Watch without a connection", "Subtitles inside the file work offline. Subtitles from addons need a connection.")
                }
                items(list, key = { it.key }) { record ->
                    val name = listOfNotNull(record.title, record.episodeLabel).joinToString(" · ")
                    val action: (() -> Unit)? = when (record.state) {
                        DownloadState.Done -> { { PhoneDownloads.play(env, record) } }
                        DownloadState.Failed -> { { PhoneDownloads.retry(env, record) } }
                        else -> null
                    }
                    CinemaListRow(name, Modifier.widthIn(max = 640.dp).fillMaxWidth(), supporting = downloadStatusWords(record),
                        chevron = action != null, onClick = action)
                    CinemaButton(if (record.state == DownloadState.Failed) "Remove" else "Remove download", { PhoneDownloads.remove(record.key) },
                        variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
                }
                // Not while some are hidden from this profile: it would remove those too.
                if (list.size == all.size) item(key = "remove-all") {
                    CinemaButton("Remove all downloads", { confirmation = list.map { it.key } }, variant = ButtonVariant.Ghost, size = ButtonSize.Compact)
                }
            }
        }
    }
}


/** The "Download over mobile data" row for this lane's Settings card (phones only). */
@Composable internal fun DownloadOverMobileRow(env: SettingsSlotEnv) {
    if (env.television) return
    app.kleer.ui.ChoiceRow("Download quality", env.settings.collectAsState(Comfort.quality, 0).value,
        listOf("Automatic" to 0, "Up to 720p" to 720, "Up to 1080p" to 1080, "Up to 4K" to 2160),
        app.kleer.ui.KleerIcons.Download) { env.settings.set(Comfort.quality, it) }
    ComfortSwitch(env, Comfort.next, "Download next episode", "Queue one more unwatched episode with each episode you download")
    ComfortSwitch(env, Comfort.delete, "Delete finished downloads", "Remove the offline file when playback reaches the end")
    val on by env.settings.collectAsState(downloadOverMobileKey, false)
    CinemaListRow("Download over mobile data", supporting = if (on) "On" else "Off: downloads wait for Wi-Fi",
        role = Role.Switch, trailing = { Switch(on, null) }, onClick = { env.settings.set(downloadOverMobileKey, !on) })
}
