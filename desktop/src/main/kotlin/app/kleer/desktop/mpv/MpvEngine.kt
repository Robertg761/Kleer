package app.kleer.desktop.mpv

import app.kleer.desktop.DesktopWindow
import app.kleer.desktop.Platform
import app.kleer.playback.*
import app.kleer.playback.torrent.ReadAheadPolicy
import app.kleer.playback.torrent.TorrentReadException
import app.kleer.playback.torrent.TorrentReadFailure
import app.kleer.playback.torrent.TorrentSession
import app.kleer.playback.torrent.TorrentSessionCoordinator
import app.kleer.playback.torrent.TorrentSessionException
import app.kleer.playback.torrent.TorrentSessionFailure
import app.kleer.playback.torrent.TorrentSessionState
import app.kleer.playback.torrent.TorrentSelection
import app.kleer.playback.torrent.TorrentSource
import app.kleer.core.ImportedSource
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*

/**
 * [PlaybackEngine] on libmpv. Direct links go to mpv as they are (with the addon's request headers); torrents are
 * read through Kleer's own verified torrent session and handed to mpv over [TorrentHttpStream]. Video is drawn into
 * the player screen's window ([DesktopVideo]), or into mpv's own window when no surface shows up.
 *
 * Public calls and listener callbacks run on the main (Swing) dispatcher, as the controller expects.
 */
