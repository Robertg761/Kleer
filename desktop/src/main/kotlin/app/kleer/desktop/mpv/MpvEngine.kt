package app.kleer.desktop.mpv

import app.kleer.desktop.DesktopWindow
import app.kleer.desktop.Platform
import app.kleer.playback.*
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
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/**
 * [PlaybackEngine] on libmpv. Direct links go to mpv as they are (with the addon's request headers); torrents are
 * read through Kleer's own verified torrent session and handed to mpv over [TorrentHttpStream]. Video is drawn into
 * the player screen's window ([DesktopVideo]), or into mpv's own window when no surface shows up.
 *
 * Public calls and listener callbacks run on the main (Swing) dispatcher, as the controller expects.
 */
class MpvEngine(private val cacheDir: File) : PlaybackEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var mpv: Mpv? = null
    private var loudness: MpvLoudness? = null
    private var events: ((EngineEvent) -> Unit)? = null
    private var generation = 0L
    private var options = PlaybackOptions()
    private var seekStep = 10_000L
    private var external = emptyList<ExternalSubtitle>()
    /** External subtitle ids already handed to mpv, mapped to mpv's track id. */
    private val loadedExternal = HashMap<String, Long>()
    private val subtitleLoads = Mutex()
    private val registered = mutableSetOf<String>()
    private var torrent: TorrentSession? = null
    private var stream: TorrentHttpStream? = null
    private var preparation: Job? = null
    private var request: PlaybackRequest? = null
    private var loaded = false
    private var paused = true
    private var buffering = false
    private var ended = false
    private var startMs = 0L
    @Volatile private var position = 0L
    @Volatile private var duration = 0L
    @Volatile private var cached = 0L
    private var lastAspect = 0f
    private var subtitleDelay = 0L
    private var released = false
    /** The canvas window mpv draws into, or null for mpv's own window. */
    @Volatile private var drawingInto: Long? = null

    override val positionMs: Long get() = position
    override val durationMs: Long get() = duration
    override val bufferedPositionMs: Long get() = maxOf(position, cached)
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
                    val player = createMpv(window)
                    opening = player
                    player to MpvLoudness(player)
                }
                if (token != generation) return@launch
                mpv = created
                opening = null
                loudness = equalizer
                drawingInto = window
                if (Platform.mac) {
                    windowFullscreen(DesktopWindow.fullscreen.value)
                    created.observe("fullscreen", LibMpv.FORMAT_FLAG)
                }
                startEvents(created, token)
                load(created, target, request)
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

    private suspend fun openTorrent(token: Long, request: PlaybackRequest): String {
        val imported = request.selection.importedMedia
        val source = when (val origin = imported?.source) {
            is ImportedSource.Magnet -> TorrentSource.magnet(origin.uri, imported.fileIndex)
            is ImportedSource.Torrent -> TorrentSource.localTorrent(origin.bytes(), imported.fileIndex)
            null -> TorrentSource.fromDescriptor(request.selection.stream).also { torrent ->
                if (torrent.fileIndex == null) torrent.episodeHint = episodeOf(request.selection.videoId)
            }
        }
        val session = TorrentSessionCoordinator.shared.open(cacheDir, source)
        if (token != generation) { scope.launch(NonCancellable) { runCatching { session.close() } }; throw CancellationException() }
        torrent = session
        if (paused) session.pause()
        scope.launch {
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
        scope.launch {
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

    private fun createMpv(window: Long?): Mpv {
        val created = Mpv.create()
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
        option("demuxer-max-bytes", "512MiB")
        option("demuxer-readahead-secs", "60")
        option("sub-auto", "no")
        option("audio-display", "no")
        // Opaque letterbox: the embedded surface is composited, and a clear alpha let Kleer's background show through.
        option("background", "color")
        option("background-color", "#FF000000")
        option("title", request?.metadata?.title ?: "Kleer")
        if (window != null) {
            option("wid", window.toString()) // An X11 window id on Linux, an HWND on Windows.
            // Linux: the surface is an X11 window (AWT runs on XWayland); a Wayland context would open its own
            // toplevel, and NVIDIA's EGL cannot make a context current on the embedded window, so Vulkan first.
            // Windows: mpv's default (Direct3D 11) embeds as is.
            if (Platform.linux) option("gpu-context", "x11vk,x11egl")
        }
        created.initialize()
        // Escape and Back leave the player through Kleer; q stops instead of quitting the embedded core.
        created.command("keybind", "q", "script-message kleer back")
        created.command("keybind", "MBTN_BACK", "script-message kleer back")
        created.command("keybind", "n", "script-message kleer next")
        created.command("keybind", "f", "script-message kleer fullscreen")
        MpvControls.load(created)
        listOf("pause" to LibMpv.FORMAT_FLAG, "paused-for-cache" to LibMpv.FORMAT_FLAG, "eof-reached" to LibMpv.FORMAT_FLAG,
            "time-pos" to LibMpv.FORMAT_DOUBLE, "duration" to LibMpv.FORMAT_DOUBLE, "demuxer-cache-time" to LibMpv.FORMAT_DOUBLE,
            "speed" to LibMpv.FORMAT_DOUBLE, "video-params/aspect" to LibMpv.FORMAT_DOUBLE, "seekable" to LibMpv.FORMAT_FLAG,
            "track-list" to LibMpv.FORMAT_NONE, "sub-delay" to LibMpv.FORMAT_DOUBLE).forEach { (name, format) -> created.observe(name, format) }
        return created
    }

    private fun load(target: Mpv, source: Target, request: PlaybackRequest) {
        // Preferences can change while a torrent buffers or the video surface is being created.
        applyOptionsTo(target, options)
        bindSeekKeys(target)
        target.set("http-header-fields", source.headers.entries.joinToString(",") { (key, value) ->
            "$key: $value".replace("\\", "\\\\").replace(",", "\\,") })
        startMs = request.resumeMs.coerceAtLeast(0)
        target.set("pause", if (request.playWhenReady) "no" else "yes")
        if (startMs > 0) target.command("loadfile", source.url, "replace", "-1", "start=${startMs / 1000.0}")
        else target.command("loadfile", source.url, "replace")
        events?.invoke(EngineEvent.Buffering)
    }

    private fun startEvents(target: Mpv, token: Long) {
        target.listen { event ->
            scope.launch {
                if (token != generation || mpv !== target) return@launch
                if (event == Mpv.Event.Shutdown) onShutdown(token) else onMpvEvent(target, token, event)
            }
        }
    }

    private fun onMpvEvent(target: Mpv, token: Long, event: Mpv.Event) {
        val listener = events ?: return
        when (event) {
            Mpv.Event.FileLoaded -> {
                loaded = true
                ended = false
                duration = ((target.double("duration") ?: 0.0) * 1000).toLong()
                val live = duration <= 0
                listener(EngineEvent.Capabilities(canSetSpeed = !live, seekability = if (target.get("seekable") == "yes") Seekability.SEEKABLE else Seekability.UNSEEKABLE, live = live))
                if (startMs > 0 && duration > 0 && shouldRestartFrom(maxOf(startMs, request?.restartJudgedFromMs ?: 0), duration) &&
                    request?.exactStart != true) {
                    target.command("seek", "0", "absolute")
                    listener(EngineEvent.StartPosition(0))
                }
                publishTracks(target)
                registerExternal(target)
            }
            Mpv.Event.PlaybackRestart -> report(listener)
            is Mpv.Event.EndFile -> when (event.reason) {
                LibMpv.END_ERROR -> fail(token, if (stream != null) PlaybackFailure.TORRENT_NATIVE else PlaybackFailure.SOURCE)
                LibMpv.END_EOF -> { ended = true; listener(EngineEvent.Ended) }
                LibMpv.END_QUIT -> onShutdown(token)
            }
            is Mpv.Event.ClientMessage -> if (event.args.firstOrNull() == "kleer") {
                val command = event.args.getOrNull(1).orEmpty()
                when (command) {
                    "controls-ready" -> updateControls(target)
                    "loudness" -> if (loudness?.acceptShortcut() == true) DesktopVideo.command(command)
                    else -> DesktopVideo.command(command)
                }
            }
            is Mpv.Event.Property -> when (event.name) {
                "time-pos" -> (event.value as? Double)?.let { position = (it * 1000).toLong() }
                "duration" -> (event.value as? Double)?.let { duration = (it * 1000).toLong() }
                "demuxer-cache-time" -> (event.value as? Double)?.let { cached = (it * 1000).toLong() }
                "pause" -> {
                    val now = event.value == true
                    if (now != paused) { paused = now; torrent?.let { if (now) it.pause() else it.resume() }; listener(EngineEvent.PlayIntent(!now)) }
                    report(listener)
                }
                "paused-for-cache" -> { buffering = event.value == true; report(listener) }
                "eof-reached" -> if (event.value == true && !ended && loaded) { ended = true; listener(EngineEvent.Ended) }
                "speed" -> (event.value as? Double)?.let { listener(EngineEvent.Parameters(it.toFloat())) }
                "video-params/aspect" -> (event.value as? Double)?.toFloat()?.takeIf { it > 0f && it != lastAspect }?.let {
                    lastAspect = it; listener(EngineEvent.VideoAspect(it))
                }
                "audio-params/format" -> loudness?.audioFormatChanged(event.value as? String)
                // The fallback controller changes mpv's property. Only Kleer owns the Mac window.
                "fullscreen" -> if (event.value is Boolean && event.value != DesktopWindow.fullscreen.value) {
                    // Discard stale notifications if another window action already overtook the click.
                    if (target.get("fullscreen") == (if (event.value) "yes" else "no")) DesktopWindow.setFullscreen(event.value)
                }
                "track-list" -> if (loaded) publishTracks(target)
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
        mpv = null
        loudness = null
        listener?.invoke(EngineEvent.Stopped)
        DesktopVideo.command("back")
    }

    // Tracks -------------------------------------------------------------------------------------------------------

    private fun publishTracks(target: Mpv) {
        val list = runCatching { Json.parseToJsonElement(target.get("track-list") ?: "[]").jsonArray }.getOrNull() ?: return
        MpvControls.updateLanguages(target, list.mapNotNull { it.jsonObject.text("lang") })
        val audio = mutableListOf<PlaybackTrack>()
        val subtitles = mutableListOf<PlaybackTrack>()
        val video = mutableListOf<PlaybackTrack>()
        val externalIds = loadedExternal.entries.associate { (key, value) -> value to key }
        for (element in list) {
            val track = element.jsonObject
            val id = track.long("id") ?: continue
            val type = track.text("type") ?: continue
            val selected = track["selected"]?.jsonPrimitive?.booleanOrNull == true
            val language = track.text("lang")?.let(::normalizePlaybackLanguage)
            when (type) {
                "audio" -> audio += PlaybackTrack("a:$id", trackLabel(track, language), selected, language)
                "video" -> if (track["albumart"]?.jsonPrimitive?.booleanOrNull != true) video += PlaybackTrack("v:$id", trackLabel(track, null), selected)
                "sub" -> {
                    val externalId = externalIds[id]
                    if (externalId == null) subtitles += PlaybackTrack("s:$id", trackLabel(track, language), selected, language)
                }
            }
        }
        // Keep addon entries stable while mpv registers their native tracks.
        val selectedSub = list.firstOrNull { it.jsonObject.text("type") == "sub" && it.jsonObject["selected"]?.jsonPrimitive?.booleanOrNull == true }
            ?.jsonObject?.long("id")
        for (subtitle in external) {
            val language = normalizePlaybackLanguage(subtitle.language)
            val label = listOfNotNull(languageName(language) ?: subtitle.name ?: subtitle.language,
                "forced".takeIf { subtitle.forced }, "SDH".takeIf { subtitle.hearingImpaired }).joinToString(" · ")
            subtitles += PlaybackTrack("x:${subtitle.id}", label, selectedSub != null && loadedExternal[subtitle.id] == selectedSub, language)
        }
        events?.invoke(EngineEvent.Tracks(audio, subtitles, video, qualityAutomatic = true))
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
    private fun registerExternal(target: Mpv) {
        val preferred = normalizePlaybackLanguage(options.preferredSubtitleLanguage).takeIf { options.subtitlesEnabled }
        val match = preferred?.let { lang ->
            val tracks = runCatching { Json.parseToJsonElement(target.get("track-list") ?: "[]").jsonArray }.getOrNull()
            tracks?.any { it.jsonObject.text("type") == "sub" && samePlaybackLanguage(it.jsonObject.text("lang"), lang) } == true
        } == true
        registerAddonTracks(external, registered, preferred.takeUnless { match }) { track, select ->
            loadExternal(target, track, select)
        }
    }

    private fun loadExternal(target: Mpv, subtitle: ExternalSubtitle, select: Boolean) {
        loadedExternal[subtitle.id]?.let { id -> if (select) target.set("sid", id.toString()); return }
        val token = generation
        scope.launch {
            // sub-add appends a track. Serialize the command and id lookup so concurrent results cannot swap ids.
            subtitleLoads.withLock {
                if (token != generation) return@launch
                loadedExternal[subtitle.id]?.let { id -> if (select) target.set("sid", id.toString()); return@launch }
                if (select) events?.invoke(EngineEvent.SubtitleStatus(loading = true, delayMs = subtitleDelay))
                val added = withContext(Dispatchers.IO) {
                    target.command("sub-add", subtitle.url, if (select) "select" else "auto", subtitle.name ?: subtitle.language, subtitle.language)
                }
                if (token != generation) return@launch
                if (added) {
                    val list = runCatching { Json.parseToJsonElement(target.get("track-list") ?: "[]").jsonArray }.getOrNull()
                    list?.lastOrNull { it.jsonObject.text("type") == "sub" && it.jsonObject["external"]?.jsonPrimitive?.booleanOrNull == true }
                        ?.jsonObject?.long("id")?.let { loadedExternal[subtitle.id] = it }
                }
                if (select) {
                    events?.invoke(EngineEvent.SubtitleStatus(loading = false, delayMs = subtitleDelay))
                    if (!added) events?.invoke(EngineEvent.Warnings(listOf(PlaybackWarning(PlaybackWarningKind.SUBTITLE_UNAVAILABLE))))
                }
                publishTracks(target)
            }
        }
    }

    // Controls ----------------------------------------------------------------------------------------------------

    private fun updateControls(target: Mpv) {
        val meta = request?.metadata
        MpvControls.update(target, meta?.title, meta?.subtitle, seekStep, DesktopWindow.fullscreen.value)
    }
    internal fun windowFullscreen(on: Boolean) {
        val target = mpv ?: return
        if (Platform.mac) target.set("fullscreen", if (on) "yes" else "no")
        updateControls(target)
    }
    internal fun mouse(x: Int, y: Int, pressed: Boolean?) {
        mpv?.let { MpvControls.mouse(it, x, y, pressed) }
    }
    internal fun keypress(name: String) { mpv?.command("keypress", name) }

    override fun play() { paused = false; torrent?.resume(); mpv?.set("pause", "no") }
    override fun pause() { paused = true; mpv?.set("pause", "yes") }
    override fun holdStart() = pause()
    override fun seekTo(positionMs: Long) {
        position = positionMs.coerceAtLeast(0)
        if (ended) ended = false
        mpv?.command("seek", (positionMs / 1000.0).toString(), "absolute+exact")
    }
    override fun selectAudio(trackId: String) { trackId.removePrefix("a:").toLongOrNull()?.let { mpv?.set("aid", it.toString()) } }
    override fun selectSubtitle(trackId: String?) {
        val target = mpv ?: return
        when {
            trackId == null -> target.set("sid", "no")
            trackId.startsWith("x:") -> external.firstOrNull { it.id == trackId.removePrefix("x:") }?.let { loadExternal(target, it, select = true) }
            else -> trackId.removePrefix("s:").toLongOrNull()?.let { target.set("sid", it.toString()) }
        }
    }
    override fun selectVideo(trackId: String?) { trackId?.removePrefix("v:")?.toLongOrNull()?.let { mpv?.set("vid", it.toString()) } }
    override fun addSubtitles(tracks: List<ExternalSubtitle>) {
        external = (external + tracks).distinctBy { it.url }
        mpv?.let { if (loaded) { publishTracks(it); registerExternal(it) } }
    }
    override fun setSubtitleDelay(delayMs: Long) { subtitleDelay = delayMs; mpv?.set("sub-delay", (delayMs / 1000.0).toString()) }
    override fun updateSeekStep(stepMs: Long) {
        seekStep = stepMs
        mpv?.let { bindSeekKeys(it); updateControls(it) }
    }

    private fun bindSeekKeys(target: Mpv) {
        val seconds = seekStep / 1000.0
        target.command("keybind", "LEFT", "seek -$seconds relative+exact")
        target.command("keybind", "RIGHT", "seek $seconds relative+exact")
    }

    override fun applyOptions(options: PlaybackOptions) {
        val previous = this.options
        this.options = options
        mpv?.let { applyOptionsTo(it, options, previous) }
    }

    /** Changing loudness must not reset tracks, speed or picture settings selected during playback. */
    private fun applyOptionsTo(target: Mpv, options: PlaybackOptions, previous: PlaybackOptions? = null) {
        if (previous?.clearerVoices != options.clearerVoices) {
            loudness?.setEnabled(options.clearerVoices, announce = previous != null)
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

    /** Synchronously lets go of the video window (the player screen is about to destroy it). */
    internal fun dropSurface(windowId: Long) {
        if (drawingInto != windowId) return
        drawingInto = null
        val current = mpv ?: return
        mpv = null
        loudness = null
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
        position = 0; duration = 0; cached = 0; lastAspect = 0f
        loadedExternal.clear()
        registered.clear()
        val oldMpv = mpv; mpv = null
        loudness = null
        val drewInto = drawingInto
        drawingInto = null
        val oldStream = stream; stream = null
        val oldTorrent = torrent; torrent = null
        if (oldMpv != null || oldStream != null || oldTorrent != null) {
            val cleanup = CoroutineScope(Dispatchers.IO + NonCancellable).launch {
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
