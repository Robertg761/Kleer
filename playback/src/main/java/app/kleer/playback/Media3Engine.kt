package app.kleer.playback

import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.view.accessibility.CaptioningManager
import androidx.media3.common.*
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.trackselection.MappingTrackSelector.MappedTrackInfo
import androidx.media3.ui.PlayerView
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import app.kleer.core.ImportedSource
import app.kleer.playback.torrent.*
import java.util.Locale
import java.util.UUID
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.*

/**
 * Media3 1.5 selects forced text against its automatic audio choice, then applies track overrides.
 * A manual choice or a switch away from commentary can change the language. Use that audio for
 * text selection too, but only if its group is present in this period. Keep the user's preferences.
 */
@androidx.annotation.OptIn(UnstableApi::class)
private class PlaybackTrackSelector(context: Context) : DefaultTrackSelector(context) {
    override fun selectTextTrack(mappedTrackInfo: MappedTrackInfo, rendererFormatSupports: Array<Array<IntArray>>,
        params: Parameters, selectedAudioLanguage: String?): android.util.Pair<ExoTrackSelection.Definition, Int>? {
        val audio = params.overrides.values.firstOrNull { choice ->
            choice.type == C.TRACK_TYPE_AUDIO && (0 until mappedTrackInfo.rendererCount).any { index ->
                mappedTrackInfo.getTrackGroups(index).indexOf(choice.mediaTrackGroup) != C.INDEX_UNSET
            }
        }
        val language = if (audio == null) selectedAudioLanguage else
            audio.trackIndices.firstOrNull()?.let { audio.mediaTrackGroup.getFormat(it).language }
        return super.selectTextTrack(mappedTrackInfo, rendererFormatSupports, params, language)
    }
}