class MpvEngine internal constructor(
    private val cacheDir: File,
    private val sessions: TorrentSessionCoordinator = TorrentSessionCoordinator.shared,
    private val newPlayer: () -> Mpv,
) : PlaybackEngine {
    constructor(cacheDir: File) : this(cacheDir, newPlayer = { Mpv.create() })

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var mpv: Mpv? = null
    private var loudness: MpvLoudness? = null
    private var commands: MpvCommands? = null
    private var events: ((EngineEvent) -> Unit)? = null
    private var generation = 0L
    private var options = PlaybackOptions()
    private var seekStep = 10_000L
    private class Prompt(val label: String, val token: Long, val onClick: (Long) -> Unit)
    private var prompt: Prompt? = null
    private var promptToken = 0L
    private var controlsReady = false
    private var external = emptyList<ExternalSubtitle>()
    /** External subtitle ids already handed to mpv, mapped to mpv's track id. */
    private var loadedExternal = ConcurrentHashMap<String, Long>()
    private var subtitleLoads: MpvCommands? = null
    private val registered = mutableSetOf<String>()
    private var pendingSubtitle: String? = null
    private var manualSubtitle = false
    private var trackChanges: Channel<Unit>? = null
    private var trackReader: Job? = null
    private var torrent: TorrentSession? = null
    private var torrentPaused = false
    private var stream: TorrentHttpStream? = null
    private var preparation: Job? = null
    private var request: PlaybackRequest? = null
    private var loaded = false
    private var paused = true
    private var buffering = false
    private var ended = false
    private var startMs = 0L
    // PlaybackController samples these values. The event thread writes only its own player's
    // timeline, so a late sample cannot leak into a replacement source.
    private class Timeline {
        @Volatile var position = 0L
        @Volatile var duration = 0L
        @Volatile var cached = 0L

        fun sample(property: Mpv.Event.Property): Boolean {
            val seconds = property.value as? Double ?: return false
            when (property.name) {
                "time-pos" -> position = (seconds * 1000).toLong()
                "duration" -> duration = (seconds * 1000).toLong()
                "demuxer-cache-time" -> cached = (seconds * 1000).toLong()
                else -> return false
            }
            return true
        }
    }
    private var timeline = Timeline()
    private var lastAspect = 0f
    private var subtitleDelay = 0L
    private var released = false
    /** The canvas window mpv draws into, or null for mpv's own window. */
    @Volatile private var drawingInto: Long? = null

    override val positionMs: Long get() = timeline.position
    override val durationMs: Long get() = timeline.duration
    override val bufferedPositionMs: Long get() = maxOf(timeline.position, timeline.cached)
    override val progressReady: Boolean get() = loaded
    override val transferredBytes: Long get() = stream?.transferred?.get() ?: -1
    override val playWhenReadyNow: Boolean? get() = if (mpv == null) null else !paused

    override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
        clear()
        val token = ++generation
        this.request = request
        events = listener
        options = request.options
        external = request.subtitles.distinctBy { it.url }
        paused = !request.playWhenReady
        torrentPaused = paused && !request.keepLoading
        listener(EngineEvent.SubtitleStatus(loading = false, delayMs = 0))
        val selection = request.selection
        val kind = if (selection.importedMedia != null) PlaybackSourceKind.TORRENT else classifyStream(selection.stream)
        preparation = scope.launch {
            // Cancellation can discard the result of withContext while the player is opening.
            var opening: Mpv? = null
            try {
                val target = when (kind) {
                    PlaybackSourceKind.DIRECT -> Target(requireNotNull(selection.stream.payload.text("url")), directHeaders(selection.stream.payload))
                    PlaybackSourceKind.TORRENT -> {
                        listener(EngineEvent.SourceStatus(TorrentPlaybackStatus.FINDING_PEERS))
                        Target(openTorrent(token, request), emptyMap())
                    }
                    PlaybackSourceKind.USENET -> { fail(token, PlaybackFailure.UNSUPPORTED_NZB); return@launch }
                    else -> { fail(token, PlaybackFailure.UNSUPPORTED_SOURCE); return@launch }
                }
                if (token != generation) return@launch
                val window = DesktopVideo.awaitSurface()
                if (token != generation) return@launch
                val (created, equalizer) = withContext(Dispatchers.IO) {
                    val player = newPlayer()
                    opening = player
                    configureMpv(player, window, request.metadata?.title, kind == PlaybackSourceKind.TORRENT)
                    player to MpvLoudness(player)
                }
                if (token != generation) return@launch
                created.activateVideo()
                mpv = created
                opening = null
                loudness = equalizer
                drawingInto = window
                commands = MpvCommands(scope) { if (mpv === created) fail(token, torrentFailure(it) ?: PlaybackFailure.SOURCE) }
                // A remote sub-add may block. It must never hold up a pause, seek or release.
                subtitleLoads = MpvCommands(scope) { if (mpv === created) finishSubtitleSelection(added = false) }
                startEvents(created, token)
                load(target, request, equalizer, token)
            } catch (_: CancellationException) {
            } catch (_: UnsatisfiedLinkError) {
                // A missing libmpv (or one of its dependencies) fails before the event loop starts.
                fail(token, PlaybackFailure.SOURCE)
            } catch (error: Exception) {
                fail(token, torrentFailure(error) ?: PlaybackFailure.SOURCE)
            } finally {
                opening?.let { withContext(NonCancellable + Dispatchers.IO) { it.destroy() } }
            }
        }
    }

    private class Target(val url: String, val headers: Map<String, String>)

    private fun directHeaders(payload: JsonObject): Map<String, String> =
        ((payload["behaviorHints"] as? JsonObject)?.get("proxyHeaders") as? JsonObject)?.get("request")?.let { it as? JsonObject }
            ?.mapNotNull { (key, value) -> (value as? JsonPrimitive)?.contentOrNull?.let { key to it } }?.toMap().orEmpty()

    // Collect these non-terminating StateFlows as children of the current preparation. Replacing a
    // source cancels both collectors, even if the controller keeps the same engine for the next file.
    private suspend fun CoroutineScope.openTorrent(token: Long, request: PlaybackRequest): String {
        val imported = request.selection.importedMedia
        val source = when (val origin = imported?.source) {
            is ImportedSource.Magnet -> TorrentSource.magnet(origin.uri, imported.fileIndex)
            is ImportedSource.Torrent -> TorrentSource.localTorrent(origin.bytes(), imported.fileIndex)
            null -> TorrentSource.fromDescriptor(request.selection.stream).also { torrent ->
                if (torrent.fileIndex == null) torrent.episodeHint = episodeOf(request.selection.videoId)
            }
        }
        val session = sessions.open(cacheDir, source)
        if (token != generation) { scope.launch(NonCancellable) { runCatching { session.close() } }; throw CancellationException() }
        torrent = session
        if (torrentPaused) session.pause()
        launch {
            session.state.collect { state ->
                if (token != generation || torrent !== session) return@collect
                val status = when (state) {
                    TorrentSessionState.FindingPeers -> TorrentPlaybackStatus.FINDING_PEERS
                    TorrentSessionState.Buffering -> TorrentPlaybackStatus.BUFFERING
                    TorrentSessionState.Ready -> TorrentPlaybackStatus.READY
                    TorrentSessionState.Stalled -> TorrentPlaybackStatus.STALLED
                    TorrentSessionState.Paused -> TorrentPlaybackStatus.PAUSED
                    is TorrentSessionState.Failed -> { fail(token, torrentFailure(TorrentSessionException(state.failure)) ?: PlaybackFailure.TORRENT_NATIVE); return@collect }
                    TorrentSessionState.Closed -> return@collect
                }
                events?.invoke(EngineEvent.SourceStatus(status))
            }
        }
        launch {
            session.progress.collect { progress ->
                if (token == generation && torrent === session && progress != null)
                    events?.invoke(EngineEvent.SourceProgress(progress.peers, progress.rateBytesPerSecond))
            }
        }
        val selected: TorrentSelection = session.awaitReady()
        if (imported != null && (selected.canonicalInfoHash != imported.infoHash || selected.file.index != imported.fileIndex))
            throw TorrentSessionException(TorrentSessionFailure.INVALID_FILE)
        val extension = selected.file.path.substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT).takeIf { it.length in 2..5 }
        val served = TorrentHttpStream(selected.layout, selected.file, session, extension)
        stream = served
        return served.url
    }

    private fun configureMpv(created: Mpv, window: Long?, title: String?, torrentSource: Boolean) {
        fun option(name: String, value: String) = runCatching { created.option(name, value) }
        // Kleer's defaults, independent of the user's mpv.conf and scripts (KLEER_MPV_CONFIG=1 loads them).
        option("config", if (System.getenv("KLEER_MPV_CONFIG") == "1") "yes" else "no")
        option("terminal", "no")
        // KLEER_MPV_LOG=<file> keeps mpv's verbose log there (it can contain stream addresses: debugging only).
        val log = System.getenv("KLEER_MPV_LOG")
        if (log != null) { option("log-file", log); option("msg-level", "all=v") } else option("msg-level", "all=no")
        option("idle", "yes")
        option("keep-open", "yes")
        option("force-window", if (Platform.mac) "no" else "yes")
        MpvControls.configure(created)
        option("input-default-bindings", "yes")
        // Keys reach the embedded mpv from Kleer's window (MpvKeys); its own window takes them directly.
        option("input-vo-keyboard", if (window == null) "yes" else "no")
        option("ytdl", "no")
        option("vo", if (Platform.mac) "libmpv" else "gpu-next")
        option("hwdec", if (Platform.mac) "auto-copy" else "auto-safe")
        option("user-agent", "Kleer/0.1")
        option("cache", "yes")
        // The verified torrent session already caches upcoming pieces on disk. Leave room
        // in mpv for a ten-second rewind even on high-bitrate video.
        if (Platform.mac && torrentSource) {
            option("demuxer-max-bytes", "128MiB")
            option("demuxer-max-back-bytes", "112MiB")
            option("cache-secs", "60")
        } else option("demuxer-max-bytes", "512MiB")
        option("demuxer-readahead-secs", "60")
        option("sub-auto", "no")
        option("audio-display", "no")
        // Opaque letterbox: the embedded surface is composited, and a clear alpha let Kleer's background show through.
        option("background", "color")
        option("background-color", "#FF000000")
        option("title", title ?: "Kleer")
        if (window != null) {
            option("wid", window.toString()) // An X11 window id on Linux, an HWND on Windows.
            // Linux: the surface is an X11 window (AWT runs on XWayland); a Wayland context would open its own
            // toplevel, and NVIDIA's EGL cannot make a context current on the embedded window, so Vulkan first.
            // Windows: mpv's default (Direct3D 11) embeds as is.
            if (Platform.linux) option("gpu-context", "x11vk,x11egl")
        }
        created.initialize()
        if (created.accelerated) created.set("hwdec", "auto-safe")
        // Escape and Back leave the player through Kleer; q stops instead of quitting the embedded core.
        created.command("keybind", "q", "script-message kleer back")
        created.command("keybind", "MBTN_BACK", "script-message kleer back")
        created.command("keybind", "n", "script-message kleer next")
        created.command("keybind", "f", "script-message kleer fullscreen")
        MpvControls.load(created)
    }

    private fun observe(created: Mpv) {
        if (Platform.mac) created.observe("fullscreen", LibMpv.FORMAT_FLAG)
        listOf("pause" to LibMpv.FORMAT_FLAG, "paused-for-cache" to LibMpv.FORMAT_FLAG, "eof-reached" to LibMpv.FORMAT_FLAG,
            "time-pos" to LibMpv.FORMAT_DOUBLE, "duration" to LibMpv.FORMAT_DOUBLE, "demuxer-cache-time" to LibMpv.FORMAT_DOUBLE,
            "speed" to LibMpv.FORMAT_DOUBLE, "video-params/aspect" to LibMpv.FORMAT_DOUBLE,
            "track-list" to LibMpv.FORMAT_NONE, "sub-delay" to LibMpv.FORMAT_DOUBLE).forEach { (name, format) -> created.observe(name, format) }
    }

    private fun load(source: Target, request: PlaybackRequest, equalizer: MpvLoudness, token: Long) {
        // A pause or preference change while the surface or torrent was opening takes precedence.
        val initialOptions = options
        val step = seekStep
        val startPaused = paused
        val fullscreen = DesktopWindow.fullscreen.value
        val start = request.resumeMs.coerceAtLeast(0)
        startMs = start
        submit { target ->
            applyOptionsTo(target, equalizer, initialOptions)
            bindSeekKeys(target, step)
            target.set("http-header-fields", source.headers.entries.joinToString(",") { (key, value) ->
                "$key: $value".replace("\\", "\\\\").replace(",", "\\,") })
            if (Platform.mac) target.set("fullscreen", if (fullscreen) "yes" else "no")
            target.set("pause", if (startPaused) "yes" else "no")
            // Observe the configured state, avoiding a spurious default pause, speed or fullscreen event.
            observe(target)
            val accepted = if (start > 0) target.command("loadfile", source.url, "replace", "-1", "start=${start / 1000.0}")
                else target.command("loadfile", source.url, "replace")
            if (!accepted) scope.launch { fail(token, PlaybackFailure.SOURCE) }
        }
        events?.invoke(EngineEvent.Buffering)
    }

    private fun onMain(target: Mpv, action: () -> Unit) {
        scope.launch { if (mpv === target) action() }
    }

    private fun startEvents(target: Mpv, token: Long) {
        val clock = timeline
        val changes = startTrackReader(target)
        target.listen { event ->
            when (event) {
                Mpv.Event.StartFile, Mpv.Event.VideoReconfig -> return@listen
                is Mpv.Event.ClientMessage -> if (event.args.firstOrNull() != "kleer") return@listen
                is Mpv.Event.Property -> {
                    if (clock.sample(event)) return@listen
                    if (event.name == "track-list") { changes.trySend(Unit); return@listen }
                }
                Mpv.Event.FileLoaded -> {
                    // Initial property notifications can follow FileLoaded. Read capabilities
                    // together here so the controller never mistakes a movie for a live stream.
                    clock.duration = ((target.double("duration") ?: 0.0) * 1000).toLong()
                    val seekable = target.get("seekable") == "yes"
                    onMain(target) { fileLoaded(target, seekable); changes.trySend(Unit) }
                    return@listen
                }
                else -> Unit
            }
            onMain(target) { onMpvEvent(target, token, event) }
        }
    }

    private fun fileLoaded(target: Mpv, seekable: Boolean) {
        val listener = events ?: return
        loaded = true
        ended = false
        val duration = durationMs
        stream?.let { torrent?.setPlaybackRate(ReadAheadPolicy.averageBytesPerSecond(it.fileSize, duration)) }
        val restart = startMs > 0 && request?.exactStart != true && shouldRestartFrom(maxOf(startMs, request?.restartJudgedFromMs ?: 0), duration)
        val live = duration <= 0
        listener(EngineEvent.Capabilities(canSetSpeed = !live, seekability = if (seekable) Seekability.SEEKABLE else Seekability.UNSEEKABLE, live = live))
        if (restart && mpv === target) {
            submit { it.command("seek", "0", "absolute") }
            listener(EngineEvent.StartPosition(0))
        }
    }

    private fun onMpvEvent(target: Mpv, token: Long, event: Mpv.Event) {
        val listener = events ?: return
        when (event) {
            Mpv.Event.Shutdown -> onShutdown(token)
            Mpv.Event.PlaybackRestart -> report(listener)
            is Mpv.Event.EndFile -> when (event.reason) {
                LibMpv.END_ERROR -> fail(token, if (stream != null) PlaybackFailure.TORRENT_NATIVE else PlaybackFailure.SOURCE)
                LibMpv.END_EOF -> { ended = true; listener(EngineEvent.Ended) }
                LibMpv.END_QUIT -> onShutdown(token)
            }
            is Mpv.Event.ClientMessage -> {
                val command = event.args.getOrNull(1).orEmpty()
                when (command) {
                    "controls-ready" -> {
                        controlsReady = true
                        updateControls()
                        prompt?.let { sendPrompt(it) }
                    }
                    "prompt" -> prompt?.takeIf { loaded && !ended && it.token == event.args.getOrNull(2)?.toLongOrNull() }
                        ?.onClick?.invoke(positionMs)
                    "subtitle-selected" -> noteManualSubtitleChoice()
                    "loudness" -> loudness?.let { filter ->
                        submit { if (filter.acceptShortcut()) onMain(target) { DesktopVideo.command(command) } }
                    }
                    else -> DesktopVideo.command(command)
                }
            }
            is Mpv.Event.Property -> when (event.name) {
                "pause" -> {
                    val now = event.value == true
                    if (now != paused) { paused = now; pauseTorrent(now); listener(EngineEvent.PlayIntent(!now)) }
                    report(listener)
                }
                "paused-for-cache" -> { buffering = event.value == true; report(listener) }
                "eof-reached" -> if (event.value == true && !ended && loaded) { ended = true; listener(EngineEvent.Ended) }
                "speed" -> (event.value as? Double)?.let { listener(EngineEvent.Parameters(it.toFloat())) }
                "video-params/aspect" -> (event.value as? Double)?.toFloat()?.takeIf { it > 0f && it != lastAspect }?.let {
                    lastAspect = it; listener(EngineEvent.VideoAspect(it))
                }
                "audio-params/format" -> loudness?.let { filter -> submit { filter.audioFormatChanged(event.value as? String) } }
                // The fallback controller changes mpv's property. Only Kleer owns the Mac window.
                "fullscreen" -> if (event.value is Boolean && event.value != DesktopWindow.fullscreen.value) {
                    // Discard stale notifications if another window action already overtook the click.
                    submit {
                        if (target.get("fullscreen") == (if (event.value) "yes" else "no")) onMain(target) {
                            if (event.value != DesktopWindow.fullscreen.value) DesktopWindow.setFullscreen(event.value)
                        }
                    }
                }
                "sub-delay" -> (event.value as? Double)?.let { subtitleDelay = (it * 1000).toLong() }
            }
            else -> {}
        }
    }

    private fun report(listener: (EngineEvent) -> Unit) {
        if (!loaded || ended) return
        listener(when {
            paused -> EngineEvent.Paused
            buffering -> EngineEvent.Buffering
            else -> EngineEvent.Playing
        })
    }

    /** mpv was closed from its own window (or crashed): the controller sees a stop it did not ask for. */
    private fun onShutdown(token: Long) {
        if (token != generation) return
        val listener = events
        events = null
        clear()
        listener?.invoke(EngineEvent.Stopped)
        DesktopVideo.command("back")
    }

    // Tracks -------------------------------------------------------------------------------------------------------

    private class Tracks(val event: EngineEvent.Tracks, val languages: Set<String>, val subtitleLanguages: List<String>)

    /** One snapshot per burst. sub-add can generate several track-list changes for the same entry. */
    private fun startTrackReader(target: Mpv): Channel<Unit> {
        val changes = Channel<Unit>(Channel.CONFLATED)
        trackChanges = changes
        val ids = loadedExternal
        trackReader = scope.launch {
            var previous: EngineEvent.Tracks? = null
            var registeredFor: List<ExternalSubtitle>? = null
            val sentLanguages = mutableSetOf<String>()
            for (change in changes) {
                if (!loaded) continue
                if (registeredFor === external) {
                    // Let native notifications in this frame settle. Initial and late addon lists go first.
                    delay(16)
                    changes.tryReceive()
                }
                val addons = external
                val tracks = withContext(Dispatchers.IO) { readTracks(target, addons, ids) } ?: continue
                if (mpv !== target || external !== addons) continue
                val languages = tracks.languages.filter { sentLanguages.add(it) }
                if (languages.isNotEmpty()) submit { MpvControls.updateLanguages(it, languages) }
                val next = tracks.event
                if (previous?.audio != next.audio || previous.subtitles != next.subtitles || previous.video != next.video) {
                    previous = next
                    events?.invoke(next)
                }
                if (mpv === target && registeredFor !== addons) {
                    registeredFor = addons
                    registerExternal(target, tracks.subtitleLanguages)
                }
            }
        }
        return changes
    }

    private fun readTracks(target: Mpv, addons: List<ExternalSubtitle>, ids: Map<String, Long>): Tracks? {
        val list = runCatching { Json.parseToJsonElement(target.get("track-list") ?: "[]").jsonArray }.getOrNull() ?: return null
        val audio = mutableListOf<PlaybackTrack>()
        val subtitles = mutableListOf<PlaybackTrack>()
        val video = mutableListOf<PlaybackTrack>()
        val languages = mutableSetOf<String>()
        val subtitleLanguages = mutableListOf<String>()
        val externalIds = ids.entries.associate { (key, value) -> value to key }
        val byUrl = addons.associateBy { it.url }
        var selectedAddon: String? = null
        for (element in list) {
            val track = element.jsonObject
            val id = track.long("id") ?: continue
            val type = track.text("type") ?: continue
            val selected = track["selected"]?.jsonPrimitive?.booleanOrNull == true
            val language = track.text("lang")?.also { languages += it }?.let(::normalizePlaybackLanguage)
            when (type) {
                "audio" -> audio += PlaybackTrack("a:$id", trackLabel(track, language), selected, language)
                "video" -> if (track["albumart"]?.jsonPrimitive?.booleanOrNull != true) video += PlaybackTrack("v:$id", trackLabel(track, null), selected)
                "sub" -> {
                    if (language != null) subtitleLanguages += language
                    // The notification can beat the return from sub-add and its id lookup.
                    val externalId = externalIds[id] ?: byUrl[track.text("external-filename")]?.id
                    if (externalId == null) subtitles += PlaybackTrack("s:$id", trackLabel(track, language), selected, language)
                    else if (selected) selectedAddon = externalId
                }
            }
        }
        // Keep addon entries stable while mpv registers their native tracks.
        for (subtitle in addons) {
            val language = normalizePlaybackLanguage(subtitle.language)
            val label = listOfNotNull(languageName(language) ?: subtitle.name ?: subtitle.language,
                "forced".takeIf { subtitle.forced }, "SDH".takeIf { subtitle.hearingImpaired }).joinToString(" · ")
            subtitles += PlaybackTrack("x:${subtitle.id}", label, selectedAddon == subtitle.id, language)
        }
        return Tracks(EngineEvent.Tracks(audio, subtitles, video, qualityAutomatic = true), languages, subtitleLanguages)
    }

    private fun trackLabel(track: JsonObject, language: String?): String {
        val name = languageName(language)
        val title = track.text("title")?.takeIf { it.isNotBlank() && !it.equals(language, true) }
        val codec = track.text("codec")?.uppercase(Locale.ROOT)
        val channels = track.long("demux-channel-count")?.let { channelLabel(it.toInt()) }
        val size = track.long("demux-h")?.let { "${it}p" }
        return listOfNotNull(name ?: title ?: "Track ${track.long("id")}", title?.takeIf { name != null }, size, codec, channels,
            "forced".takeIf { track["forced"]?.jsonPrimitive?.booleanOrNull == true }).distinct().joinToString(" · ")
    }

    private fun channelLabel(count: Int) = when (count) { 1 -> "Mono"; 2 -> "Stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> "$count ch" }

    private fun languageName(language: String?): String? =
        language?.let { Locale.forLanguageTag(it).getDisplayLanguage(Locale.getDefault()).takeIf { name -> name.isNotBlank() && name != it } }

    /** The desktop picker reads mpv's tracks. Register late results as well as the initial list. */
    private fun registerExternal(target: Mpv, languages: List<String>) {
        if (external.isEmpty()) return
        val preferred = normalizePlaybackLanguage(options.preferredSubtitleLanguage).takeIf { options.subtitlesEnabled && !manualSubtitle }
        val match = preferred != null && languages.any { samePlaybackLanguage(it, preferred) }
        registerAddonTracks(external, registered, preferred.takeUnless { match }) { track, select ->
            loadExternal(target, track, select)
        }
    }

    private fun loadExternal(target: Mpv, subtitle: ExternalSubtitle, select: Boolean) {
        if (mpv !== target) return
        val ids = loadedExternal
        ids[subtitle.id]?.let { id -> if (select) submit { it.set("sid", id.toString()) }; return }
        val loads = subtitleLoads ?: return
        val changes = trackChanges ?: return
        if (select) {
            pendingSubtitle = subtitle.id
            events?.invoke(EngineEvent.SubtitleStatus(loading = true, delayMs = subtitleDelay))
        }
        loads.submit {
            // Register first, without selecting. A network request may finish long after the
            // user has disabled subtitles, picked another track, or changed preferences.
            val existing = ids[subtitle.id]
            if (existing == null && target.command("sub-add", subtitle.url, "auto",
                    subtitle.name ?: subtitle.language, subtitle.language)) {
                val last = target.get("track-list/count")?.toIntOrNull()?.minus(1)
                last?.let { target.get("track-list/$it/id")?.toLongOrNull() }?.let { ids[subtitle.id] = it }
                changes.trySend(Unit)
            }
            if (select) onMain(target) {
                if (pendingSubtitle != subtitle.id) return@onMain
                val id = ids[subtitle.id]
                if (id != null) submit { it.set("sid", id.toString()) }
                finishSubtitleSelection(added = id != null)
            }
        }
    }

    override fun noteManualSubtitleChoice() {
        manualSubtitle = true
        finishSubtitleSelection()
    }

    private fun finishSubtitleSelection(added: Boolean = true) {
        if (pendingSubtitle == null) return
        pendingSubtitle = null
        events?.invoke(EngineEvent.SubtitleStatus(loading = false, delayMs = subtitleDelay))
        if (!added) events?.invoke(EngineEvent.Warnings(listOf(PlaybackWarning(PlaybackWarningKind.SUBTITLE_UNAVAILABLE))))
    }

    // Controls ----------------------------------------------------------------------------------------------------

    private fun submit(sample: MpvCommands.Sample? = null, action: (Mpv) -> Unit) {
        val target = mpv ?: return
        commands?.submit(sample) { action(target) }
    }

    private fun updateControls() {
        if (mpv == null) return
        val meta = request?.metadata
        val step = seekStep
        val fullscreen = DesktopWindow.fullscreen.value
        submit { MpvControls.update(it, meta?.title, meta?.subtitle, step, fullscreen) }
    }

    /** A late click or disposal belongs only to the button on the player that showed it. */
    internal fun showPrompt(label: String, onClick: (Long) -> Unit): () -> Unit {
        val shown = Prompt(label, ++promptToken, onClick)
        prompt = shown
        if (controlsReady) sendPrompt(shown)
        return {
            if (prompt === shown) {
                prompt = null
                if (controlsReady) submit { MpvControls.updatePrompt(it, null, shown.token) }
            }
        }
    }

    private fun sendPrompt(shown: Prompt) {
        submit { MpvControls.updatePrompt(it, shown.label, shown.token) }
    }

    internal fun notice(label: String) {
        submit { it.command("script-message-to", "kleer_controls", "kleer-notice", label) }
    }

    internal fun windowFullscreen(on: Boolean) {
        if (Platform.mac) submit { it.set("fullscreen", if (on) "yes" else "no") }
        updateControls()
    }
    internal fun mouse(x: Int, y: Int, pressed: Boolean?) {
        submit(if (pressed == null) MpvCommands.Sample.POINTER else null) { MpvControls.mouse(it, x, y, pressed) }
    }
    internal fun keypress(name: String) {
        if (name == "j" || name == "J") noteManualSubtitleChoice()
        submit { it.command("keypress", name) }
    }

    private fun pauseTorrent(value: Boolean) {
        if (torrentPaused == value) return
        torrentPaused = value
        val session = torrent ?: return
        // The session also publishes its failure through the state collector. A failed
        // storage check on resume must not escape through the window's key handler.
        try { if (value) session.pause() else session.resume() } catch (_: TorrentSessionException) { }
    }
    override fun play() { paused = false; pauseTorrent(false); submit { it.set("pause", "no") } }
    override fun pause() { pauseTorrent(true); holdStart() }
    // A held start still needs the metadata and first pieces to open the video.
    override fun holdStart() { paused = true; submit { it.set("pause", "yes") } }
    override fun seekTo(positionMs: Long) {
        val destination = positionMs.coerceAtLeast(0)
        timeline.position = destination
        if (ended) ended = false
        submit(MpvCommands.Sample.SEEK) { it.command("seek", (destination / 1000.0).toString(), "absolute+exact") }
    }
    override fun selectAudio(trackId: String) { trackId.removePrefix("a:").toLongOrNull()?.let { id -> submit { it.set("aid", id.toString()) } } }
    override fun selectSubtitle(trackId: String?) {
        val target = mpv ?: return
        noteManualSubtitleChoice()
        when {
            trackId == null -> submit { it.set("sid", "no") }
            trackId.startsWith("x:") -> external.firstOrNull { it.id == trackId.removePrefix("x:") }?.let { loadExternal(target, it, select = true) }
            else -> trackId.removePrefix("s:").toLongOrNull()?.let { id -> submit { it.set("sid", id.toString()) } }
        }
    }
    override fun selectVideo(trackId: String?) { trackId?.removePrefix("v:")?.toLongOrNull()?.let { id -> submit { it.set("vid", id.toString()) } } }
    override fun addSubtitles(tracks: List<ExternalSubtitle>) {
        val updated = (external + tracks).distinctBy { it.url }
        if (updated.size == external.size) return
        external = updated
        if (loaded) trackChanges?.trySend(Unit)
    }
    override fun setSubtitleDelay(delayMs: Long) { subtitleDelay = delayMs; submit { it.set("sub-delay", (delayMs / 1000.0).toString()) } }
    override fun updateSeekStep(stepMs: Long) {
        seekStep = stepMs
        submit { bindSeekKeys(it, stepMs) }
        updateControls()
    }

    private fun bindSeekKeys(target: Mpv, stepMs: Long) {
        val seconds = stepMs / 1000.0
        target.command("keybind", "LEFT", "seek -$seconds relative+exact")
        target.command("keybind", "RIGHT", "seek $seconds relative+exact")
    }

    override fun applyOptions(options: PlaybackOptions) {
        val previous = this.options
        this.options = options
        if (previous.subtitlesEnabled != options.subtitlesEnabled ||
            previous.preferredSubtitleLanguage != options.preferredSubtitleLanguage) {
            manualSubtitle = false
            finishSubtitleSelection()
        }
        val filter = loudness ?: return
        submit { applyOptionsTo(it, filter, options, previous) }
    }

    /** Changing loudness must not reset tracks, speed or picture settings selected during playback. */
    private fun applyOptionsTo(target: Mpv, filter: MpvLoudness, options: PlaybackOptions, previous: PlaybackOptions? = null) {
        if (previous?.clearerVoices != options.clearerVoices) {
            filter.setEnabled(options.clearerVoices, announce = previous != null)
        }
        if (previous?.speed != options.speed) target.set("speed", options.speed.toString())
        if (previous?.videoFit != options.videoFit) when (options.videoFit) {
            VideoFit.FIT -> { target.set("panscan", "0"); target.set("keepaspect", "yes") }
            VideoFit.CROP -> { target.set("panscan", "1"); target.set("keepaspect", "yes") }
            VideoFit.STRETCH -> { target.set("panscan", "0"); target.set("keepaspect", "no") }
        }
        if (previous == null || previous.preferredAudioLanguage != options.preferredAudioLanguage) {
            val audio = normalizePlaybackLanguage(options.preferredAudioLanguage)
            target.set("alang", listOfNotNull(audio, Locale.getDefault().language).distinct().joinToString(","))
        }
        if (previous == null || previous.subtitlesEnabled != options.subtitlesEnabled ||
            previous.preferredSubtitleLanguage != options.preferredSubtitleLanguage) {
            target.set("slang", normalizePlaybackLanguage(options.preferredSubtitleLanguage).orEmpty())
            target.set("sid", if (options.subtitlesEnabled) "auto" else "no")
        }
        if (previous?.subtitleSize != options.subtitleSize) {
            target.set("sub-scale", when (options.subtitleSize) { SubtitleSize.SMALL -> "0.8"; SubtitleSize.LARGE -> "1.3"; else -> "1.0" })
        }
        if (previous?.subtitleStyle != options.subtitleStyle) when (options.subtitleStyle) {
            SubtitleStyle.HIGH_CONTRAST -> { target.set("sub-back-color", "#CC000000"); target.set("sub-border-style", "opaque-box") }
            SubtitleStyle.OUTLINED -> { target.set("sub-back-color", "#00000000"); target.set("sub-border-style", "outline-and-shadow"); target.set("sub-border-size", "3") }
            SubtitleStyle.SYSTEM -> { target.set("sub-back-color", "#00000000"); target.set("sub-border-style", "outline-and-shadow") }
        }
    }

    // Lifecycle ---------------------------------------------------------------------------------------------------

    private fun fail(token: Long, failure: PlaybackFailure) {
        if (token != generation) return
        val listener = events
        events = null
        clear()
        listener?.invoke(EngineEvent.Failed(failure))
    }

    private fun detach(): MpvCommands? {
        prompt = null
        controlsReady = false
        val oldCommands = commands
        oldCommands?.cancel()
        commands = null
        subtitleLoads?.cancel()
        subtitleLoads = null
        trackChanges?.cancel()
        trackChanges = null
        trackReader?.cancel()
        trackReader = null
        mpv = null
        loudness = null
        return oldCommands
    }

    /** Synchronously lets go of the video window (the player screen is about to destroy it). */
    internal fun dropSurface(windowId: Long) {
        if (drawingInto != windowId) return
        drawingInto = null
        val current = mpv ?: return
        val oldCommands = detach()
        runBlocking { oldCommands?.join() }
        current.destroy()
        val listener = events
        events = null
        generation++
        listener?.invoke(EngineEvent.Stopped)
    }

    private fun clear() {
        generation++
        preparation?.cancel(); preparation = null
        loaded = false; ended = false; buffering = false
        timeline = Timeline()
        lastAspect = 0f
        subtitleDelay = 0
        pendingSubtitle = null
        manualSubtitle = false
        loadedExternal = ConcurrentHashMap()
        registered.clear()
        val oldMpv = mpv
        val oldCommands = detach()
        val drewInto = drawingInto
        drawingInto = null
        val oldStream = stream; stream = null
        val oldTorrent = torrent; torrent = null
        if (oldMpv != null || oldStream != null || oldTorrent != null) {
            val cleanup = CoroutineScope(Dispatchers.IO + NonCancellable).launch {
                oldCommands?.join()
                runCatching { oldMpv?.destroy() }
                runCatching { oldStream?.close() }
                runCatching { oldTorrent?.close() }
            }
            // A canvas must outlive the mpv instance drawing into it.
            if (oldMpv != null && drewInto != null) DesktopVideo.destroying(cleanup)
        }
    }

    override fun release() {
        if (released) return
        released = true
        events = null
        DesktopVideo.engineReleased(this)
        clear()
        scope.cancel()
    }

    init { DesktopVideo.engineCreated(this) }
}

