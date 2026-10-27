package app.kleer.playback

import android.content.Context
import android.graphics.Color
import android.net.Uri
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import app.kleer.core.ImportedSource
import app.kleer.playback.torrent.*
import java.util.UUID
import java.io.File
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient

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
    private val subtitleConfigurationPrefix = "kleer-subtitle-${UUID.randomUUID()}:"
    private var subtitleConfigurationIds = emptyMap<String, String>()
    private var events: ((EngineEvent) -> Unit)? = null
    private var pendingSubtitle: String? = null
    private var generation = 0L
    private var timelineReady = false
    private var session: TorrentSession? = null
    /** Read on the playback thread: decode Dolby Vision as its base layer after a native decoder failed. */
    @Volatile private var dolbyVisionBaseLayerOnly = false
    private val sourceStates = PlaybackSourceObserver(scope)
    private val preparation = PlaybackPreparation<TorrentSession, TorrentSelection>(scope, { it.cancel() }, { it.close() })
    private val displayRate = DisplayRateMatcher()
    override val progressReady get() = timelineReady && player != null
    override val positionMs get() = if (progressReady) player!!.currentPosition.coerceAtLeast(0) else preparation.positionMs
    override val bufferedPositionMs get() = if (progressReady) player!!.bufferedPosition.coerceAtLeast(0) else preparation.positionMs
    override val durationMs get() = if (progressReady) player!!.duration.takeIf { it != C.TIME_UNSET }?.coerceAtLeast(0) ?: 0L else 0L

    override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
        clearResources(detachOutput = false)
        val token = generation
        // Media3's default logger may print nested transport URLs. Only typed errors leave this boundary.
        androidx.media3.common.util.Log.setLogLevel(androidx.media3.common.util.Log.LOG_LEVEL_OFF)
        external = request.subtitles.distinctBy { it.url }
        events = listener
        preparation.reset(request.resumeMs, request.playWhenReady)
        options = request.options
        applyVideoFit()
        applySubtitleAppearance()
        val payload = request.selection.stream.payload
        try {
            if (request.selection.importedMedia != null || classifyStream(request.selection.stream) == PlaybackSourceKind.TORRENT) {
                val imported = request.selection.importedMedia
                val source = when (val origin = imported?.source) {
                    is ImportedSource.Magnet -> TorrentSource.magnet(origin.uri, imported.fileIndex)
                    is ImportedSource.Torrent -> TorrentSource.localTorrent(origin.bytes(), imported.fileIndex)
                    null -> TorrentSource.fromDescriptor(request.selection.stream)
                }
                listener(EngineEvent.SourceStatus(TorrentPlaybackStatus.FINDING_PEERS))
                if (generation != token) return
                preparation.start(request.resumeMs,
                    acquire = { openTorrent(context.cacheDir, source) },
                    opened = { captured ->
                        if (generation != token) throw CancellationException()
                        session = captured
                        if (!preparation.playWhenReady) captured.pause()
                        sourceStates.observe(captured.state) { state ->
                            if (generation == token && session === captured) onSourceState(state, token)
                        }
                    },
                    resolve = { captured -> captured.awaitReady() },
                    ready = { captured, selection ->
                        if (generation != token || session !== captured) throw CancellationException()
                        if (imported != null && (selection.canonicalInfoHash != imported.infoHash || selection.file.index != imported.fileIndex)) {
                            throw TorrentSessionException(TorrentSessionFailure.INVALID_FILE)
                        }
                        val privateUri = Uri.parse("kleer-torrent://playback/${UUID.randomUUID()}")
                        val http = OkHttpDataSource.Factory(subtitleClient).setUserAgent("Kleer/0.1")
                        val data = PrivateTorrentDataSource.Factory(privateUri, TorrentDataSource.Factory(selection.layout, selection.file, captured), http)
                        createPlayer(token, privateUri, data, null)
                    },
                    failure = { error -> fail(token, torrentFailure(error) ?: PlaybackFailure.TORRENT_NATIVE) },
                    initialPlayWhenReady = request.playWhenReady,
                )
            } else if (classifyStream(request.selection.stream) == PlaybackSourceKind.DIRECT) {
                val url = requireNotNull(payload.text("url"))
                val headers = payload.objectValue("behaviorHints").objectValue("proxyHeaders").objectValue("request")
                    .mapNotNull { (key, value) -> (value as? JsonPrimitive)?.contentOrNull?.let { key to it } }.toMap()
                val data = OkHttpDataSource.Factory(secureClient(url, headers)).setUserAgent("Kleer/0.1")
                createPlayer(token, Uri.parse(url), data, payload.text("mimeType") ?: payload.objectValue("behaviorHints").text("mimeType"))
            } else fail(token, PlaybackFailure.UNSUPPORTED_SOURCE)
        } catch (_: CancellationException) {
            // A reentrant release/replacement invalidated this preparation.
        } catch (error: Exception) {
            fail(token, torrentFailure(error) ?: PlaybackFailure.SOURCE)
        }
    }

    private fun createPlayer(token: Long, uri: Uri, data: DataSource.Factory, mime: String?) {
        if (generation != token) return
        dolbyVisionBaseLayerOnly = DolbyVisionMemory.failed(context)
        val created = ExoPlayer.Builder(context, KleerRenderersFactory(context) { dolbyVisionBaseLayerOnly })
            .setMediaSourceFactory(DefaultMediaSourceFactory(data)).build()
        player = created
        output?.player = created
        created.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        created.setHandleAudioBecomingNoisy(true)
        // Apply before listener installation/registration so default 1x cannot replace pending options.
        created.playbackParameters = PlaybackParameters(options.speed, created.playbackParameters.pitch)
        applyTrackPreferences(created, previous = null)
        if (generation != token || player !== created) return
        val signals = Media3PlaybackSignals({ preparation.playWhenReady }) { requested ->
            if (requested) { preparation.play(); session?.resume() }
            else { preparation.pause(); session?.pause() }
        }
        // The renderer receives the format while the first buffer fills, so the display usually switches before the
        // first frame and the HDMI blank overlaps buffering.
        created.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format,
                decoderReuseEvaluation: DecoderReuseEvaluation?) {
                if (generation == token && player === created) displayRate.match(output, format.frameRate)
            }
        })
        created.addListener(object : Player.Listener {
            private fun active() = generation == token && player === created
            override fun onTimelineChanged(timeline: Timeline, reason: Int) { if (active()) updateTimeline(created) }
            override fun onAvailableCommandsChanged(availableCommands: Player.Commands) { if (active()) emitCapabilities(created) }
            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                if (!active()) return
                val speed = playbackParameters.speed
                if (speed.isFinite() && speed > 0f) {
                    options = options.copy(speed = speed)
                    events?.invoke(EngineEvent.Parameters(speed))
                }
            }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (!active()) return
                updateTimeline(created)
                if (active()) events?.invoke(EngineEvent.PositionDiscontinuity)
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (!active()) return
                updateTimeline(created)
                if (!active()) return
                val event = signals.stateChanged(playbackState, created.isPlaying, created.playerError != null)
                event?.let { events?.invoke(it) }
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (active()) control { signals.intentChanged(playWhenReady).let { events?.invoke(it) } }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (active() && created.playbackState == Player.STATE_READY) {
                    updateTimeline(created)
                    if (!active()) return
                    events?.invoke(if (isPlaying) EngineEvent.Playing else EngineEvent.Paused)
                }
            }
            override fun onTracksChanged(tracks: Tracks) {
                if (!active()) return
                pendingSubtitle?.let { id -> nativeSubtitle(id)?.let { native -> pendingSubtitle = null; select(C.TRACK_TYPE_TEXT, native) } }
                emitTracks()
            }
            override fun onPlayerError(error: PlaybackException) {
                if (!active()) return
                if (!dolbyVisionBaseLayerOnly && canRetryOnDolbyVisionBaseLayer(error)) {
                    // Once per source: the player kept its item and position, so this resumes where decoding failed.
                    // Remembered for this firmware, so the next Dolby Vision title starts on its base layer.
                    dolbyVisionBaseLayerOnly = true
                    DolbyVisionMemory.markFailed(context)
                    created.prepare()
                    return
                }
                val torrent = torrentFailure(error)
                var cause: Throwable? = error
                var expired = false
                while (cause != null) {
                    if (cause is HttpDataSource.InvalidResponseCodeException && cause.responseCode in listOf(401, 403, 410)) expired = true
                    cause = cause.cause
                }
                fail(token, torrent ?: when {
                    expired -> PlaybackFailure.EXPIRED
                    error.errorCode in 4000..4999 && (error as? ExoPlaybackException)?.rendererFormat?.sampleMimeType ==
                        MimeTypes.VIDEO_DOLBY_VISION -> PlaybackFailure.DOLBY_VISION
                    error.errorCode in 4000..4999 -> PlaybackFailure.CODEC
                    error.errorCode in 2000..2999 -> PlaybackFailure.NETWORK
                    else -> PlaybackFailure.SOURCE
                })
            }
        })
        val absoluteSeek = sessionSeekTo
        val relativeSeek = sessionSeekBy
        sessionControls = PlaybackSessionPlayer(created, seekStepMs,
            active = { generation == token && player === created }, seekTo = absoluteSeek, seekBy = relativeSeek)
        val item = MediaItem.Builder().setUri(uri).setMediaId("kleer-current")
            .setMediaMetadata(MediaMetadata.Builder().setTitle("Kleer playback").build())
            .setSubtitleConfigurations(subtitleConfigurations())
        mime?.let(item::setMimeType)
        events?.invoke(EngineEvent.Parameters(created.playbackParameters.speed))
        if (generation != token || player !== created) return
        emitCapabilities(created)
        if (generation != token || player !== created) return
        onPlayer(created)
        if (generation != token || player !== created) return
        created.setMediaItem(item.build(), preparation.positionMs)
        if (generation != token || player !== created) return
        created.prepare()
        if (generation == token && player === created) created.playWhenReady = preparation.playWhenReady
    }

    private fun updateTimeline(created: ExoPlayer) {
        if (created.playbackState == Player.STATE_READY && !created.currentTimeline.isEmpty &&
            !created.currentTimeline.getWindow(created.currentMediaItemIndex, Timeline.Window()).isPlaceholder) timelineReady = true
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
        events?.invoke(EngineEvent.Capabilities(created.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH), seekability))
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
        preparation.release() // Settle blocked readers now; keep trusted player progress for callback.
        session = null
        try { callback?.invoke(EngineEvent.Failed(failure)) }
        finally { if (generation == failedGeneration) clearResources(detachOutput = false) }
    }
    private fun subtitleConfigurations(): List<MediaItem.SubtitleConfiguration> {
        val ids = mutableMapOf<String, String>()
        val configurations = external.mapIndexedNotNull { index, subtitle ->
            if (!subtitle.url.startsWith("https://") && !subtitle.url.startsWith("http://")) return@mapIndexedNotNull null
            val mime = when (Uri.parse(subtitle.url).path?.substringAfterLast('.')?.lowercase()) {
                "srt" -> MimeTypes.APPLICATION_SUBRIP
                "ass", "ssa" -> MimeTypes.TEXT_SSA
                "ttml", "xml" -> MimeTypes.APPLICATION_TTML
                else -> MimeTypes.TEXT_VTT
            }
            // MergingMediaPeriod prefixes Format IDs with a numeric child index. Own the
            // remainder so matching cannot confuse an embedded ID with an addon subtitle ID.
            val configurationId = "$subtitleConfigurationPrefix$generation:$index"
            ids[configurationId] = subtitle.id
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(subtitle.url)).setId(configurationId).setLanguage(subtitle.language)
                .setMimeType(mime).setLabel(subtitle.language).build()
        }
        subtitleConfigurationIds = ids
        return configurations
    }
    private fun externalSubtitleId(format: Format): String? = matchExternalSubtitleId(format.id, subtitleConfigurationIds)
    private fun nativeSubtitle(id: String): String? {
        player?.currentTracks?.groups.orEmpty().forEachIndexed { groupIndex, group ->
            if (group.type == C.TRACK_TYPE_TEXT) for (index in 0 until group.length) {
                if (externalSubtitleId(group.getTrackFormat(index)) == id) return "$groupIndex:$index"
            }
        }
        return null
    }
    private fun emitTracks() {
        val externalChoices = external.map { subtitle ->
            val selected = player?.currentTracks?.groups.orEmpty().any { group ->
                group.type == C.TRACK_TYPE_TEXT && (0 until group.length).any { externalSubtitleId(group.getTrackFormat(it)) == subtitle.id && group.isTrackSelected(it) }
            }
            PlaybackTrack("external:${subtitle.id}", subtitle.language, selected, normalizePlaybackLanguage(subtitle.language))
        }
        events?.invoke(EngineEvent.Tracks(trackList(C.TRACK_TYPE_AUDIO), trackList(C.TRACK_TYPE_TEXT) + externalChoices))
    }
    private fun trackList(type: Int): List<PlaybackTrack> = player?.currentTracks?.groups.orEmpty().flatMapIndexed { groupIndex, group ->
        if (group.type != type) emptyList() else (0 until group.length).filter { group.isTrackSupported(it) }
            .filter { type != C.TRACK_TYPE_TEXT || externalSubtitleId(group.getTrackFormat(it)) == null }.map { index ->
                val format = group.getTrackFormat(index)
                PlaybackTrack("$groupIndex:$index", format.label ?: format.language ?: "Track ${index + 1}", group.isTrackSelected(index),
                    normalizePlaybackLanguage(format.language))
            }
    }
    private fun select(type: Int, id: String?) {
        val player = player ?: return
        val builder = player.trackSelectionParameters.buildUpon().clearOverridesOfType(type).setTrackTypeDisabled(type, id == null)
        if (id != null) {
            val parts = id.split(':').mapNotNull(String::toIntOrNull)
            val group = parts.getOrNull(0)?.let { player.currentTracks.groups.getOrNull(it) } ?: return
            val index = parts.getOrNull(1) ?: return
            if (group.type != type || index !in 0 until group.length) return
            builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
        }
        player.trackSelectionParameters = builder.build()
    }
    private fun applyVideoFit() {
        output?.resizeMode = when (options.videoFit) {
            VideoFit.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            VideoFit.CROP -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            VideoFit.STRETCH -> AspectRatioFrameLayout.RESIZE_MODE_FILL
        }
    }
    private fun applySubtitleAppearance() {
        val subtitles = output?.subtitleView ?: return
        subtitles.setApplyEmbeddedStyles(options.subtitleStyle == SubtitleStyle.SYSTEM)
        subtitles.setApplyEmbeddedFontSizes(options.subtitleSize == SubtitleSize.SYSTEM)
        when (options.subtitleSize) {
            SubtitleSize.SYSTEM -> subtitles.setUserDefaultTextSize()
            SubtitleSize.SMALL -> subtitles.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * 0.8f)
            SubtitleSize.MEDIUM -> subtitles.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION)
            SubtitleSize.LARGE -> subtitles.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * 1.3f)
        }
        when (options.subtitleStyle) {
            SubtitleStyle.SYSTEM -> subtitles.setUserDefaultStyle()
            SubtitleStyle.OUTLINED -> subtitles.setStyle(CaptionStyleCompat(Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null))
            SubtitleStyle.HIGH_CONTRAST -> subtitles.setStyle(CaptionStyleCompat(Color.WHITE, Color.BLACK, Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_NONE, Color.BLACK, null))
        }
    }
    private fun applyTrackPreferences(current: ExoPlayer, previous: PlaybackOptions?) {
        val audio = normalizePlaybackLanguage(options.preferredAudioLanguage)
        val text = normalizePlaybackLanguage(options.preferredSubtitleLanguage)
        val audioChanged = previous == null || normalizePlaybackLanguage(previous.preferredAudioLanguage) != audio
        val textChanged = previous == null || normalizePlaybackLanguage(previous.preferredSubtitleLanguage) != text ||
            previous.subtitlesEnabled != options.subtitlesEnabled
        if (!audioChanged && !textChanged) return
        val builder = current.trackSelectionParameters.buildUpon()
        if (audioChanged) builder.clearOverridesOfType(C.TRACK_TYPE_AUDIO).setPreferredAudioLanguage(audio)
        if (textChanged) {
            pendingSubtitle = null
            builder.clearOverridesOfType(C.TRACK_TYPE_TEXT).setPreferredTextLanguage(text)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !options.subtitlesEnabled)
        }
        current.trackSelectionParameters = builder.build()
    }
    override fun applyOptions(options: PlaybackOptions) = control {
        val previous = this.options
        this.options = options
        applyVideoFit()
        applySubtitleAppearance()
        val current = player
        if (current != null) {
            // Unrelated preferences must not erase a manual track or pending external selection.
            applyTrackPreferences(current, previous)
            if (current.playbackParameters.speed != options.speed) {
                current.playbackParameters = PlaybackParameters(options.speed, current.playbackParameters.pitch)
            }
        }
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
        if (output !== view) output?.player = null
        output = view; view.player = player; view.useController = false
        applyVideoFit()
        applySubtitleAppearance()
        player?.videoFormat?.let { displayRate.match(view, it.frameRate) }
    }
    fun detachVideo(view: PlayerView) {
        view.player = null
        if (output === view) { output = null; displayRate.restore() }
    }
    override fun play() = control { preparation.play(); session?.resume(); player?.play() }
    override fun pause() = control { preparation.pause(); session?.pause(); player?.pause() }
    override fun seekTo(positionMs: Long) = control { preparation.seekTo(positionMs); player?.seekTo(preparation.positionMs) }
    private inline fun control(action: () -> Unit) {
        val token = generation
        try { action() } catch (error: Exception) { fail(token, torrentFailure(error) ?: PlaybackFailure.SOURCE) }
    }
    override fun selectAudio(trackId: String) { select(C.TRACK_TYPE_AUDIO, trackId) }
    override fun selectAudioAutomatically() {
        val current = player ?: return
        current.trackSelectionParameters = current.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO).build()
    }
    override fun selectSubtitleAutomatically() {
        pendingSubtitle = null
        val current = player ?: return
        current.trackSelectionParameters = current.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT).build()
    }
    override fun addSubtitles(tracks: List<ExternalSubtitle>) {
        external = (external + tracks).distinctBy { it.url }
        emitTracks()
    }
    override fun selectSubtitle(trackId: String?) {
        pendingSubtitle = null
        if (trackId?.startsWith("external:") != true) { select(C.TRACK_TYPE_TEXT, trackId); return }
        val id = trackId.removePrefix("external:")
        if (external.none { it.id == id }) return
        nativeSubtitle(id)?.let { select(C.TRACK_TYPE_TEXT, it); return }
        val active = player ?: return
        val item = active.currentMediaItem ?: return
        val position = positionMs
        preparation.seekTo(position)
        timelineReady = false
        val shouldPlay = active.playWhenReady
        // Late addon discovery only exposes choices. Reload occurs on explicit subtitle selection.
        pendingSubtitle = id
        active.trackSelectionParameters = active.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
        active.setMediaItem(item.buildUpon().setSubtitleConfigurations(subtitleConfigurations()).build(), position)
        active.prepare()
        active.playWhenReady = shouldPlay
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
        val prior = player
        val priorControls = sessionControls
        sessionControls = null
        player = null
        timelineReady = false
        output?.player = null
        // A source replaced in place keeps the display mode, so the next episode at the same rate does not blank again.
        if (detachOutput) { output = null; displayRate.restore() }
        if (prior != null) {
            onPlayer(null) // Detach the MediaSession before its engine-owned player is released.
            if (priorControls != null) priorControls.release() else prior.release()
        }
        external = emptyList(); subtitleConfigurationIds = emptyMap(); pendingSubtitle = null
    }
    private companion object {
        val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val subtitleClient = OkHttpClient.Builder().followRedirects(true).followSslRedirects(false).build()
    }
}