/** Public controls and callbacks run on the application main dispatcher. */
@androidx.annotation.OptIn(UnstableApi::class)
class Media3Engine internal constructor(
    context: Context,
    private val onPlayer: (ExoPlayer?) -> Unit,
    private val openTorrent: suspend (File, TorrentSource) -> TorrentSession,
) : PlaybackEngine {
    constructor(context: Context, onPlayer: (ExoPlayer?) -> Unit = {}) : this(context, onPlayer,
        { root, source -> TorrentSessionCoordinator.shared.open(root, source) })
    private val context = context.applicationContext
    private val scope = applicationScope
    internal val sessionPlayer: Player? get() = sessionControls
    private var sessionControls: PlaybackSessionPlayer? = null
    private var player: ExoPlayer? = null
    private var options = PlaybackOptions()
    private var seekStepMs = 10_000L
    private var sessionSeekTo: (Long) -> Unit = {}
    private var sessionSeekBy: (Long) -> Unit = {}
    private var output: PlayerView? = null
    private var external = emptyList<ExternalSubtitle>()
    private var events: ((EngineEvent) -> Unit)? = null
    private var generation = 0L
    private var timelineReady = false
    private var session: TorrentSession? = null
    /** Read on the playback thread: decode Dolby Vision as its base layer after a native decoder failed. */
    /** This source's Dolby Vision decoder failed: its base layer is decoded instead. */
    @Volatile private var dolbyVisionBaseLayerOnly = false
    /** Profiles this device is known to fail on (see [DolbyVisionMemory]); read on the playback thread. */
    @Volatile private var dolbyVisionFailedProfiles: Set<Int> = emptySet()
    /** The profile whose decoder just failed on this source; remembered for the device once the base layer plays. */
    private var dolbyVisionRetryProfile: Int? = null
    private fun decodesBaseLayerOnly(codecs: String?) = dolbyVisionBaseLayerOnly || dolbyVisionProfile(codecs) in dolbyVisionFailedProfiles
    private var metadata: PlaybackMetadata? = null
    private val sourceStates = PlaybackSourceObserver(scope)
    private val sourceProgress = PlaybackSourceObserver(scope)
    private val network = NetworkMonitor(context)
    private val frameRate = FrameRateMatcher.shared(context)
    /** The player is ready to play but kept paused while the TV changes display mode for it (see [StartHold]). */
    private var startHeld = false
    /** A "paused" was reported as "buffering" during the held start; if the viewer paused meanwhile it is owed. */
    private var heldPauseHidden = false
    private val preparation = PlaybackPreparation<TorrentSession, TorrentSelection>(scope, { it.cancel() }, { it.close() })
    // Direct-source helpers: container probing, automatic recovery and the start-position check.
    private var probeJob: Job? = null
    private var recoveryJob: Job? = null
    private var recovery = RecoveryBudget()
    /** This source has shown playback; a failure after that is worth reopening. Read on loader threads too. */
    @Volatile private var hasPlayed = false
    private var videoDecoderName: String? = null
    private var audioDecoderName: String? = null
    private var droppedVideoFrames = 0

    /**
     * What is actually decoding and how the buffer stands, for the on-screen playback details. Main thread.
     * Names of decoders and formats only: nothing from the source's address.
     */
    fun diagnostics(): List<Pair<String, String>> {
        val current = player ?: return emptyList()
        val rows = mutableListOf<Pair<String, String>>()
        current.videoFormat?.let { video ->
            val dolbyVision = video.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION
            val size = listOfNotNull(
                if (video.width > 0 && video.height > 0) "${video.width}×${video.height}" else null,
                video.frameRate.takeIf { it > 0 }?.let { String.format(Locale.ROOT, "%.3f fps", it) },
                video.codecs ?: video.sampleMimeType?.substringAfter('/'),
                if (dolbyVision) (if (dolbyVisionBaseLayerMime(video.codecs) != null && decodesBaseLayerOnly(video.codecs))
                    "Dolby Vision, base layer only" else "Dolby Vision") else null,
            ).joinToString(" · ")
            rows += "Video" to size
            rows += "Video decoder" to (videoDecoderName ?: "starting")
            frameRate.describe()?.let { rows += "Display" to it }
        }
        current.audioFormat?.let { audio ->
            rows += "Audio" to listOfNotNull(audio.sampleMimeType?.substringAfter('/'),
                audio.channelCount.takeIf { it > 0 }?.let { "$it ch" },
                audio.sampleRate.takeIf { it > 0 }?.let { "$it Hz" }).joinToString(" · ")
            rows += "Audio output" to when {
                bitstreamAudio -> "Passthrough to the receiver"
                audioDecoderName != null -> "Decoded by $audioDecoderName" + if (AudioOutputPolicy.passthroughDisabled) " (passthrough off after a failure)" else ""
                else -> "starting"
            }
        }
        rows += "Dropped frames" to droppedVideoFrames.toString()
        rows += "Buffered" to String.format(Locale.ROOT, "%.1f s", current.totalBufferedDuration / 1000.0)
        return rows
    }
    private var recovering = false
    private var startResolved = false
    // Kleer renders addon/source subtitles itself; Media3 renders embedded tracks.
    private val overlay = ExternalSubtitleOverlay { player?.takeIf { timelineReady }?.currentPosition }
    private val placement = SubtitlePlacement { listOfNotNull(overlay.subtitleView) }
    private var subtitleInsetPx = 0
    private var externalJob: Job? = null
    /** A subtitle download left to finish into the cache after a skip back gave up waiting for it. */
    private var detachedLoad: Job? = null
    private val subtitleLoads = SubtitleLoads(scope)
    private var externalActive: String? = null
    private var externalLoading: String? = null
    // The subtitle shown (or loading) and whether Kleer chose it, for the one hash-ranked upgrade.
    private var activeEntry: ExternalSubtitle? = null
    private var activeAutomatic = false
    private var loadingEntry: ExternalSubtitle? = null
    private var loadingAutomatic = false
    private var hashChecked = false
    // Subtitle files inside the torrent, by subtitle id; read only after start-up ([startupGate]).
    private var torrentSubtitleFiles = emptyMap<String, TorrentFile>()
    private var torrentSelection: TorrentSelection? = null
    private var startupGate = CompletableDeferred<Unit>()
    // Direct sources: the player's own client (headers, resolved-link cache) and hints, for the video hash.
    private var directClient: okhttp3.OkHttpClient? = null
    private var directContainer: StreamContainer? = null
    private var directSizeHint: Long? = null
    private var directFilename: String? = null
    private var subtitleDelayMs = 0L
    // The same timing for embedded tracks, read by the text renderer on the playback thread.
    private val embeddedSubtitleDelay = SubtitleDelay()
    // Sound timing, read by the audio sink on the playback thread; the controller sets it for every start.
    private val soundDelay = SoundDelay()
    // The Loudness equalization setting, read by the audio sink's processor on the playback thread.
    private val clearerVoices = ClearerVoicesSwitch()
    private var manualTextChoice = false
    /** Subtitles shown for a moment after a skip back ([SkipBackSubtitles]); the saved choice is still Off. */
    private var momentary = false
    private var momentaryJob: Job? = null
    // Variants in the same language can have different timings. Remember the track turned off in this file only.
    private var rewindEmbedded: Format? = null
    private var rewindExternal: ExternalSubtitle? = null
    private var autoExternalTried = mutableSetOf<String>()
    // An automatic torrent subtitle failed (usually a slow swarm): addon subtitles go before the other torrent files.
    private var autoTorrentFailed = false
    private var subtitleFailed = false
    private var warnings = emptyList<PlaybackWarning>()
    private var rangeIgnored = false
    private var noRangeCache: NoRangeCache? = null
    private var noRangeKey: String? = null
    private var videoOverride: String? = null
    private var boosting = false
    private var bitstreamAudio = false
    private var bitstreamTracks = 0
    private var directUrl: String? = null
    private var localPreview: Uri? = null
    private var liveReconnects = 0
    private var lastLiveReconnectMs = 0L
    private var exactStart = false
    private var restartJudgedFromMs: Long? = null
    /** Bytes the player has received from a direct source; written on loader threads. */
    private val received = java.util.concurrent.atomic.AtomicLong()
    private val receivedCounter = object : androidx.media3.datasource.TransferListener {
        override fun onTransferInitializing(source: DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) {}
        override fun onTransferStart(source: DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) {}
        override fun onBytesTransferred(source: DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
            received.addAndGet(bytesTransferred.toLong())
        }
        override fun onTransferEnd(source: DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) {}
    }
    override val transferredBytes: Long get() = if (directUrl != null) received.get() else -1
    override val progressReady get() = timelineReady && player != null
    override val positionMs get() = if (progressReady) player!!.let { current ->
        // With sound timing "later" the sound's tail outlasts the picture: the position is held at the duration.
        val delayUs = soundDelay.delayUs
        val position = current.currentPosition.coerceAtLeast(0)
        if (delayUs == 0L) position else positionWithinDuration(position, current.duration)
    } else preparation.positionMs
    override val bufferedPositionMs get() = if (progressReady) player!!.bufferedPosition.coerceAtLeast(0) else preparation.positionMs
    override val durationMs get() = if (progressReady) player!!.duration.takeIf { it != C.TIME_UNSET }?.coerceAtLeast(0) ?: 0L else 0L
    /**
     * Distance behind the live window's default position. Media3 moves that position with every
     * playlist/manifest refresh, so this works without EXT-X-PROGRAM-DATE-TIME (most IPTV) and is 0
     * at the live edge. Null for on-demand media and for unseekable live streams.
     */
    // A held start is not a refusal to play: it reports what will happen when it is released.
    override val playWhenReadyNow: Boolean? get() = player?.let { if (startHeld) preparation.playWhenReady else it.playWhenReady }
    override val liveOffsetMs: Long? get() {
        val current = player?.takeIf { progressReady && it.isCurrentMediaItemLive } ?: return null
        val timeline = current.currentTimeline
        val index = current.currentMediaItemIndex
        if (timeline.isEmpty || index !in 0 until timeline.windowCount) return null
        val window = timeline.getWindow(index, Timeline.Window())
        if (!window.isSeekable || window.defaultPositionMs == C.TIME_UNSET) return null
        return (window.defaultPositionMs - current.currentPosition).coerceAtLeast(0)
    }

    override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
        // The controller sets the sound timing just before every start (kept for a restart of the same file).
        val soundDelayUs = soundDelay.delayUs
        clearResources(detachOutput = false)
        soundDelay.delayUs = soundDelayUs
        val token = generation
        // Media3's default logger may print nested transport URLs. Only typed errors leave this boundary.
        androidx.media3.common.util.Log.setLogLevel(androidx.media3.common.util.Log.LOG_LEVEL_OFF)
        external = request.subtitles.distinctBy { it.url }
        events = listener
        metadata = request.metadata
        preparation.reset(request.resumeMs, request.playWhenReady)
        exactStart = request.exactStart
        restartJudgedFromMs = request.restartJudgedFromMs
        received.set(0)
        options = request.options
        clearerVoices.on = options.clearerVoices
        applyVideoFit()
        applySubtitleAppearance()
        listener(EngineEvent.SubtitleStatus(loading = false, delayMs = 0))
        if (generation != token) return
        val payload = request.selection.stream.payload
        try {
            if (request.localFile) {
                // A direct source on this device (DirectSource): a plain file or content data source, no network.
                val url = requireNotNull(payload.text("url"))
                if (!isLocalUri(url)) { fail(token, PlaybackFailure.UNSUPPORTED_SOURCE); return }
                localPreview = Uri.parse(url)
                val name = payload.objectValue("behaviorHints").text("filename")
                val container = containerFromHints(url, null, name) ?: StreamContainer.PROGRESSIVE
                createPlayer(token, Uri.parse(url), androidx.media3.datasource.DefaultDataSource.Factory(context), container, null,
                    direct = false, nameHint = extensionHint(name))
            } else if (request.selection.importedMedia != null || classifyStream(request.selection.stream) == PlaybackSourceKind.TORRENT) {
                val imported = request.selection.importedMedia
                val source = when (val origin = imported?.source) {
                    is ImportedSource.Magnet -> TorrentSource.magnet(origin.uri, imported.fileIndex)
                    is ImportedSource.Torrent -> TorrentSource.localTorrent(origin.bytes(), imported.fileIndex)
                    null -> TorrentSource.fromDescriptor(request.selection.stream).also { torrent ->
                        if (torrent.fileIndex == null) torrent.episodeHint = episodeOf(request.selection.videoId)
                    }
                }
                listener(EngineEvent.SourceStatus(TorrentPlaybackStatus.FINDING_PEERS))
                if (generation != token) return
                // libtorrent cannot see a Wi-Fi/cellular handover or new addresses itself on Android 11+.
                // Main owns [session]; networkChanged only records the request, the backend's poll reopens.
                network.onRouteChange = { scope.launch { if (generation == token) session?.networkChanged() } }
                network.start()
                preparation.start(request.resumeMs,
                    acquire = { openTorrent(context.cacheDir, source) },
                    opened = { captured ->
                        if (generation != token) throw CancellationException()
                        session = captured
                        if (!preparation.playWhenReady && !request.keepLoading) captured.pause()
                        sourceStates.observe(captured.state) { state ->
                            if (generation == token && session === captured) onSourceState(state, token)
                        }
                        sourceProgress.observe(captured.progress) { progress ->
                            if (generation == token && session === captured && progress != null)
                                events?.invoke(EngineEvent.SourceProgress(progress.peers, progress.rateBytesPerSecond))
                        }
                    },
                    resolve = { captured -> captured.awaitReady() },
                    ready = { captured, selection ->
                        if (generation != token || session !== captured) throw CancellationException()
                        if (imported != null && (selection.canonicalInfoHash != imported.infoHash || selection.file.index != imported.fileIndex)) {
                            throw TorrentSessionException(TorrentSessionFailure.INVALID_FILE)
                        }
                        torrentSelection = selection
                        addTorrentSubtitles(token, selection, episodeOf(request.selection.videoId))
                        // The extension orders Media3's extractors (an MP3-headed AVI must not be sniffed as audio).
                        val extension = extensionHint(selection.file.path)?.let { ".$it" }.orEmpty()
                        val privateUri = Uri.parse("kleer-torrent://playback/${UUID.randomUUID()}$extension")
                        val http = OkHttpDataSource.Factory(subtitleHttpClient).setUserAgent("Kleer/0.1")
                        val data = PrivateTorrentDataSource.Factory(privateUri, TorrentDataSource.Factory(selection.layout, selection.file, captured), http)
                        createPlayer(token, privateUri, data, StreamContainer.PROGRESSIVE, null, direct = false, nameHint = null)
                    },
                    failure = { error -> fail(token, torrentFailure(error) ?: PlaybackFailure.TORRENT_NATIVE) },
                    initialPlayWhenReady = request.playWhenReady,
                )
            } else if (classifyStream(request.selection.stream) == PlaybackSourceKind.DIRECT) {
                val url = requireNotNull(payload.text("url"))
                directUrl = url
                val hints = payload.objectValue("behaviorHints")
                val headers = hints.objectValue("proxyHeaders").objectValue("request")
                    .mapNotNull { (key, value) -> (value as? JsonPrimitive)?.contentOrNull?.let { key to it } }.toMap()
                val client = secureClient(url, headers)
                directClient = client
                directSizeHint = hints.text("videoSize")?.toLongOrNull()?.takeIf { it > 0 }
                directFilename = hints.text("filename")
                // Progressive files only: adaptive segments and the container probe never jump into a file.
                // A server that ignores Range hands its full-file response to a disk cache, so later jumps into the
                // file are served from what was already downloaded instead of restarting at byte 0 (NoRangeCache).
                // A restart of the same link (Replay, Try again) takes over the previous engine's cache.
                val cacheKey = url + "\n" + headers.toSortedMap()
                val shelved = NoRangeCacheShelf.shared.take(cacheKey)
                val noRange = shelved ?: run {
                    val cacheDirectory = java.io.File(context.cacheDir, "kleer-progressive")
                    NoRangeCache.clearStale(cacheDirectory)
                    NoRangeCache(cacheDirectory, execute = { request -> client.newCall(request).execute() })
                }
                noRangeCache?.close()
                noRangeCache = noRange
                noRangeKey = cacheKey
                if (shelved?.isActive == true) scope.launch { if (generation == token) onRangeIgnored() }
                val detector = RangeIgnoredDetector(handover = noRange::adopt, acceptsType = { type -> isPlayableProgressiveType(type) }) {
                    scope.launch { if (generation == token) onRangeIgnored() }
                }
                val progressiveClient by lazy { client.newBuilder().addInterceptor(detector).build() }
                fun data(container: StreamContainer): DataSource.Factory {
                    val http = OkHttpDataSource.Factory(if (container == StreamContainer.PROGRESSIVE) progressiveClient else client)
                        .setUserAgent("Kleer/0.1").setTransferListener(receivedCounter)
                    if (container != StreamContainer.PROGRESSIVE) return http
                    // A web page served instead of a progressive file is a dead/expired link, not a format problem.
                    http.setContentTypePredicate { type -> isPlayableProgressiveType(type) }
                    return NoRangeAwareDataSource.Factory(http, noRange)
                }
                val declaredMime = payload.text("mimeType") ?: hints.text("mimeType")
                val known = containerFromHints(url, declaredMime, hints.text("filename"))
                    ?: declaredMime?.takeIf { it.startsWith("video/", true) || it.startsWith("audio/", true) }?.let { StreamContainer.PROGRESSIVE }
                val nameHint = extensionHint(hints.text("filename"))
                if (known != null) {
                    createPlayer(token, Uri.parse(url), data(known), known, declaredMime, direct = true, nameHint = nameHint)
                } else {
                    // An extensionless redirector may hide an HLS/DASH manifest; sniff its first bytes.
                    probeJob = scope.launch {
                        val probed = probeContainer(client, url)
                        if (generation != token) return@launch
                        probeJob = null
                        try { createPlayer(token, Uri.parse(url), data(probed), probed, declaredMime, direct = true, nameHint = nameHint) }
                        catch (_: CancellationException) {}
                        catch (_: Exception) { fail(token, PlaybackFailure.SOURCE) }
                    }
                }
            } else fail(token, PlaybackFailure.UNSUPPORTED_SOURCE)
        } catch (_: CancellationException) {
            // A reentrant release/replacement invalidated this preparation.
        } catch (error: Exception) {
            fail(token, torrentFailure(error) ?: PlaybackFailure.SOURCE)
        }
    }

    private fun createPlayer(token: Long, uri: Uri, data: DataSource.Factory, container: StreamContainer, declaredMime: String?,
        direct: Boolean, nameHint: String?) {
        if (generation != token) return
        dolbyVisionBaseLayerOnly = false
        dolbyVisionRetryProfile = null
        dolbyVisionFailedProfiles = DolbyVisionMemory.failedProfiles(context)
        val renderers = KleerRenderersFactory(context, pcmOnly = AudioOutputPolicy.passthroughDisabled, embeddedSubtitleDelay, ::decodesBaseLayerOnly, soundDelay, clearerVoices)
        // MKV video tracks declare their frame rate only where TVs can match it; phones keep Media3's default.
        val sources = DefaultMediaSourceFactory(data, kleerExtractors(nameHint, matroskaFrameRate = frameRate.enabled,
            cueHistory = renderers.cueHistory))
        // Torrent reads keep Media3's defaults; network sources back off longer and fail fast on dead links.
        if (direct) {
            network.start()
            sources.setLoadErrorHandlingPolicy(KleerLoadErrorPolicy(adaptive = container != StreamContainer.PROGRESSIVE, network = network,
                established = { hasPlayed }))
        }
        val created = ExoPlayer.Builder(context, renderers).setMediaSourceFactory(sources)
            .setTrackSelector(PlaybackTrackSelector(context))
            .setLoadControl(kleerLoadControl(Runtime.getRuntime().maxMemory())).build()
        player = created
        directContainer = if (direct) container else null
        heldPauseHidden = false
        startHeld = frameRate.configure(created) { releaseStart(token, created) }
        bitstreamAudio = false
        bitstreamTracks = 0
        output?.player = created
        created.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        created.setHandleAudioBecomingNoisy(true)
        // Keep Wi-Fi awake while audio continues from the notification with the screen off.
        // Torrents need the Wi-Fi lock too: peers keep sending while the screen is off.
        created.setWakeMode(C.WAKE_MODE_NETWORK)
        // Re-select tracks when outputs change (HDMI receiver, Bluetooth), e.g. passthrough to PCM.
        (created.trackSelector as? DefaultTrackSelector)?.let { selector ->
            selector.setParameters(selector.buildUponParameters().setAllowInvalidateSelectionsOnRendererCapabilitiesChange(true))
        }
        // Apply before listener installation/registration so default 1x cannot replace pending options.
        created.playbackParameters = PlaybackParameters(options.speed, created.playbackParameters.pitch)
        applyTrackPreferences(created, previous = null)
        if (generation != token || player !== created) return
        created.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) {
                if (generation != token || player !== created) return
                // Bitstream (passthrough) output to a receiver cannot change speed; keep the user's choice.
                // Count live bitstream AudioTracks: an old track's delayed release (after a seek) must not
                // clear the flag while its replacement is still bitstreaming.
                if (!Util.isEncodingLinearPcm(audioTrackConfig.encoding)) bitstreamTracks++
                bitstreamAudio = bitstreamTracks > 0
                emitCapabilities(created)
            }
            override fun onLoadError(eventTime: AnalyticsListener.EventTime, loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
                mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData, error: java.io.IOException, wasCanceled: Boolean) {
                // Media3 is retrying a failed load: say so instead of an unexplained "Buffering…".
                if (generation != token || player !== created || wasCanceled || !direct || recovering) return
                if (created.playbackState != Player.STATE_BUFFERING && created.playbackState != Player.STATE_IDLE) return
                recovering = true
                events?.invoke(EngineEvent.Recovering(true))
            }
            override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                initializedTimestampMs: Long, initializationDurationMs: Long) { if (player === created) videoDecoderName = decoderName }
            override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                initializedTimestampMs: Long, initializationDurationMs: Long) { if (player === created) audioDecoderName = decoderName }
            override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                if (player === created) droppedVideoFrames += droppedFrames
            }
            override fun onVideoInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?) {
                // The earliest the video's rate is known for every kind of source: before its decoder starts.
                if (generation == token && player === created) frameRate.video(created, format.frameRate)
            }
            override fun onAudioTrackReleased(eventTime: AnalyticsListener.EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) {
                if (generation != token || player !== created || Util.isEncodingLinearPcm(audioTrackConfig.encoding)) return
                bitstreamTracks = (bitstreamTracks - 1).coerceAtLeast(0)
                if (bitstreamTracks > 0 || !bitstreamAudio) return
                bitstreamAudio = false
                emitCapabilities(created)
            }
        })
        val signals = Media3PlaybackSignals({ preparation.playWhenReady }) { requested ->
            if (requested) { preparation.play(); session?.resume() }
            else { preparation.pause(); session?.pause() }
        }
        created.addListener(object : Player.Listener {
            private fun active() = generation == token && player === created
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (!active()) return
                resolveStartPosition(created)
                if (!active()) return
                updateTimeline(created)
                // Torrent read-ahead is sized by the file's average bitrate; an unknown duration leaves it off.
                if (active() && !direct) torrentSelection?.let { selection ->
                    val duration = if (created.isCurrentMediaItemLive) C.TIME_UNSET else created.duration
                    session?.setPlaybackRate(ReadAheadPolicy.averageBytesPerSecond(selection.file.size, duration))
                }
            }
            override fun onAvailableCommandsChanged(availableCommands: Player.Commands) { if (active()) emitCapabilities(created) }
            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                if (!active()) return
                val speed = playbackParameters.speed
                if (speed.isFinite() && speed > 0f) {
                    if (boosting || (bitstreamAudio || created.isCurrentMediaItemLive) && speed != options.speed) {
                        // The audio sink forced this speed; report it without replacing the saved preference.
                        events?.invoke(EngineEvent.Parameters(speed, persist = false))
                        return
                    }
                    options = options.copy(speed = speed)
                    events?.invoke(EngineEvent.Parameters(speed))
                }
            }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (!active()) return
                updateTimeline(created)
                overlay.update()
                if (active()) events?.invoke(EngineEvent.PositionDiscontinuity)
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (!active()) return
                updateTimeline(created)
                if (!active()) return
                if (playbackState == Player.STATE_ENDED && direct && isProgressiveLive(created, directUrl)) {
                    // Radio (ICY) and live video channels reconnect indefinitely when drops are minutes
                    // apart; an unknown-length audio file without ICY headers is capped so it cannot loop.
                    val now = SystemClock.elapsedRealtime()
                    val radioOrChannel = created.videoFormat != null || hasIcyHeaders(created.audioFormat)
                    if (radioOrChannel && now - lastLiveReconnectMs > LIVE_RECONNECT_WINDOW_MS) liveReconnects = 0
                    lastLiveReconnectMs = now
                }
                if (playbackState == Player.STATE_ENDED && direct && isProgressiveLive(created, directUrl) && liveReconnects < MAX_LIVE_RECONNECTS) {
                    liveReconnects++
                    // A live TS/radio stream "ends" when the server drops the connection: reconnect at the head.
                    if (recover(token, created, ErrorDecision(PlaybackFailure.LIVE_STOPPED, ErrorRecovery.LIVE_EDGE))) return
                    fail(token, PlaybackFailure.LIVE_STOPPED)
                    return
                }
                if (playbackState == Player.STATE_READY && recovering) {
                    recovering = false
                    events?.invoke(EngineEvent.Recovering(false))
                    if (!active()) return
                }
                // Ready, wanted playing and kept paused for the display: to the viewer that is still loading.
                val heldStart = startHeld && preparation.playWhenReady
                if (playbackState == Player.STATE_READY) { frameRate.ready(created); if (!active()) return }
                val event = signals.stateChanged(playbackState, created.isPlaying, created.playerError != null)
                if (heldStart && event == EngineEvent.Paused) { heldPauseHidden = true; events?.invoke(EngineEvent.Buffering) }
                else event?.let { events?.invoke(it) }
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (active()) control { signals.intentChanged(playWhenReady).let { events?.invoke(it) } }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (active() && isPlaying) {
                    hasPlayed = true
                    // The base layer plays where the Dolby Vision decoder failed: that is the decoder, not the file.
                    dolbyVisionRetryProfile?.let { profile ->
                        dolbyVisionRetryProfile = null
                        DolbyVisionMemory.markFailed(context, profile)
                    }
                }
                if (active() && created.playbackState == Player.STATE_READY) {
                    updateTimeline(created)
                    if (!active()) return
                    events?.invoke(if (isPlaying) EngineEvent.Playing else EngineEvent.Paused)
                }
            }
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (!active()) return
                matchDisplay(created)
                if (!active()) return
                if (videoSize.width > 0 && videoSize.height > 0) {
                    events?.invoke(EngineEvent.VideoAspect(videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height))
                }
            }
            override fun onTracksChanged(tracks: Tracks) {
                if (!active()) return
                matchDisplay(created)
                if (!active()) return
                emitTracks()
                if (!active()) return
                updateWarnings()
                if (active()) maybeAutoSelectExternal()
                if (active()) avoidSecondaryAudio(created)
                if (active()) avoidUnreadableSubtitle(created)
            }
            override fun onPlayerError(error: PlaybackException) {
                if (!active()) return
                val failedCodecs = (error as? ExoPlaybackException)?.rendererFormat?.codecs
                if (!decodesBaseLayerOnly(failedCodecs) && canRetryOnDolbyVisionBaseLayer(error)) {
                    // Once per source: the player kept its item and position, so this resumes where decoding failed.
                    // The device remembers it only if the base layer then plays (see onIsPlayingChanged).
                    dolbyVisionBaseLayerOnly = true
                    dolbyVisionRetryProfile = dolbyVisionProfile(failedCodecs)
                    created.prepare()
                    return
                }
                torrentFailure(error)?.let { fail(token, it); return }
                // Right after an outage, DNS/connect errors are leftovers of being offline, not server facts. Nor are
                // they facts about a server that was sending this very file a moment ago: that is a network fault.
                val transport = if (direct) transportFailure(error, !network.unsettled) else null
                val passing = transport != null && hasPlayed && isPassingTransportFailure(transport, error)
                if (transport != null && !passing) { fail(token, transport); return }
                val decision = if (passing) ErrorDecision(PlaybackFailure.NETWORK, ErrorRecovery.REPREPARE)
                    else classifyPlaybackError(error.errorCode, httpStatusOf(error), live = created.isCurrentMediaItemLive, played = hasPlayed)
                if (decision.failure == PlaybackFailure.AUDIO_OUTPUT && !AudioOutputPolicy.passthroughDisabled &&
                    (bitstreamAudio || isBitstreamAudio(created.audioFormat?.sampleMimeType))) {
                    // The receiver refused bitstream audio. Decode to PCM from now on; the controller restarts once.
                    AudioOutputPolicy.disable(context)
                    fail(token, PlaybackFailure.AUDIO_OUTPUT)
                    return
                }
                // Torrent reads never fail for connectivity; their errors were mapped above.
                val recoverable = decision.recovery != ErrorRecovery.NONE && (direct || decision.failure != PlaybackFailure.NETWORK)
                // A decoder that keeps failing at the same frame, or a file that keeps reading as damaged at the same
                // place, gets two reopenings, not the full budget.
                val decoderRetry = error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
                    error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
                if (recoverable && recover(token, created, decision, if (decoderRetry) 2 else null)) return
                // A Dolby Vision track that still fails (no base layer, or the base layer failed too) says so.
                val dolbyVision = decision.failure == PlaybackFailure.CODEC &&
                    (error as? ExoPlaybackException)?.rendererFormat?.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION
                fail(token, if (dolbyVision) PlaybackFailure.DOLBY_VISION else decision.failure)
            }
        })
        val absoluteSeek = sessionSeekTo
        val relativeSeek = sessionSeekBy
        sessionControls = PlaybackSessionPlayer(created, seekStepMs,
            active = { generation == token && player === created }, seekTo = absoluteSeek, seekBy = relativeSeek,
            heldStart = ::heldStartIntent)
        val item = MediaItem.Builder().setUri(uri).setMediaId("kleer-current").setMediaMetadata(mediaMetadata())
        (container.mimeType ?: declaredMime)?.let(item::setMimeType)
        events?.invoke(EngineEvent.Parameters(created.playbackParameters.speed))
        if (generation != token || player !== created) return
        emitCapabilities(created)
        if (generation != token || player !== created) return
        onPlayer(created)
        if (generation != token || player !== created) return
        // Without a saved position, let Media3 choose the default start: for live streams that is the
        // live edge at the stream's target latency (an explicit 0 would mean the oldest DVR point).
        if (preparation.positionMs > 0) created.setMediaItem(item.build(), preparation.positionMs)
        else created.setMediaItem(item.build(), true)
        if (generation != token || player !== created) return
        created.prepare()
        if (generation == token && player === created) created.playWhenReady = preparation.playWhenReady && !startHeld
        if (generation == token && player === created) emitTracks()
    }

    /** Tells the display matcher what video [created] plays, once the player knows. */
    private fun matchDisplay(created: ExoPlayer) {
        val format = created.videoFormat
        if (format != null) frameRate.video(created, format.frameRate)
        else if (created.currentTracks.groups.let { groups -> groups.isNotEmpty() && groups.none { it.type == C.TRACK_TYPE_VIDEO && it.isSelected } })
            frameRate.noVideo(created)
    }

    /** The display is ready for this source: start it now, unless the viewer paused in the meantime. */
    private fun releaseStart(token: Long, created: ExoPlayer) {
        if (generation != token || player !== created || !startHeld) return
        startHeld = false
        val owed = heldPauseHidden
        heldPauseHidden = false
        control {
            if (preparation.playWhenReady) created.play()
            else if (owed && created.playbackState == Player.STATE_READY) events?.invoke(EngineEvent.Paused)
        }
    }

    /** Play or pause from the system (media session) during a held start: taken as the intent for when it is released. */
    private fun heldStartIntent(wanted: Boolean): Boolean {
        if (!startHeld) return false
        control { if (wanted) { preparation.play(); session?.resume() } else { preparation.pause(); session?.pause() } }
        events?.invoke(EngineEvent.PlayIntent(wanted))
        return true
    }

    private fun mediaMetadata(): MediaMetadata {
        val info = metadata
        val builder = MediaMetadata.Builder().setTitle(info?.title?.takeIf { it.isNotBlank() } ?: "Kleer")
        info?.title?.takeIf { it.isNotBlank() }?.let(builder::setDisplayTitle)
        info?.subtitle?.takeIf { it.isNotBlank() }?.let { builder.setSubtitle(it).setArtist(it) }
        info?.artworkUrl?.takeIf { it.startsWith("https://", true) || it.startsWith("http://", true) }
            ?.let { builder.setArtworkUri(Uri.parse(it)) }
        return builder.setMediaType(MediaMetadata.MEDIA_TYPE_VIDEO).build()
    }

    /**
     * Once the real timeline is known: live streams start at the live edge, and a saved position in
     * the final moments (or past the end of a shorter source) restarts instead of ending at once.
     */
    private fun resolveStartPosition(created: ExoPlayer) {
        if (startResolved) return
        val timeline = created.currentTimeline
        val index = created.currentMediaItemIndex
        if (timeline.isEmpty || index !in 0 until timeline.windowCount) return
        val window = timeline.getWindow(index, Timeline.Window())
        if (window.isPlaceholder) return
        startResolved = true
        if (window.isLive()) {
            // Live speed control needs 1x; a saved on-demand speed stays saved for later videos.
            if (created.playbackParameters.speed != 1f) created.playbackParameters = PlaybackParameters(1f, created.playbackParameters.pitch)
            if (preparation.positionMs > 0) {
                created.seekToDefaultPosition()
                preparation.seekTo(0)
                events?.invoke(EngineEvent.StartPosition(0))
            }
            return
        }
        val duration = window.durationMs.takeIf { it != C.TIME_UNSET && it > 0 } ?: return
        val position = created.currentPosition
        // A start set a few seconds before where the viewer left is judged from where they left.
        if (position > 0 && !exactStart && shouldRestartFrom(maxOf(position, restartJudgedFromMs ?: 0), duration)) {
            created.seekTo(0)
            preparation.seekTo(0)
            events?.invoke(EngineEvent.StartPosition(0))
        }
    }

    /** Returns false when the recovery budget is spent; the caller then reports the failure. */
    private fun recover(token: Long, created: ExoPlayer, decision: ErrorDecision, attempts: Int? = null): Boolean {
        // Media3 already retried network loads (and kept buffering through an outage up to the offline
        // grace period). A server-side fault gets one more full attempt; an outage that outlasted the
        // grace period is reported. Decoder and audio-output faults get the full budget.
        if (decision.failure == PlaybackFailure.NETWORK && !network.online) {
            // Adaptive loads capture their retry count up front, so an outage can still surface here:
            // wait for the network (within the offline grace period), then prepare again.
            val offlineFor = network.offlineForMs ?: 0
            if (offlineFor >= OFFLINE_GRACE_MS) return false
            recoveryJob?.cancel()
            if (!recovering) {
                recovering = true
                events?.invoke(EngineEvent.Recovering(true))
                if (generation != token || player !== created) return true
            }
            recoveryJob = scope.launch {
                while (!network.online && (network.offlineForMs ?: 0) < OFFLINE_GRACE_MS) delay(1_000)
                if (generation != token || player !== created) return@launch
                recoveryJob = null
                if (!network.online) { fail(token, PlaybackFailure.NETWORK); return@launch }
                delay(500)
                if (generation != token || player !== created) return@launch
                try {
                    if (created.isCurrentMediaItemLive) created.seekToDefaultPosition()
                    created.prepare()
                } catch (_: Exception) { fail(token, decision.failure) }
            }
            return true
        }
        val limit = when {
            attempts != null -> attempts
            decision.failure == PlaybackFailure.NETWORK -> 1
            decision.recovery == ErrorRecovery.LIVE_EDGE -> 3
            else -> 4
        }
        val wait = recovery.nextDelayMs(SystemClock.elapsedRealtime(), limit) ?: return false
        recoveryJob?.cancel()
        if (!recovering) {
            recovering = true
            events?.invoke(EngineEvent.Recovering(true))
            if (generation != token || player !== created) return true
        }
        recoveryJob = scope.launch {
            delay(wait)
            if (generation != token || player !== created) return@launch
            recoveryJob = null
            try {
                if (decision.recovery == ErrorRecovery.LIVE_EDGE) created.seekToDefaultPosition()
                created.prepare()
            } catch (_: Exception) { fail(token, decision.failure) }
        }
        return true
    }

    private fun updateTimeline(created: ExoPlayer) {
        if (created.playbackState == Player.STATE_READY && !created.currentTimeline.isEmpty &&
            !created.currentTimeline.getWindow(created.currentMediaItemIndex, Timeline.Window()).isPlaceholder) {
            timelineReady = true
            startupGate.complete(Unit)
        }
        emitCapabilities(created)
    }
    private fun emitCapabilities(created: ExoPlayer) {
        val timeline = created.currentTimeline
        val index = created.currentMediaItemIndex
        val window = if (!timeline.isEmpty && index in 0 until timeline.windowCount) timeline.getWindow(index, Timeline.Window()) else null
        val seekability = when {
            window == null || window.isPlaceholder -> Seekability.UNKNOWN
            window.isSeekable && created.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) -> Seekability.SEEKABLE
            else -> Seekability.UNSEEKABLE
        }
        val live = window != null && !window.isPlaceholder && window.isLive()
        events?.invoke(EngineEvent.Capabilities(created.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH) && !bitstreamAudio && !live,
            seekability, live, bitstreamAudio = bitstreamAudio))
    }
    private fun onSourceState(state: TorrentSessionState, token: Long) {
        val status = when (state) {
            TorrentSessionState.FindingPeers -> TorrentPlaybackStatus.FINDING_PEERS
            TorrentSessionState.Buffering -> TorrentPlaybackStatus.BUFFERING
            TorrentSessionState.Ready -> TorrentPlaybackStatus.READY
            TorrentSessionState.Stalled -> TorrentPlaybackStatus.STALLED
            TorrentSessionState.Paused -> TorrentPlaybackStatus.PAUSED
            is TorrentSessionState.Failed -> { fail(token, torrentFailure(TorrentSessionException(state.failure))!!); return }
            TorrentSessionState.Closed -> return
        }
        events?.invoke(EngineEvent.SourceStatus(status))
    }
    private fun fail(token: Long, failure: PlaybackFailure) {
        if (generation != token) return
        val callback = events
        val failedGeneration = ++generation
        events = null
        sourceStates.close()
        sourceProgress.close()
        preparation.release() // Settle blocked readers now; keep trusted player progress for callback.
        session = null
        try { callback?.invoke(EngineEvent.Failed(failure)) }
        finally { if (generation == failedGeneration) clearResources(detachOutput = false) }
    }

    private fun describe(format: Format, kind: TrackKind) = TrackDescription(kind, language = format.language,
        label = format.label, sampleMimeType = format.sampleMimeType, codecs = format.codecs, channelCount = format.channelCount,
        width = format.width, height = format.height,
        bitrate = listOf(format.peakBitrate, format.averageBitrate, format.bitrate).firstOrNull { it > 0 } ?: -1,
        frameRate = format.frameRate,
        forced = format.selectionFlags and C.SELECTION_FLAG_FORCED != 0, default = format.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0,
        commentary = format.roleFlags and C.ROLE_FLAG_COMMENTARY != 0,
        describesVideo = format.roleFlags and C.ROLE_FLAG_DESCRIBES_VIDEO != 0,
        hearingImpaired = format.roleFlags and (C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND or C.ROLE_FLAG_CAPTION) != 0,
        hdr = hdrName(format))

    private fun hdrName(format: Format): String? = when {
        MimeTypes.VIDEO_DOLBY_VISION == format.sampleMimeType -> "Dolby Vision"
        format.colorInfo?.colorTransfer == C.COLOR_TRANSFER_ST2084 -> "HDR10"
        format.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG -> "HLG"
        else -> null
    }

    /** The viewer picked an audio track for this source: their choice is not second-guessed. */
    private var audioChosen = false

    /**
     * When the automatic choice landed on narration or commentary, play an ordinary track instead: one in the same
     * language, or else the video's main track. Done once per change of tracks; the override it sets is an ordinary
     * track choice the viewer can undo.
     */
    private fun avoidSecondaryAudio(current: ExoPlayer) {
        if (audioChosen) return
        class Entry(val group: Tracks.Group, val index: Int, val description: TrackDescription)
        val entries = current.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { group ->
            (0 until group.length).filter { group.isTrackSupported(it) }.map { Entry(group, it, describe(group.getTrackFormat(it), TrackKind.AUDIO)) }
        }
        val selected = entries.indexOfFirst { it.group.isTrackSelected(it.index) }
        val better = mainAudioInstead(entries.map { it.description }, selected)?.let(entries::get) ?: return
        current.trackSelectionParameters = current.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .setOverrideForType(TrackSelectionOverride(better.group.mediaTrackGroup, better.index)).build()
    }

    /**
     * When the automatic choice landed on a subtitle only because the file marks it as default, and it is in a language
     * the viewer does not read ([readableSubtitleInstead]), show a default one they do read, or none. A track the
     * viewer picked is an override and is never touched; the correction lasts until the subtitle choice changes.
     */
    private fun avoidUnreadableSubtitle(current: ExoPlayer) {
        if (!options.subtitlesEnabled) return
        val parameters = current.trackSelectionParameters
        if (C.TRACK_TYPE_TEXT in parameters.disabledTrackTypes || parameters.overrides.values.any { it.type == C.TRACK_TYPE_TEXT }) return
        class Entry(val group: Tracks.Group, val index: Int, val description: TrackDescription)
        val entries = current.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { group ->
            (0 until group.length).filter { group.isTrackSupported(it) }.map { Entry(group, it, describe(group.getTrackFormat(it), TrackKind.TEXT)) }
        }
        val selected = entries.indexOfFirst { it.group.isTrackSelected(it.index) }
        if (selected < 0) return
        val audio = current.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.firstNotNullOfOrNull { group ->
            (0 until group.length).firstOrNull { group.isTrackSelected(it) }?.let { group.getTrackFormat(it).language }
        }
        val readable = listOfNotNull(options.preferredSubtitleLanguage, options.preferredAudioLanguage) + Util.getSystemLanguageCodes()
        val better = readableSubtitleInstead(entries.map { it.description }, selected, audio, readable) ?: return
        val builder = parameters.buildUpon()
        if (better < 0) builder.setIgnoredTextSelectionFlags(C.SELECTION_FLAG_DEFAULT)
        else entries[better].let { builder.setOverrideForType(TrackSelectionOverride(it.group.mediaTrackGroup, it.index)) }
        current.trackSelectionParameters = builder.build()
    }

    private fun emitTracks() {
        // Source, torrent, then addon subtitles; see orderExternalSubtitles.
        val ordered = orderExternalSubtitles(external, normalizePlaybackLanguage(options.preferredSubtitleLanguage))
        // The player groups long lists by the text before the first " · " (app SubtitleChoices).
        val externalLabels = externalSubtitleLabels(ordered)
        val externalChoices = ordered.mapIndexed { index, subtitle ->
            PlaybackTrack("external:${subtitle.id}", externalLabels[index],
                externalActive == subtitle.id || externalLoading == subtitle.id, normalizePlaybackLanguage(subtitle.language),
                pendingSelection = externalLoading == subtitle.id)
        }
        events?.invoke(EngineEvent.Tracks(trackList(C.TRACK_TYPE_AUDIO), trackList(C.TRACK_TYPE_TEXT) + externalChoices,
            videoChoices(), videoOverride == null))
    }
    /**
     * Renditions of one audio/text track (an adaptive bitrate ladder) are one choice: id "group:i,j"
     * keeps adaptive switching within the ladder when it is selected.
     */
    private fun trackList(type: Int): List<PlaybackTrack> {
        val kind = if (type == C.TRACK_TYPE_AUDIO) TrackKind.AUDIO else TrackKind.TEXT
        val entries = player?.currentTracks?.groups.orEmpty().flatMapIndexed { groupIndex, group ->
            if (group.type != type) emptyList() else (0 until group.length).filter { group.isTrackSupported(it) }
                .groupBy { describe(group.getTrackFormat(it), kind).copy(bitrate = -1, width = -1, height = -1, frameRate = -1f) }
                .map { (description, indices) ->
                    Triple(trackLabel(description), PlaybackTrack("$groupIndex:${indices.joinToString(",")}", "",
                        indices.any(group::isTrackSelected), normalizePlaybackLanguage(description.language),
                        channels = if (kind == TrackKind.AUDIO) group.getTrackFormat(indices.first()).channelCount.coerceAtLeast(0) else 0), Unit)
                }
        }
        val labels = disambiguateLabels(entries.map { it.first })
        return entries.mapIndexed { index, entry -> entry.second.copy(label = labels[index]) }
    }
    /** Quality choices exist only when the source offers several supported video renditions. */
    private fun videoChoices(): List<PlaybackTrack> {
        val current = player ?: return emptyList()
        data class Candidate(val id: String, val format: Format, val selected: Boolean)
        val candidates = current.currentTracks.groups.flatMapIndexed { groupIndex, group ->
            if (group.type != C.TRACK_TYPE_VIDEO) emptyList() else (0 until group.length).filter { group.isTrackSupported(it) }
                .map { Candidate("$groupIndex:$it", group.getTrackFormat(it), group.isTrackSelected(it)) }
        }.filter { (it.format.sampleMimeType ?: "").startsWith("video/") }
        if (candidates.size < 2) return emptyList()
        val sorted = candidates.sortedWith(compareByDescending<Candidate> { maxOf(it.format.height, it.format.width * 9 / 16) }
            .thenByDescending { it.format.bitrate })
        val labels = disambiguateLabels(sorted.map { trackLabel(describe(it.format, TrackKind.VIDEO)) })
        return sorted.mapIndexed { index, candidate ->
            PlaybackTrack(candidate.id, labels[index], if (videoOverride == null) false else candidate.id == videoOverride)
        }
    }
    private fun updateWarnings() {
        val tracks = player?.currentTracks ?: return
        val next = mutableListOf<PlaybackWarning>()
        fun firstFormat(type: Int) = tracks.groups.firstOrNull { it.type == type && it.length > 0 }?.getTrackFormat(0)
        val video = firstFormat(C.TRACK_TYPE_VIDEO)
        if (video != null && warnsAsUnsupportedVideo(video.sampleMimeType) && !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO, true)) {
            next += PlaybackWarning(PlaybackWarningKind.VIDEO_UNSUPPORTED, codecDisplayName(video.sampleMimeType, video.codecs)
                ?.let { name -> hdrName(video)?.takeIf { it != name }?.let { "$name $it" } ?: name })
        }
        val audio = firstFormat(C.TRACK_TYPE_AUDIO)
        if (audio != null && !tracks.isTypeSupported(C.TRACK_TYPE_AUDIO, true)) {
            next += PlaybackWarning(PlaybackWarningKind.AUDIO_UNSUPPORTED, codecDisplayName(audio.sampleMimeType, audio.codecs))
        }
        if (rangeIgnored && player?.isCurrentMediaItemLive != true) next += PlaybackWarning(PlaybackWarningKind.SLOW_SEEKING)
        if (subtitleFailed) next += PlaybackWarning(PlaybackWarningKind.SUBTITLE_UNAVAILABLE)
        if (next != warnings) {
            warnings = next
            events?.invoke(EngineEvent.Warnings(next))
        }
    }

    /** Shown once per source while start-up or a seek waits on a server that re-sends the whole file. */
    private fun onRangeIgnored() {
        if (rangeIgnored) return
        rangeIgnored = true
        updateWarnings()
    }

    private fun select(type: Int, id: String?) {
        val player = player ?: return
        val builder = player.trackSelectionParameters.buildUpon().clearOverridesOfType(type).setTrackTypeDisabled(type, id == null)
        if (id != null) {
            val group = id.substringBefore(':').toIntOrNull()?.let { player.currentTracks.groups.getOrNull(it) } ?: return
            val indices = id.substringAfter(':', "").split(',').map { it.toIntOrNull() ?: return }
            if (group.type != type || indices.isEmpty() || indices.any { it !in 0 until group.length }) return
            builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, indices))
            if (type == C.TRACK_TYPE_TEXT) builder.setIgnoredTextSelectionFlags(0)
        }
        player.trackSelectionParameters = builder.build()
    }
    /**
     * "Off" still allows forced-narrative tracks in the playing audio language (translated signs or
     * foreign-language dialogue), matching how mainstream players treat a disabled subtitle choice.
     */
    private fun TrackSelectionParameters.Builder.forcedOnly(): TrackSelectionParameters.Builder =
        setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).setPreferredTextLanguages().setPreferredTextRoleFlags(0)
            .setSelectUndeterminedTextLanguage(false).setIgnoredTextSelectionFlags(C.SELECTION_FLAG_DEFAULT)
    /**
     * Back to Off: no chosen text track, only forced ones. The one recipe for the manual Off, a remembered Off and the
     * end of subtitles shown after a skip back, so a change to what Off means reaches all three.
     */
    private fun TrackSelectionParameters.Builder.subtitlesOff(): TrackSelectionParameters.Builder =
        clearOverridesOfType(C.TRACK_TYPE_TEXT).forcedOnly()
    private fun applyVideoFit() {
        output?.resizeMode = when (options.videoFit) {
            VideoFit.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            VideoFit.CROP -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            VideoFit.STRETCH -> AspectRatioFrameLayout.RESIZE_MODE_FILL
        }
    }
    private fun systemCaptionsEnabled(): Boolean = try {
        context.getSystemService(CaptioningManager::class.java)?.isEnabled == true
    } catch (_: Exception) { false }
    private fun styleSubtitles(subtitles: SubtitleView) {
        subtitles.setApplyEmbeddedStyles(options.subtitleStyle == SubtitleStyle.SYSTEM)
        subtitles.setApplyEmbeddedFontSizes(options.subtitleSize == SubtitleSize.SYSTEM)
        when (options.subtitleSize) {
            SubtitleSize.SYSTEM -> subtitles.setUserDefaultTextSize()
            SubtitleSize.SMALL -> subtitles.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * 0.8f)
            SubtitleSize.MEDIUM -> subtitles.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION)
            SubtitleSize.LARGE -> subtitles.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * 1.3f)
        }
        when (options.subtitleStyle) {
            // Without a system caption style Media3 would draw a solid black box; outline instead.
            SubtitleStyle.SYSTEM -> if (systemCaptionsEnabled()) subtitles.setUserDefaultStyle() else subtitles.setStyle(
                CaptionStyleCompat(Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null))
            SubtitleStyle.OUTLINED -> subtitles.setStyle(CaptionStyleCompat(Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null))
            SubtitleStyle.HIGH_CONTRAST -> subtitles.setStyle(CaptionStyleCompat(Color.WHITE, Color.BLACK, Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_NONE, Color.BLACK, null))
        }
    }
    private fun applySubtitleAppearance() {
        output?.subtitleView?.let(::styleSubtitles)
        overlay.style(::styleSubtitles)
    }
    private fun applyTrackPreferences(current: ExoPlayer, previous: PlaybackOptions?) {
        val audio = normalizePlaybackLanguage(options.preferredAudioLanguage)
        val text = normalizePlaybackLanguage(options.preferredSubtitleLanguage)
        val audioChanged = previous == null || normalizePlaybackLanguage(previous.preferredAudioLanguage) != audio
        val textChanged = previous == null || normalizePlaybackLanguage(previous.preferredSubtitleLanguage) != text ||
            previous.subtitlesEnabled != options.subtitlesEnabled
        if (!audioChanged && !textChanged) return
        val builder = current.trackSelectionParameters.buildUpon()
        if (audioChanged) builder.clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .setPreferredAudioLanguages(*preferredAudioLanguages(audio, Util.getSystemLanguageCodes().toList()).toTypedArray())
        if (textChanged) {
            builder.clearOverridesOfType(C.TRACK_TYPE_TEXT)
            if (options.subtitlesEnabled) {
                builder.setPreferredTextLanguage(text).setIgnoredTextSelectionFlags(0)
                    // An active Kleer-rendered subtitle replaces embedded text entirely.
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, externalActive != null || externalLoading != null)
            } else builder.subtitlesOff()
        }
        current.trackSelectionParameters = builder.build()
    }
    override fun boostSpeed(held: Boolean) = control {
        val current = player ?: return@control
        if (boosting == held || held && (bitstreamAudio || current.isCurrentMediaItemLive)) return@control
        boosting = held
        current.setPlaybackSpeed(if (held) 2f else options.speed)
    }

    override fun applyOptions(options: PlaybackOptions) = control {
        val previous = this.options
        this.options = options
        if (previous.subtitlesEnabled && !options.subtitlesEnabled) {
            // Leave automatic addon choices eligible for a newer file match unless the viewer timed this one.
            rewindExternal = activeEntry?.takeUnless { it.forced || (activeAutomatic && subtitleDelayMs == 0L) }
            rewindEmbedded = if (activeEntry == null) player?.chosenEmbeddedSubtitle() else null
            // The Settings switch must also clear Kleer's own overlay and any pending download.
            if (externalActive != null || externalLoading != null) {
                clearExternal()
                resumeSubtitleSelection()
                emitTracks()
            }
        }
        clearerVoices.on = options.clearerVoices
        applyVideoFit()
        applySubtitleAppearance()
        val current = player
        if (current != null) {
            // Unrelated preferences must not erase a manual track or active external selection.
            applyTrackPreferences(current, previous)
            if (current.playbackParameters.speed != options.speed && !current.isCurrentMediaItemLive) {
                current.playbackParameters = PlaybackParameters(options.speed, current.playbackParameters.pitch)
            }
        }
        if (normalizePlaybackLanguage(previous.preferredSubtitleLanguage) != normalizePlaybackLanguage(options.preferredSubtitleLanguage) ||
            previous.subtitlesEnabled != options.subtitlesEnabled) maybeAutoSelectExternal()
    }
    override fun bindSessionControls(seekTo: (Long) -> Unit, seekBy: (Long) -> Unit) {
        sessionSeekTo = seekTo
        sessionSeekBy = seekBy
    }
    override fun updateSeekStep(stepMs: Long) {
        require(stepMs in setOf(5_000L, 10_000L, 20_000L, 30_000L, 60_000L))
        seekStepMs = stepMs
        sessionControls?.updateStep(stepMs)
    }
    fun attachVideo(view: PlayerView) {
        if (output !== view) { output?.player = null; output?.let(overlay::detach); output?.let(placement::detach) }
        output = view; view.player = player; view.useController = false
        frameRate.attach(view)
        overlay.attach(view)
        placement.attach(view)
        placement.setInsetPx(subtitleInsetPx)
        applyVideoFit()
        applySubtitleAppearance()
    }
    fun detachVideo(view: PlayerView) {
        if (output === view) frameRate.detach(view)
        overlay.detach(view); placement.detach(view); view.player = null; if (output === view) output = null
    }
    override fun setSubtitleInset(px: Int) {
        subtitleInsetPx = px.coerceAtLeast(0)
        placement.setInsetPx(subtitleInsetPx)
    }
    override fun play() = control {
        preparation.play(); session?.resume()
        // During a held start the player is not touched; the intent is reported as the player would report it.
        if (startHeld) events?.invoke(EngineEvent.PlayIntent(true)) else player?.play()
    }
    override fun pause() = control { preparation.pause(); session?.pause(); player?.pause() }
    /** Keep the torrent swarm running while not playing (start-up in the background). */
    override fun holdStart() = control { preparation.pause(); player?.pause() }
    override fun seekTo(positionMs: Long) = control {
        preparation.seekTo(positionMs); player?.seekTo(preparation.positionMs)
        overlay.update()
    }
    override fun seekToLiveEdge() = control { player?.takeIf { it.isCurrentMediaItemLive }?.seekToDefaultPosition(); overlay.update() }
    private inline fun control(action: () -> Unit) {
        val token = generation
        try { action() } catch (error: Exception) { fail(token, torrentFailure(error) ?: PlaybackFailure.SOURCE) }
    }
    override fun selectAudio(trackId: String) { audioChosen = true; select(C.TRACK_TYPE_AUDIO, trackId) }
    override fun selectAudioAutomatically() {
        audioChosen = false
        val current = player ?: return
        current.trackSelectionParameters = current.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO).build()
    }
    override fun selectVideo(trackId: String?) {
        val current = player ?: return
        val builder = current.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
        if (trackId != null) {
            val parts = trackId.split(':').mapNotNull(String::toIntOrNull)
            val group = parts.getOrNull(0)?.let { current.currentTracks.groups.getOrNull(it) } ?: return
            val index = parts.getOrNull(1) ?: return
            if (group.type != C.TRACK_TYPE_VIDEO || index !in 0 until group.length) return
            builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
        }
        videoOverride = trackId
        current.trackSelectionParameters = builder.build()
        emitTracks()
    }
    private fun ExoPlayer.chosenEmbeddedSubtitle(): Format? {
        // An explicit pick can precede the corresponding onTracksChanged callback.
        val choice = trackSelectionParameters.overrides.values.firstOrNull { it.type == C.TRACK_TYPE_TEXT }
        if (choice != null) return choice.trackIndices.firstOrNull()?.let(choice.mediaTrackGroup::getFormat)
        return currentTracks.groups.firstNotNullOfOrNull { group ->
            if (group.type != C.TRACK_TYPE_TEXT) null else
                (0 until group.length).firstOrNull(group::isTrackSelected)?.let(group::getTrackFormat)
        }
    }
    override fun noteManualSubtitleChoice() { manualTextChoice = true; endMomentaryTracking() }
    private fun endMomentaryTracking() { momentary = false; momentaryJob?.cancel(); momentaryJob = null }
    override fun showSubtitlesForAMoment(ended: () -> Unit): Boolean {
        val current = player ?: return false
        if (options.subtitlesEnabled || externalActive != null || externalLoading != null) return false
        val preferred = normalizePlaybackLanguage(options.preferredSubtitleLanguage)
        // Reuse an already parsed choice immediately. Never start a torrent read for a short replay.
        val previous = rewindExternal?.takeIf { preferred == null || sameLanguage(it.language, preferred) }
        if (previous != null) subtitleLoader.cached(previous)?.let { timeline ->
            momentary = true
            showExternal(previous, timeline, automatic = true)
            emitTracks()
            return true
        }
        val device = Util.getSystemLanguageCodes().toList()
        class Entry(val group: Tracks.Group, val index: Int)
        val entries = current.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { group ->
            (0 until group.length).filter { group.isTrackSupported(it) }.map { Entry(group, it) } }
        // The language being spoken comes last: English text for English speech beats nothing.
        val audio = current.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.firstNotNullOfOrNull { group ->
            (0 until group.length).firstOrNull { group.isTrackSelected(it) }?.let { group.getTrackFormat(it).language }
        }
        val embedded = skipBackEmbeddedChoice(
            entries.map { describe(it.group.getTrackFormat(it.index), TrackKind.TEXT) }, preferred, device, audio,
            previousIndex = entries.indexOfFirst { it.group.getTrackFormat(it.index) == rewindEmbedded })
        if (embedded != null) {
            // Only the text selection changes (the text renderer is already on for forced tracks): no re-prepare,
            // picture and sound carry on.
            val entry = entries[embedded]
            current.trackSelectionParameters = current.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).setIgnoredTextSelectionFlags(0)
                .setOverrideForType(TrackSelectionOverride(entry.group.mediaTrackGroup, entry.index)).build()
            momentary = true
            emitTracks()
            return true
        }
        val subtitle = skipBackExternalChoice(external, preferred, device, audio) ?: return false
        momentary = true
        loadExternal(subtitle, automatic = true, onMomentaryFailure = ended)
        val token = generation
        momentaryJob = scope.launch {
            delay(SkipBackSubtitles.LOAD_LIMIT_MS)
            // Too slow to help with the line the viewer missed: give up quietly, but let the download finish into the
            // loader's cache, so the next skip back can show it at once.
            if (generation == token && momentary && externalLoading == subtitle.id) { endSubtitlesForAMoment(keepLoading = true); ended() }
        }
        return true
    }
    override fun endSubtitlesForAMoment() = endSubtitlesForAMoment(keepLoading = false)
    private fun endSubtitlesForAMoment(keepLoading: Boolean) {
        if (!momentary) return
        endMomentaryTracking()
        if (options.subtitlesEnabled) return
        // Ending the moment is not a choice of the viewer's: a standing "subtitle unavailable" warning stays.
        if (keepLoading) detachExternalLoad() else clearExternal(keepWarning = true)
        player?.let { current -> current.trackSelectionParameters = current.trackSelectionParameters.buildUpon()
            .subtitlesOff().build() }
        emitTracks()
    }
    override fun resumeSubtitleSelection() {
        // applyOptions will re-enable text and consider matching addon results, including ones still arriving.
        manualTextChoice = false
        autoExternalTried.clear()
        autoTorrentFailed = false
    }
    override fun selectSubtitleAutomatically() {
        manualTextChoice = true
        endMomentaryTracking()
        clearExternal()
        val current = player
        if (current != null) {
            current.trackSelectionParameters = current.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setIgnoredTextSelectionFlags(0).build()
        }
        emitTracks()
    }
    override fun addSubtitles(tracks: List<ExternalSubtitle>) {
        external = mergeAddonSubtitles(external, tracks, ranked = false)
        emitTracks()
        maybeAutoSelectExternal()
    }
    override fun rankSubtitles(tracks: List<ExternalSubtitle>) {
        external = mergeAddonSubtitles(external, tracks, ranked = true)
        emitTracks()
        if (!hashChecked && options.subtitlesEnabled) {
            // A choice still loading counts: a slow first load can still be replaced by the hash-matched one.
            val loading = externalLoading != null
            val active = if (loading) loadingEntry else activeEntry
            val upgrade = hashUpgrade(tracks, active, if (loading) loadingAutomatic else activeAutomatic, manualTextChoice,
                subtitleDelayMs, normalizePlaybackLanguage(options.preferredSubtitleLanguage))
            if (upgrade != null || addonAnswered(tracks, active)) hashChecked = true
            if (upgrade != null) { loadExternal(upgrade, automatic = true); return }
        }
        maybeAutoSelectExternal()
    }
    override fun seekPreviewSource(): SeekPreviewSource? {
        val current = player ?: return null
        if (!timelineReady || session != null || current.isCurrentMediaItemLive || !current.isCurrentMediaItemSeekable) return null
        localPreview?.let { return SeekPreviewSource(context, it) }
        if (rangeIgnored || directContainer != StreamContainer.PROGRESSIVE) return null
        return SeekPreviewSource(context, null, directClient ?: return null, directUrl ?: return null)
    }

    /**
     * Chapter marks of a progressive HTTP(S) file with working Range: a few small background ranges (see [httpChapters]).
     * Torrents are left out (no chapter read may compete with or force pieces) and so are servers that ignore Range
     * (that would mean downloading the file again).
     */
    override suspend fun readChapters(durationMs: Long): List<Chapter>? {
        val token = generation
        val current = player ?: return null
        if (!timelineReady) return null
        val client = directClient ?: return emptyList()
        val url = directUrl ?: return emptyList()
        if (session != null || rangeIgnored || directContainer != StreamContainer.PROGRESSIVE ||
            current.isCurrentMediaItemLive || !current.isCurrentMediaItemSeekable) return emptyList()
        val found = httpChapters(client, url, durationMs, listOfNotNull(Locale.getDefault().toLanguageTag(), runCatching { Locale.getDefault().isO3Language }.getOrNull()))
        return if (generation == token) found else null
    }
    /** OpenSubtitles hash of the playing file: two 64 KiB ranges, or the torrent's head and tail pieces. */
    override suspend fun videoIdentity(): VideoIdentity? {
        val token = generation
        val current = player ?: return null
        if (!timelineReady || current.isCurrentMediaItemLive || current.duration == C.TIME_UNSET) return null
        val reader = session
        val selection = torrentSelection
        val client = directClient
        val url = directUrl
        val identity = try {
            when {
                // Time paused does not count: a paused torrent reads nothing, not even pieces on disk.
                reader != null && selection != null -> withUnpausedTimeoutOrNull(120_000, reader.pausedFlow()) {
                    torrentVideoIdentity({ file, start, length -> reader.readBackground(file, start, length) }, selection.file)
                }
                // An unseekable progressive file almost always means a server without Range support.
                client != null && url != null && directContainer == StreamContainer.PROGRESSIVE && current.isCurrentMediaItemSeekable ->
                    httpVideoIdentity(client, url, directSizeHint, directFilename)
                else -> null
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        return identity?.takeIf { generation == token }
    }
    override fun selectSubtitle(trackId: String?) {
        manualTextChoice = true
        endMomentaryTracking()
        if (trackId == null) {
            clearExternal()
            player?.let { current -> current.trackSelectionParameters = current.trackSelectionParameters.buildUpon()
                .subtitlesOff().build() }
            emitTracks()
            return
        }
        if (!trackId.startsWith("external:")) {
            clearExternal()
            select(C.TRACK_TYPE_TEXT, trackId)
            emitTracks()
            return
        }
        val subtitle = external.firstOrNull { it.id == trackId.removePrefix("external:") } ?: return
        if (externalActive == subtitle.id || externalLoading == subtitle.id) return
        loadExternal(subtitle, automatic = false)
    }
    override fun setSubtitleDelay(delayMs: Long) {
        val previous = subtitleDelayMs
        subtitleDelayMs = delayMs.coerceIn(-MAX_SUBTITLE_DELAY_MS, MAX_SUBTITLE_DELAY_MS)
        overlay.setDelayMs(subtitleDelayMs)
        if (subtitleDelayMs != previous) {
            val delayUs = subtitleDelayMs * 1_000
            val current = player
            // A playback-thread message also schedules a render pass when paused. Media3 can ignore
            // a seek to the current millisecond, leaving the old line on screen.
            if (current == null) embeddedSubtitleDelay.delayUs = delayUs
            else current.createMessage { _, _ -> embeddedSubtitleDelay.delayUs = delayUs }.send()
        }
        events?.invoke(EngineEvent.SubtitleStatus(externalLoading != null, subtitleDelayMs))
    }

    override fun setSoundDelay(delayMs: Long) { soundDelay.delayUs = clampSoundDelayMs(delayMs) * 1_000 }

    /** Load a Kleer-rendered subtitle; the previous choice stays visible until the new one is ready. */
    private fun loadExternal(subtitle: ExternalSubtitle, automatic: Boolean, onMomentaryFailure: (() -> Unit)? = null) {
        val token = generation
        externalJob?.cancel()
        externalLoading = subtitle.id
        loadingEntry = subtitle
        loadingAutomatic = automatic
        // Subtitles shown for a moment after a skip back are not a new choice: a standing warning stays.
        if (subtitleFailed && onMomentaryFailure == null) { subtitleFailed = false; updateWarnings() }
        emitTracks()
        events?.invoke(EngineEvent.SubtitleStatus(true, subtitleDelayMs))
        // A file inside the torrent is read from the swarm in the background, never fetched by URL. An automatic
        // choice gives up sooner so a slow swarm cannot hold back a ready addon subtitle for long.
        val local = torrentSubtitleFiles[subtitle.id]?.let { file ->
            session?.let { reader -> torrentSubtitleBytes(startupGate, file, { f, start, length -> reader.readBackground(f, start, length) },
                if (automatic) AUTOMATIC_TORRENT_SUBTITLE_TIMEOUT_MS else TORRENT_SUBTITLE_TIMEOUT_MS, reader.pausedFlow()) }
        }
        // A torrent read waits for the replaced torrent read to give its background-read slot back.
        externalJob = subtitleLoads.launch(torrentRead = local != null) {
            val loaded = try { subtitleLoader.load(subtitle, local) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            if (generation != token || externalLoading != subtitle.id) return@launch
            externalLoading = null
            externalJob = null
            if (loaded != null) {
                showExternal(subtitle, loaded, automatic)
            } else if (onMomentaryFailure != null && momentary && !options.subtitlesEnabled) {
                // Nothing was shown. The timeout only handles loads that are still pending.
                endMomentaryTracking()
                onMomentaryFailure()
            } else if (automatic) {
                // Try another subtitle in the same language before giving up quietly.
                if (subtitle.tier == SubtitleTier.TORRENT) autoTorrentFailed = true
                if (generation == token) maybeAutoSelectExternal()
            } else {
                subtitleFailed = true
                updateWarnings()
            }
            if (generation != token) return@launch
            emitTracks()
            events?.invoke(EngineEvent.SubtitleStatus(externalLoading != null, subtitleDelayMs))
        }
    }

    private fun showExternal(subtitle: ExternalSubtitle, timeline: CueTimeline<Cue>, automatic: Boolean) {
        externalActive = subtitle.id
        activeEntry = subtitle
        activeAutomatic = automatic
        overlay.setDelayMs(subtitleDelayMs)
        overlay.show(timeline)
        player?.let { current -> current.trackSelectionParameters = current.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build() }
    }

    /**
     * Stop waiting for a subtitle that is still loading without cancelling the download: it finishes into the loader's
     * cache and is then dropped (it is no longer the one loading). Nothing else changes, warnings included.
     */
    private fun detachExternalLoad() {
        detachedLoad?.cancel()
        detachedLoad = externalJob
        externalJob = null
        val wasLoading = externalLoading != null
        externalLoading = null
        loadingEntry = null
        if (wasLoading) events?.invoke(EngineEvent.SubtitleStatus(false, subtitleDelayMs))
    }

    private fun clearExternal(keepWarning: Boolean = false) {
        externalJob?.cancel(); externalJob = null
        val wasLoading = externalLoading != null
        externalLoading = null
        externalActive = null
        activeEntry = null; loadingEntry = null
        overlay.clear()
        if (subtitleFailed && !keepWarning) { subtitleFailed = false; updateWarnings() }
        if (wasLoading) events?.invoke(EngineEvent.SubtitleStatus(false, subtitleDelayMs))
    }

    /**
     * With a remembered subtitle language and no embedded track in it, show a matching source or addon
     * subtitle automatically. Manual choices always win for the rest of this playback.
     */
    private fun maybeAutoSelectExternal() {
        if (manualTextChoice || !options.subtitlesEnabled || externalActive != null || externalLoading != null) return
        val preferred = normalizePlaybackLanguage(options.preferredSubtitleLanguage) ?: return
        val current = player ?: return
        val tracks = current.currentTracks
        if (tracks.isEmpty) return
        // A forced-only track (signs, foreign dialogue) is not a full subtitle in that language.
        val embeddedMatch = tracks.groups.any { group -> group.type == C.TRACK_TYPE_TEXT &&
            (0 until group.length).any { index -> val format = group.getTrackFormat(index)
                group.isTrackSupported(index) && sameLanguage(format.language, preferred) &&
                    format.selectionFlags and C.SELECTION_FLAG_FORCED == 0 } }
        if (embeddedMatch) return
        val candidate = automaticExternalCandidate(external, preferred, autoExternalTried, autoTorrentFailed) ?: return
        autoExternalTried += candidate.id
        loadExternal(candidate, automatic = true)
    }

    /**
     * Text subtitle files shipped with the release, matched to the selected video (torrentSubtitleCandidates).
     * Matched off the main thread: large packs and the first language-name lookup must not delay start-up.
     */
    private fun addTorrentSubtitles(token: Long, selection: TorrentSelection, episode: Pair<Int, Int>?) {
        // A huge subpack is trimmed per language; the remembered and device languages are never what is cut.
        val languages = listOfNotNull(normalizePlaybackLanguage(options.preferredSubtitleLanguage), Locale.getDefault().language)
        scope.launch {
            val found = try { withContext(Dispatchers.Default) { torrentSubtitleCandidates(selection.layout, selection.file, episode, languages) } }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { emptyList() }
            if (generation != token || found.isEmpty()) return@launch
            torrentSubtitleFiles = found.associate { "torrent:${it.file.index}" to it.file }
            // Content-addressed: the same file of the same torrent may reuse a cached parse across retries.
            external = (external + found.map { candidate -> ExternalSubtitle("torrent:${candidate.file.index}", candidate.language ?: "und",
                "kleer-torrent:${selection.canonicalInfoHash}/${candidate.file.index}", candidate.forced, candidate.hearingImpaired,
                candidate.name) }).distinctBy { it.url }
            emitTracks()
            maybeAutoSelectExternal()
        }
    }

    override fun release() { clearResources(detachOutput = true) }
    private fun clearResources(detachOutput: Boolean) {
        val retainedPosition = positionMs
        generation++ // Invalidate every native/Media3 callback before releasing resources.
        events = null
        preparation.seekTo(retainedPosition)
        preparation.release()
        session = null
        sourceStates.close()
        sourceProgress.close()
        probeJob?.cancel(); probeJob = null
        network.stop()
        recoveryJob?.cancel(); recoveryJob = null
        externalJob?.cancel(); externalJob = null; detachedLoad?.cancel(); detachedLoad = null; subtitleLoads.reset()
        val prior = player
        val priorControls = sessionControls
        sessionControls = null
        player = null
        timelineReady = false
        frameRate.clear(prior)
        startHeld = false; heldPauseHidden = false
        output?.player = null
        overlay.clear()
        if (detachOutput) { output?.let(overlay::detach); output?.let(placement::detach); frameRate.release(prior); output = null }
        if (prior != null) {
            onPlayer(null) // Detach the MediaSession before its engine-owned player is released.
            if (priorControls != null) priorControls.release() else prior.release()
        }
        external = emptyList()
        audioChosen = false
        boosting = false
        recovery = RecoveryBudget(); hasPlayed = false; videoDecoderName = null; audioDecoderName = null; droppedVideoFrames = 0; recovering = false; startResolved = false; localPreview = null; directUrl = null; liveReconnects = 0; lastLiveReconnectMs = 0L
        externalActive = null; externalLoading = null; subtitleDelayMs = 0; embeddedSubtitleDelay.delayUs = 0; soundDelay.delayUs = 0; manualTextChoice = false
        momentary = false; momentaryJob?.cancel(); momentaryJob = null
        rewindEmbedded = null; rewindExternal = null
        activeEntry = null; loadingEntry = null; activeAutomatic = false; loadingAutomatic = false; hashChecked = false
        torrentSubtitleFiles = emptyMap(); torrentSelection = null
        startupGate.cancel(); startupGate = CompletableDeferred()
        noRangeCache?.let { cache -> noRangeKey?.let { NoRangeCacheShelf.shared.retain(it, cache) } ?: cache.close() }
        noRangeCache = null; noRangeKey = null
        directClient = null; directContainer = null; directSizeHint = null; directFilename = null
        autoExternalTried = mutableSetOf(); autoTorrentFailed = false; subtitleFailed = false; warnings = emptyList(); videoOverride = null; rangeIgnored = false
        metadata = null
    }
    private companion object {
        /** Reconnects after a progressive live stream "ends" (server drop), per playback. */
        const val MAX_LIVE_RECONNECTS = 5
        const val LIVE_RECONNECT_WINDOW_MS = 5 * 60_000L
        val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val subtitleLoader by lazy { ExternalSubtitleLoader(subtitleHttpClient) }
    }
}

/** A paused torrent issues no reads, so background-read timeouts count only the time it is not paused. */
private fun TorrentSession.pausedFlow(): Flow<Boolean> = state.map { it == TorrentSessionState.Paused }

/** False for a web page or JSON error served instead of a progressive media file. */
internal fun isPlayableProgressiveType(type: String?): Boolean {
    val mime = type?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) ?: return true
    return mime != "text/html" && mime != "application/json" && mime != "application/xhtml+xml"
}

/** "tt0903747:2:5" → season 2, episode 5. Only IMDb-style series ids carry a season. */
internal fun episodeOf(videoId: String): Pair<Int, Int>? {
    val parts = videoId.split(':')
    if (parts.size != 3 || !parts[0].startsWith("tt")) return null
    val season = parts[1].toIntOrNull()?.takeIf { it in 0..999 } ?: return null
    val episode = parts[2].toIntOrNull()?.takeIf { it in 1..9_999 } ?: return null
    return season to episode
}

/** Progressive live (MPEG-TS over HTTP, internet radio): the server closing the stream is a disconnect, not an end. */
private val progressiveLiveContainers = setOf("video/mp2t", "audio/mpeg", "audio/aac", "audio/mp4a-latm", "audio/ogg",
    "audio/opus", "audio/flac", "video/x-flv", "audio/ac3", "audio/eac3")

@androidx.annotation.OptIn(UnstableApi::class)
private fun isProgressiveLive(player: ExoPlayer, url: String?): Boolean {
    val timeline = player.currentTimeline
    val index = player.currentMediaItemIndex
    if (timeline.isEmpty || index !in 0 until timeline.windowCount) return false
    val window = timeline.getWindow(index, Timeline.Window())
    if (!window.isLive() || window.isSeekable || window.isDynamic) return false
    val container = (player.videoFormat ?: player.audioFormat)?.containerMimeType?.lowercase(Locale.ROOT)
    if (container !in progressiveLiveContainers) return false
    // A chunked on-demand transcode also has no length; only treat video as live when the address
    // says so (Xtream-style /live/ paths), so a finished file is not replayed from the start.
    if (player.videoFormat == null) return true
    val lower = url?.lowercase(Locale.ROOT) ?: return false
    return "/live/" in lower || "live=" in lower || "/channel" in lower
}

@androidx.annotation.OptIn(UnstableApi::class)
private fun hasIcyHeaders(format: Format?): Boolean {
    val metadata = format?.metadata ?: return false
    return (0 until metadata.length()).any { metadata.get(it) is androidx.media3.extractor.metadata.icy.IcyHeaders }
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