/** Give a preferred track priority once, without overriding a manual choice when more addons answer. */
internal fun registerAddonTracks(tracks: List<ExternalSubtitle>, registered: MutableSet<String>, preferred: String?,
    add: (ExternalSubtitle, Boolean) -> Unit) {
    val match = preferred?.let { lang -> tracks.firstOrNull { !it.forced && samePlaybackLanguage(it.language, lang) } }
    if (match != null && registered.add(match.id)) add(match, true)
    for (track in tracks) if (registered.add(track.id)) add(track, false)
}

private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.long(key: String) = (this[key] as? JsonPrimitive)?.longOrNull

internal fun episodeOf(videoId: String): Pair<Int, Int>? {
    val parts = videoId.split(':')
    if (parts.size != 3 || !parts[0].startsWith("tt")) return null
    val season = parts[1].toIntOrNull()?.takeIf { it in 0..999 } ?: return null
    val episode = parts[2].toIntOrNull()?.takeIf { it in 1..9_999 } ?: return null
    return season to episode
}

/** A saved position in the closing moments (or beyond a shorter source's end) restarts the video. */
internal fun shouldRestartFrom(positionMs: Long, durationMs: Long): Boolean {
    if (positionMs <= 0 || durationMs <= 0) return false
    val tail = (durationMs * 3 / 100).coerceIn(10_000L, 300_000L)
    return positionMs >= durationMs - tail
}