private val mergedSubtitleIdPrefix = Regex("^(?:[0-9]+:)+")

/** Only Media3's numeric merge prefixes may precede an ID owned by this preparation. */
internal fun matchExternalSubtitleId(formatId: String?, configurationIds: Map<String, String>): String? {
    if (formatId == null) return null
    return configurationIds[formatId.replaceFirst(mergedSubtitleIdPrefix, "")]
}

internal fun torrentFailure(error: Throwable): PlaybackFailure? {
    var cause: Throwable? = error
    while (cause != null) {
        when (cause) {
            is TorrentSessionException -> return when (cause.failure) {
                TorrentSessionFailure.STORAGE -> PlaybackFailure.TORRENT_STORAGE
                TorrentSessionFailure.INVALID_FILE, TorrentSessionFailure.INVALID_SOURCE -> PlaybackFailure.TORRENT_FILE
                TorrentSessionFailure.RELEASE -> PlaybackFailure.TORRENT_RELEASE
                else -> PlaybackFailure.TORRENT_NATIVE
            }
            is TorrentReadException -> return when (cause.failure) {
                TorrentReadFailure.INVALID_FILE, TorrentReadFailure.INVALID_LAYOUT, TorrentReadFailure.NO_VIDEO,
                TorrentReadFailure.INVALID_RANGE, TorrentReadFailure.PIECE_TOO_LARGE -> PlaybackFailure.TORRENT_FILE
                else -> PlaybackFailure.TORRENT_NATIVE
            }
        }
        cause = cause.cause
    }
    return null
}
