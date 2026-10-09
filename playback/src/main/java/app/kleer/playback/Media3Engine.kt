package app.kleer.playback

import android.content.Context
import android.net.Uri
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import kotlinx.serialization.json.*

@androidx.annotation.OptIn(UnstableApi::class)
class Media3Engine(context: Context, private val onPlayer: (ExoPlayer?) -> Unit = {}) : PlaybackEngine {
    private val context = context.applicationContext
    private var player: ExoPlayer? = null
    private var output: PlayerView? = null
    private var external = emptyList<ExternalSubtitle>()
    private var events: ((EngineEvent) -> Unit)? = null
    private var pendingSubtitle: String? = null
    override val positionMs get() = player?.currentPosition ?: 0L
    override val durationMs get() = (player?.duration ?: 0L).coerceAtLeast(0)
    override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) {
        release()
        // Media3's default error logger may print nested transport URLs. Only typed errors leave this boundary.
        androidx.media3.common.util.Log.setLogLevel(androidx.media3.common.util.Log.LOG_LEVEL_OFF)
        external = request.subtitles.distinctBy { it.url }
        events = listener
        val payload = request.selection.stream.payload
        val url = requireNotNull(payload.text("url"))
        val headers = payload.objectValue("behaviorHints").objectValue("proxyHeaders").objectValue("request")
            .mapNotNull { (key, value) -> (value as? JsonPrimitive)?.contentOrNull?.let { key to it } }.toMap()
        val data = OkHttpDataSource.Factory(secureClient(url, headers)).setUserAgent("Kleer/0.1")
        val created = ExoPlayer.Builder(context).setMediaSourceFactory(DefaultMediaSourceFactory(data)).build()
        player = created
        created.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        created.setHandleAudioBecomingNoisy(true)
        created.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_IDLE -> if (created.playerError == null) listener(EngineEvent.Stopped)
                    Player.STATE_BUFFERING -> listener(EngineEvent.Buffering)
                    Player.STATE_READY -> listener(if (created.isPlaying) EngineEvent.Playing else EngineEvent.Paused)
                    Player.STATE_ENDED -> listener(EngineEvent.Ended)
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (created.playbackState == Player.STATE_READY) listener(if (isPlaying) EngineEvent.Playing else EngineEvent.Paused)
            }
            override fun onTracksChanged(tracks: Tracks) {
                pendingSubtitle?.let { id ->
                    nativeSubtitle(id)?.let { native -> pendingSubtitle = null; select(C.TRACK_TYPE_TEXT, native) }
                }
                emitTracks()
            }
            override fun onPlayerError(error: PlaybackException) {
                var cause: Throwable? = error
                var expired = false
                while (cause != null) {
                    if (cause is HttpDataSource.InvalidResponseCodeException && cause.responseCode in listOf(401, 403, 410)) expired = true
                    cause = cause.cause
                }
                listener(EngineEvent.Failed(when {
                    expired -> PlaybackFailure.EXPIRED
                    error.errorCode in 4000..4999 -> PlaybackFailure.CODEC
                    error.errorCode in 2000..2999 -> PlaybackFailure.NETWORK
                    else -> PlaybackFailure.SOURCE
                }))
            }
        })
        val item = MediaItem.Builder().setUri(Uri.parse(url)).setMediaId("kleer-current")
            .setMediaMetadata(MediaMetadata.Builder().setTitle("Kleer playback").build())
            .setSubtitleConfigurations(subtitleConfigurations())
        // Opaque HLS/DASH endpoints need an explicit descriptor mimeType; no speculative URL preflight.
        (payload.text("mimeType") ?: payload.objectValue("behaviorHints").text("mimeType"))?.let(item::setMimeType)
        onPlayer(created)
        created.setMediaItem(item.build(), request.resumeMs.coerceAtLeast(0))
        created.prepare()
        created.play()
    }
    private fun subtitleConfigurations() = external.filter { it.url.startsWith("https://") || it.url.startsWith("http://") }.map { subtitle ->
        val mime = when (Uri.parse(subtitle.url).path?.substringAfterLast('.')?.lowercase()) {
            "srt" -> MimeTypes.APPLICATION_SUBRIP
            "ass", "ssa" -> MimeTypes.TEXT_SSA
            "ttml", "xml" -> MimeTypes.APPLICATION_TTML
            else -> MimeTypes.TEXT_VTT
        }
        MediaItem.SubtitleConfiguration.Builder(Uri.parse(subtitle.url)).setId(subtitle.id).setLanguage(subtitle.language)
            .setMimeType(mime).setLabel(subtitle.language).build()
    }
    private fun nativeSubtitle(id: String): String? {
        player?.currentTracks?.groups.orEmpty().forEachIndexed { groupIndex, group ->
            if (group.type == C.TRACK_TYPE_TEXT) for (index in 0 until group.length) {
                if (group.getTrackFormat(index).id == id) return "$groupIndex:$index"
            }
        }
        return null
    }
    private fun emitTracks() {
        val externalChoices = external.map { subtitle ->
            val selected = player?.currentTracks?.groups.orEmpty().any { group ->
                group.type == C.TRACK_TYPE_TEXT && (0 until group.length).any { group.getTrackFormat(it).id == subtitle.id && group.isTrackSelected(it) }
            }
            PlaybackTrack("external:${subtitle.id}", subtitle.language, selected)
        }
        events?.invoke(EngineEvent.Tracks(trackList(C.TRACK_TYPE_AUDIO), trackList(C.TRACK_TYPE_TEXT) + externalChoices))
    }
    private fun trackList(type: Int): List<PlaybackTrack> = player?.currentTracks?.groups.orEmpty().flatMapIndexed { groupIndex, group ->
        if (group.type != type) emptyList() else (0 until group.length).filter { group.isTrackSupported(it) }
            .filter { type != C.TRACK_TYPE_TEXT || group.getTrackFormat(it).id !in external.map { sub -> sub.id } }.map { index ->
                val format = group.getTrackFormat(index)
                PlaybackTrack("$groupIndex:$index", format.label ?: format.language ?: "Track ${index + 1}", group.isTrackSelected(index))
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
    fun attachVideo(view: PlayerView) { if (output !== view) output?.player = null; output = view; view.player = player; view.useController = false }
    fun detachVideo(view: PlayerView) { view.player = null; if (output === view) output = null }
    override fun play() { player?.play() }
    override fun pause() { player?.pause() }
    override fun seekTo(positionMs: Long) { player?.seekTo(positionMs) }
    override fun selectAudio(trackId: String) { select(C.TRACK_TYPE_AUDIO, trackId) }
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
        val position = active.currentPosition
        val shouldPlay = active.playWhenReady
        // Late addon discovery only exposes choices. Reload occurs on explicit subtitle selection.
        pendingSubtitle = id
        active.trackSelectionParameters = active.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
        active.setMediaItem(item.buildUpon().setSubtitleConfigurations(subtitleConfigurations()).build(), position)
        active.prepare()
        active.playWhenReady = shouldPlay
    }
    override fun release() {
        output?.player = null; output = null
        player?.let { onPlayer(null); it.release() }
        player = null
        events = null; external = emptyList(); pendingSubtitle = null
    }
}