internal fun torrentFailure(error: Throwable): PlaybackFailure? {
    var cause: Throwable? = error
    while (cause != null) {
        when (cause) {
            is TorrentSessionException -> return when (cause.failure) {
                TorrentSessionFailure.STORAGE -> PlaybackFailure.TORRENT_STORAGE
                TorrentSessionFailure.INVALID_FILE, TorrentSessionFailure.INVALID_SOURCE -> PlaybackFailure.TORRENT_FILE
                TorrentSessionFailure.RELEASE -> PlaybackFailure.TORRENT_RELEASE
                TorrentSessionFailure.UNSUPPORTED_FORMAT -> PlaybackFailure.FORMAT
                TorrentSessionFailure.DISC_WITHOUT_MAIN -> PlaybackFailure.DISC_FOLDER
                TorrentSessionFailure.NO_VIDEO -> PlaybackFailure.TORRENT_NO_VIDEO
                else -> PlaybackFailure.TORRENT_NATIVE
            }
            is TorrentReadException -> return when (cause.failure) {
                TorrentReadFailure.NO_VIDEO -> PlaybackFailure.TORRENT_NO_VIDEO
                TorrentReadFailure.INVALID_FILE, TorrentReadFailure.INVALID_LAYOUT,
                TorrentReadFailure.INVALID_RANGE, TorrentReadFailure.PIECE_TOO_LARGE -> PlaybackFailure.TORRENT_FILE
                TorrentReadFailure.UNSUPPORTED_FORMAT -> PlaybackFailure.FORMAT
                TorrentReadFailure.DISC_WITHOUT_MAIN -> PlaybackFailure.DISC_FOLDER
                else -> PlaybackFailure.TORRENT_NATIVE
            }
        }
        cause = cause.cause
    }
    return null
}
