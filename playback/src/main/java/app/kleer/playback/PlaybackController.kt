package app.kleer.playback

import app.kleer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.JsonObject

enum class Seekability { UNKNOWN, SEEKABLE, UNSEEKABLE }
enum class PlaybackPhase { IDLE, RESOLVING, BUFFERING, PLAYING, PAUSED, ENDED, FAILED }
/** [retryable] failures offer "Try again", which restarts the same source at the saved position. */
enum class PlaybackFailure(val message: String, val retryable: Boolean = false) {
    UNSUPPORTED_NZB("Usenet playback is not supported in this build."),
    UNSUPPORTED_SOURCE("This source is not supported in this build."),
    MISSING_IDENTITY("Return to the title and choose this episode again."),
    EXPIRED("This link expired or is no longer available. Try again or choose a fresh source.", true),
    NETWORK("The source could not be reached. Check your connection and try again, or choose another source.", true),
    CODEC("This TV can't play this file's video. Choose another source."),
    DOLBY_VISION("This TV can't play this Dolby Vision file. Choose a source without DV or DoVi in its name."),
    CORE_STARTUP("Playback history could not start. Retry this source.", true),
    SOURCE("This source could not be played. Try again or choose another source.", true),
    TORRENT_STORAGE("There is not enough storage for this torrent. Free some space and retry.", true),
    TORRENT_FILE("The selected torrent file is unavailable. Choose another source."),
    TORRENT_NATIVE("This torrent could not be read. Retry or choose another source.", true),
    TORRENT_RELEASE("The previous torrent could not be stopped safely. Restart Kleer before retrying."),
    TORRENT_NO_VIDEO("This torrent has no playable video. Choose another source."),
    CLEARTEXT_BLOCKED("This source uses an unencrypted http:// link, which this build does not allow. Choose another source."),
    FORMAT("This file format can't be played on this device. Choose another source."),
    DISC_FOLDER("This torrent is a Blu-ray disc folder without a single main video file, so Kleer can't tell which clips make up the film. Choose another source, such as a remux."),
    AUDIO_OUTPUT("Audio output could not start. Check your speakers, headphones or receiver and try again.", true),
    PROTECTED("This source is copy-protected and can't be played here. Choose another source."),
    NOT_MEDIA("The link returned a web page instead of video. It may have expired or need signing in. Try again or choose a fresh source.", true),
    HOST_NOT_FOUND("The source's server could not be found. It may be offline or blocked on this network. Choose another source.", true),
    SECURE_CONNECTION("A secure connection to the source failed. Check the device's date and time, or choose another source.", true),
    LIVE_STOPPED("The live stream stopped. Try again or choose another source.", true),
    INSECURE_REDIRECT("This source redirected to an unencrypted http:// address, which Kleer blocks. Choose another source."),
}
enum class PlaybackWarningKind { AUDIO_UNSUPPORTED, VIDEO_UNSUPPORTED, SUBTITLE_UNAVAILABLE, SLOW_SEEKING, SHORT_SOURCE }
/** Non-fatal problems: playback continues, but the user should know why something is missing. */
data class PlaybackWarning(val kind: PlaybackWarningKind, val format: String? = null) {
    val message: String get() = when (kind) {
        PlaybackWarningKind.AUDIO_UNSUPPORTED -> "This device can't play this video's audio" +
            (format?.let { " ($it)" } ?: "") + ". Try another audio track or source."
        PlaybackWarningKind.VIDEO_UNSUPPORTED -> "This device can't display this video" +
            (format?.let { " ($it)" } ?: "") + ". Choose another source."
        PlaybackWarningKind.SUBTITLE_UNAVAILABLE -> "Those subtitles couldn't be loaded. Choose different subtitles."
        PlaybackWarningKind.SLOW_SEEKING -> "This server can't skip ahead in the file, so starting and seeking can take a long time. " +
            "Another source may be faster."
        PlaybackWarningKind.SHORT_SOURCE -> "This source is only a short clip, not the full video, so your saved place is kept. " +
            "Choose another source."
    }
}
/**
 * Display data for system media surfaces (notification, lock screen, TV Now Playing).
 * [expectedDurationMs]: the title's listed runtime when known, so a sample or a provider's placeholder clip can be
 * told apart from the real video ([isShortSource]).
 */
class PlaybackMetadata(val title: String? = null, val subtitle: String? = null, val artworkUrl: String? = null,
    val expectedDurationMs: Long? = null) {
    override fun toString() = "PlaybackMetadata([private])"
}
private const val SHORT_SOURCE_MAX_MS = 10 * 60_000L
/**
 * True for a video far shorter than its title: under a fifth of the listed runtime and at most ten minutes. Samples,
 * trailers and the "not ready"/"removed" clips some providers return in place of a file are this short; a real
 * episode or film is not, even when the listed runtime is rough.
 */
fun isShortSource(durationMs: Long, expectedDurationMs: Long?): Boolean = expectedDurationMs != null && expectedDurationMs > 0 &&
    durationMs in 1..minOf(expectedDurationMs / 5, SHORT_SOURCE_MAX_MS)
enum class TorrentPlaybackStatus { FINDING_PEERS, BUFFERING, READY, STALLED, PAUSED }
data class PlaybackTrack(val id: String, val label: String, val selected: Boolean = false, val language: String? = null)
data class PlaybackState(val phase: PlaybackPhase = PlaybackPhase.IDLE, val positionMs: Long = 0,
    val durationMs: Long = 0, val audio: List<PlaybackTrack> = emptyList(), val subtitles: List<PlaybackTrack> = emptyList(),
    val failure: PlaybackFailure? = null, val progressFailure: CoreErrorCategory? = null, val canRetryProgress: Boolean = false,
    val sourceStatus: TorrentPlaybackStatus? = null, val playWhenReady: Boolean = false,
    val preferences: PlaybackPreferences = PlaybackPreferences(), val effectiveSpeed: Float = 1f,
    val canSetSpeed: Boolean = false, val seekability: Seekability = Seekability.UNKNOWN,
    val bufferedPositionMs: Long = 0, val sourceGeneration: Long = 0, val capabilitiesKnown: Boolean = false,
    /** Live stream: no saved progress; [liveOffsetMs] is the distance behind the live edge when known. */
    val live: Boolean = false, val liveOffsetMs: Long? = null,
    /** Adaptive quality choices (empty for single-rendition sources) and whether quality is automatic. */
    val video: List<PlaybackTrack> = emptyList(), val qualityAutomatic: Boolean = true,
    val warnings: List<PlaybackWarning> = emptyList(), val reconnecting: Boolean = false,
    /** Applies to addon/source subtitles, which Kleer renders itself. Positive values show text later. */
    val subtitleDelayMs: Long = 0, val subtitleLoading: Boolean = false, val subtitlesSearching: Boolean = false,
    /** Saved position this source started from; zero when it started from the beginning or live edge. */
    val startedFromMs: Long = 0,
    /** Torrent swarm: connected peers and payload download rate; null for other sources. */
    val torrentPeers: Int? = null, val torrentRateBps: Long? = null,
    /** Paused with the player released (app in the background); Play restarts the source here. */
    val parked: Boolean = false,
    /** Displayed width/height of the video once known (PiP shape, phone orientation). */
    val videoAspect: Float? = null,
    /** The sleep timer ran out during this playback; autoplay must not continue. */
    val sleepExpired: Boolean = false) {
    /** A short clip is playing in place of the title: its progress is not saved and nothing autoplays after it. */
    val shortSource: Boolean get() = warnings.any { it.kind == PlaybackWarningKind.SHORT_SOURCE }
}
sealed interface EngineEvent {
    /** [persist] is false when the output forced this speed (bitstream audio); the user's choice stays saved. */
    data class Parameters(val speed: Float, val persist: Boolean = true) : EngineEvent
    data class Capabilities(val canSetSpeed: Boolean, val seekability: Seekability, val live: Boolean = false) : EngineEvent
    data object PositionDiscontinuity : EngineEvent
    data object Buffering : EngineEvent
    data object Playing : EngineEvent
    data object Paused : EngineEvent
    data object Ended : EngineEvent
    data object Stopped : EngineEvent
    class Tracks(val audio: List<PlaybackTrack>, val subtitles: List<PlaybackTrack>,
        val video: List<PlaybackTrack> = emptyList(), val qualityAutomatic: Boolean = true) : EngineEvent
    class Failed(val failure: PlaybackFailure) : EngineEvent
    class SourceStatus(val status: TorrentPlaybackStatus) : EngineEvent
    /** Torrent swarm statistics while loading/playing. */
    class SourceProgress(val peers: Int, val rateBytesPerSecond: Long) : EngineEvent
    class PlayIntent(val playWhenReady: Boolean) : EngineEvent
    class Warnings(val warnings: List<PlaybackWarning>) : EngineEvent
    /** The engine is waiting out a transient error (network, decoder, audio route) before re-preparing. */
    class Recovering(val active: Boolean) : EngineEvent
    class SubtitleStatus(val loading: Boolean, val delayMs: Long) : EngineEvent
    class VideoAspect(val aspect: Float) : EngineEvent
    /** The engine changed the requested start (restart near the end, live edge). */
    class StartPosition(val positionMs: Long) : EngineEvent
}
/**
 * A subtitle Kleer renders itself. [forced] and [hearingImpaired] come from a torrent file's name, and
 * [name] (that file's name) labels it when its language is unknown.
 */
class ExternalSubtitle(val id: String, val language: String, val url: String, val forced: Boolean = false,
    val hearingImpaired: Boolean = false, val name: String? = null) {
    override fun toString() = "ExternalSubtitle([private])"
}
class PlaybackRequest(val selection: SelectedStream, val subtitles: List<ExternalSubtitle>,
    val resumeMs: Long = selection.resumeMs, val playWhenReady: Boolean = true,
    val options: PlaybackOptions = PlaybackOptions(), val metadata: PlaybackMetadata? = null,
    /** Not playing, but keep the source (torrent swarm) loading: the app was left during start-up. */
    val keepLoading: Boolean = false) {
    override fun toString() = "PlaybackRequest([private])"
}
interface PlaybackEngine {
    val bufferedPositionMs: Long get() = positionMs
    fun applyOptions(options: PlaybackOptions) {}
    fun bindSessionControls(seekTo: (Long) -> Unit, seekBy: (Long) -> Unit) {}
    fun updateSeekStep(stepMs: Long) {}
    val positionMs: Long
    val durationMs: Long
    /** False while source preparation has no real media timeline; do not persist placeholder progress. */
    val progressReady: Boolean get() = true
    fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit)
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    fun selectAudio(trackId: String)
    fun selectSubtitle(trackId: String?)
    fun selectAudioAutomatically() {}
    fun selectSubtitleAutomatically() {}
    fun addSubtitles(tracks: List<ExternalSubtitle>) {}
    /**
     * Results of the request that carried the video hash: hash-matched subtitles lead their addon's list,
     * and may replace an automatic choice once. Defaults to [addSubtitles].
     */
    fun rankSubtitles(tracks: List<ExternalSubtitle>) = addSubtitles(tracks)
    /** The OpenSubtitles hash of the playing file, or null when it cannot be computed cheaply. */
    suspend fun videoIdentity(): VideoIdentity? = null
    /** Null restores automatic (adaptive) quality. */
    fun selectVideo(trackId: String?) {}
    fun setSubtitleDelay(delayMs: Long) {}
    fun seekToLiveEdge() {}
    /** The user is choosing subtitles now; preference changes must not trigger automatic choices. */
    fun noteManualSubtitleChoice() {}
    /** The player's actual play intent after play()/pause(), or null when there is no player yet. */
    val playWhenReadyNow: Boolean? get() = null
    /** Do not start playing when ready, but keep preparing (and keep a torrent swarm running). */
    fun holdStart() = pause()
    /** Pixels at the bottom of the video view covered by controls; subtitles move above them. */
    fun setSubtitleInset(px: Int) {}
    /** Distance behind the live edge, or null for on-demand media or when unknown. */
    val liveOffsetMs: Long? get() = null
    fun release()
}
const val MAX_SUBTITLE_DELAY_MS = 600_000L
/** After playing starts: the first frame and the start-up pieces always come before the video hash. */
internal const val VIDEO_IDENTITY_DELAY_MS = 5_000L
private const val END_GUARD_MS = 2_000L
private const val STORAGE_RESTART_PROGRESS_MS = 5 * 60_000L

/** Call from the owner scope's dispatcher (Android uses Main.immediate). */
class PlaybackController(private val scope: CoroutineScope, private val factory: () -> PlaybackEngine,
    private val dispatch: suspend (CoreCommand) -> CoreCommandResult,
    private val subtitleResolver: SubtitleResolver = SubtitleResolver.StreamOnly,
    private val onStopped: () -> Unit = {},
    runtimeErrors: Flow<List<CoreError>> = emptyFlow()) {
    private val mutableState = MutableStateFlow(PlaybackState())
    val state = mutableState.asStateFlow()
    val sleepTimer = PlaybackSleepTimer(scope, { sleepExpired() })
    /** The timer ran out: pause, and keep autoplay from starting anything until the user acts. */
    private fun sleepExpired() {
        mutableState.value = mutableState.value.copy(sleepExpired = true)
        pause()
    }
    private var engine: PlaybackEngine? = null
    // The mounted view belongs to the UI lifetime, which can span engine startup/replacement.
    private var videoView: androidx.media3.ui.PlayerView? = null
    private var generation = 0L
    // Published preferences are intent; this record tracks what this engine has received.
    private class EngineOptions(var applied: PlaybackOptions, var applying: Boolean = false)
    private var engineOptions: EngineOptions? = null
    private var resolving: Job? = null
    private var startup: Deferred<CoreCommandResult>? = null
    private var ticker: Job? = null
    private var subtitleJob: Job? = null
    private var identityJob: Job? = null
    // Computed video hashes by (video, stream payload): a retry, park/resume or restart asks addons once, with it.
    private val identities = object : LinkedHashMap<Pair<String, JsonObject>, VideoIdentity>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, JsonObject>, VideoIdentity>?) = size > 8
    }
    private var retryJob: Job? = null
    private var activeSelection: SelectedStream? = null
    private var activeMetadata: PlaybackMetadata? = null
    private var audioRestarted = false
    private var storageRestartedAtMs: Long? = null
    /** Where the title was left when this source was first started; restarts of the same source keep it. */
    private var titleResumeMs = 0L
    private var subtitleInsetPx = 0
    /** What the core holds as this video's resume offset; null until this playback has synced it. */
    private var coreOffsetMs: Long? = null
    private var lastPeriodicReport: Pair<Long, PlaybackPhase>? = null
    private var backgroundHold = false
    private var foreground = true
    private var desiredPlaying = true
    private var lastProgress: CoreCommand.ReportPlayback? = null
    private var finalReportAcknowledgment: Deferred<CoreCommandResult>? = null
    private var shutdownAcknowledgment: Deferred<CoreCommandResult>? = null
    private class PendingProgress(val selection: SelectedStream, val report: CoreCommand.ReportPlayback, val token: Long)
    private var pendingProgress: PendingProgress? = null
    private var synchronousFailure: CoreErrorCategory? = null
    private var nativeLibraryFailure = false
    private class Command(val value: CoreCommand, val token: Long, val selection: SelectedStream?,
        val recovery: CoreCommand.ReportPlayback?, val done: CompletableDeferred<CoreCommandResult> = CompletableDeferred())
    private val commands = kotlinx.coroutines.channels.Channel<Command>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    init {
        scope.launch {
            runtimeErrors.map { errors -> errors.any {
                it.operation == CoreOperation.STORAGE && it.category == CoreErrorCategory.STORAGE && it.requestKey == "runtime-library"
            } }.distinctUntilChanged().collect { failed ->
                // This is library-wide persistence health, not an attribution to the active video.
                nativeLibraryFailure = failed
                refreshProgressStatus()
            }
        }
        scope.launch { for (command in commands) {
        val result = try {
            // Video parameters of a replaced playback must never reach the newer core player.
            if (command.value is CoreCommand.SetVideoParameters && command.token != generation) {
                CoreCommandResult.Failure(CoreError(CoreOperation.PLAYBACK, "command", CoreErrorCategory.CANCELLED))
            } else if (command.value is CoreCommand.StartPlayback) {
                if (command.token != generation) CoreCommandResult.Failure(CoreError(CoreOperation.PLAYBACK, "command", CoreErrorCategory.CANCELLED))
                else supervisorScope {
                    val pending = async { dispatch(command.value) }
                    startup = pending
                    try { pending.await() } finally { if (startup === pending) startup = null }
                }
            } else dispatch(command.value)
        }
        catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            CoreCommandResult.Failure(CoreError(CoreOperation.PLAYBACK, "command", CoreErrorCategory.CANCELLED))
        }
        catch (_: CoreStorageException) { CoreCommandResult.Failure(CoreError(CoreOperation.STORAGE, "command", CoreErrorCategory.STORAGE)) }
        catch (_: Exception) { CoreCommandResult.Failure(CoreError(CoreOperation.PLAYBACK, "command", CoreErrorCategory.UNAVAILABLE)) }
        if (command.token == generation) {
            if (result is CoreCommandResult.Failure && (command.value is CoreCommand.ReportPlayback || command.value is CoreCommand.StopPlayback)) {
                val retry = command.selection?.let { selection -> command.recovery?.let { PendingProgress(selection, it, command.token) } }
                progressFailed(result.error.category, retry)
            } else if (result == CoreCommandResult.Success && command.value is CoreCommand.ReportPlayback) {
                pendingProgress = null
                synchronousFailure = null
                refreshProgressStatus()
            }
        }
        command.done.complete(result)
    } } }
    private fun progressFailed(category: CoreErrorCategory, retry: PendingProgress?) {
        pendingProgress = retry
        synchronousFailure = category
        refreshProgressStatus()
    }
    private fun withProgressStatus(state: PlaybackState) = state.copy(
        progressFailure = if (nativeLibraryFailure) CoreErrorCategory.STORAGE else synchronousFailure,
        canRetryProgress = nativeLibraryFailure || pendingProgress != null)
    private fun refreshProgressStatus() { mutableState.value = withProgressStatus(mutableState.value) }
    private fun send(command: CoreCommand, token: Long = generation): CompletableDeferred<CoreCommandResult> =
        Command(command, token, activeSelection, (command as? CoreCommand.ReportPlayback) ?: lastProgress)
            .also { commands.trySend(it) }.done
    fun updatePreferences(preferences: PlaybackPreferences) {
        val previous = mutableState.value.preferences
        if (previous == preferences) return
        val token = generation
        val current = engine
        // Publish first: synchronous player feedback may correct this speed or replace the source.
        mutableState.value = mutableState.value.copy(preferences = preferences)
        try {
            if (previous.seekStepMs != preferences.seekStepMs) current?.updateSeekStep(preferences.seekStepMs)
            if (generation != token || engine !== current || current == null) return
            applyPendingOptions(current, token)
        } catch (_: Exception) {
            if (generation == token && engine === current && current != null) onEvent(EngineEvent.Failed(PlaybackFailure.SOURCE))
        }
    }
    private fun applyPendingOptions(current: PlaybackEngine, token: Long) {
        val applied = engineOptions ?: return // Before prepare, the request will take live preferences.
        if (applied.applying) return // The active engine call drains any nested preference changes.
        while (generation == token && engine === current && engineOptions === applied) {
            val options = mutableState.value.preferences.options
            if (applied.applied == options) return
            // Claim this intent before entering the callback boundary. Parameter feedback corrects
            // only its speed; a nested preference update remains pending until this call returns.
            applied.applied = options
            applied.applying = true
            try { current.applyOptions(options) } finally { applied.applying = false }
        }
    }
    fun seekBy(deltaMs: Long) {
        if (mutableState.value.parked) { seekTo(mutableState.value.positionMs + deltaMs); return }
        val current = engine
        val position = if (current?.progressReady == true) current.positionMs else mutableState.value.positionMs
        val duration = current?.takeIf { it.progressReady }?.durationMs?.takeIf { it > 0 }
        var target = seekTarget(position, deltaMs, duration)
        // A forward step past the end would end the video (and start autoplay); stop just short of it.
        if (deltaMs > 0 && duration != null && duration > END_GUARD_MS && target > duration - END_GUARD_MS) {
            target = maxOf(position, duration - END_GUARD_MS)
        }
        seekTo(target)
    }
    fun play(selection: SelectedStream, metadata: PlaybackMetadata? = null) {
        // A retry of the same stream keeps its one automatic audio-output restart spent.
        val sameStream = activeSelection?.stream === selection.stream
        if (!sameStream) { audioRestarted = false; storageRestartedAtMs = null; titleResumeMs = selection.resumeMs.coerceAtLeast(0) }
        // Restarting the same source (retry, automatic restart, parked resume) keeps the sleep timer.
        clear(endService = false, keepSleepTimer = sameStream)
        coreOffsetMs = null
        lastPeriodicReport = null
        finalReportAcknowledgment = null
        val token = generation
        val payload = selection.stream.payload
        val kind = classifyStream(selection.stream)
        val failure = when {
            kind == PlaybackSourceKind.USENET -> PlaybackFailure.UNSUPPORTED_NZB
            kind != PlaybackSourceKind.DIRECT && kind != PlaybackSourceKind.TORRENT -> PlaybackFailure.UNSUPPORTED_SOURCE
            selection.metaId == null && selection.type != "movie" -> PlaybackFailure.MISSING_IDENTITY
            else -> null
        }
        if (failure != null) { mutableState.value = withProgressStatus(PlaybackState(PlaybackPhase.FAILED, selection.resumeMs, failure = failure, preferences = mutableState.value.preferences, effectiveSpeed = mutableState.value.effectiveSpeed, sourceGeneration = generation)); onStopped(); return }
        activeSelection = selection
        activeMetadata = metadata
        desiredPlaying = true
        backgroundHold = false
        mutableState.value = withProgressStatus(PlaybackState(PlaybackPhase.RESOLVING, selection.resumeMs, playWhenReady = true, preferences = mutableState.value.preferences, effectiveSpeed = mutableState.value.effectiveSpeed, sourceGeneration = generation,
            startedFromMs = selection.resumeMs.coerceAtLeast(0)))
        resolving = scope.launch {
            val started = send(CoreCommand.StartPlayback(selection, selection.metaId ?: selection.videoId), token).await()
            if (generation != token) return@launch
            if (started is CoreCommandResult.Failure) { failStartup(selection, token); return@launch }
            val hints = payload.objectValue("behaviorHints")
            val identityKey = selection.videoId to payload
            val known = if (hints.text("videoHash") == null) identities[identityKey] else null
            val parameters = send(if (known != null) CoreCommand.SetVideoParameters(known.hash, known.size, hints.text("filename") ?: known.filename)
                else CoreCommand.SetVideoParameters(hints.text("videoHash"), hints.text("videoSize")?.toLongOrNull(), hints.text("filename")), token).await()
            if (generation != token) return@launch
            if (parameters is CoreCommandResult.Failure) { failStartup(selection, token); return@launch }
            try {
                val created = factory()
                engine = created
                created.bindSessionControls(
                    seekTo = { position -> if (generation == token && engine === created) seekTo(position) },
                    seekBy = { delta -> if (generation == token && engine === created) seekBy(delta) },
                )
                if (generation != token || engine !== created) return@launch
                created.updateSeekStep(mutableState.value.preferences.seekStepMs)
                if (generation != token || engine !== created) return@launch
                videoView?.let { (created as? Media3Engine)?.attachVideo(it) }
                if (generation != token || engine !== created) return@launch
                created.setSubtitleInset(subtitleInsetPx)
                if (generation != token || engine !== created) return@launch
                val request = PlaybackRequest(selection, streamSubtitles(selection.stream), mutableState.value.positionMs,
                    desiredPlaying, mutableState.value.preferences.options, metadata, keepLoading = backgroundHold)
                val applied = EngineOptions(request.options, applying = true)
                engineOptions = applied
                try {
                    created.prepare(request) { event ->
                        if (generation == token && engine === created) onEvent(event)
                    }
                } finally { applied.applying = false }
                if (generation != token || engine !== created) return@launch
                applyPendingOptions(created, token)
                if (generation != token || engine !== created) return@launch
                subtitleJob = scope.launch {
                    if (generation == token && engine === created) mutableState.value = mutableState.value.copy(subtitlesSearching = true)
                    try {
                        subtitleResolver.updates(selection.type, selection.videoId, selection.stream).collect { tracks ->
                            if (generation == token && engine === created && tracks.isNotEmpty()) created.addSubtitles(tracks)
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { }
                    finally {
                        if (generation == token && engine === created) mutableState.value = mutableState.value.copy(subtitlesSearching = false)
                    }
                }
                // Imports never request addon subtitles; a hash the addon supplied (or one already computed) is enough.
                if (hints.text("videoHash") == null && known == null && selection.importedMedia == null) {
                    identityJob = scope.launch { refineSubtitles(selection, created, token, identityKey, hints.text("filename")) }
                }
                ticker = scope.launch {
                    var samples = 0
                    while (isActive) {
                        delay(500)
                        if (generation != token || engine !== created) break
                        updatePosition()
                        if (++samples == 10) {
                            samples = 0
                            // Each report rewrites the encrypted library; skip unchanged paused/buffering states.
                            val snapshot = mutableState.value.positionMs to mutableState.value.phase
                            if (snapshot.second == PlaybackPhase.PLAYING || snapshot != lastPeriodicReport) report()
                            lastPeriodicReport = snapshot
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (generation == token) clear(endService = true,
                    retained = mutableState.value.copy(phase = PlaybackPhase.FAILED, failure = PlaybackFailure.SOURCE, playWhenReady = false))
            }
        }
    }
    /**
     * Some time after playing starts, compute the OpenSubtitles hash and ask the subtitle addons again with
     * it, so hash-aware addons rank the subtitles made for this exact file first. Every failure skips quietly:
     * the first answer stays. Round two does not show "searching": the menu already has a list.
     */
    private suspend fun refineSubtitles(selection: SelectedStream, created: PlaybackEngine, token: Long,
        key: Pair<String, JsonObject>, filenameHint: String?) {
        mutableState.first { it.phase == PlaybackPhase.PLAYING }
        delay(VIDEO_IDENTITY_DELAY_MS)
        if (generation != token || engine !== created || mutableState.value.live) return
        val identity = try { created.videoIdentity() } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null } ?: return
        if (generation != token || engine !== created) return
        identities[key] = identity
        val sent = send(CoreCommand.SetVideoParameters(identity.hash, identity.size, filenameHint ?: identity.filename), token).await()
        if (generation != token || engine !== created || sent is CoreCommandResult.Failure) return
        subtitleJob?.cancel()
        subtitleJob = scope.launch {
            try {
                subtitleResolver.updates(selection.type, selection.videoId, selection.stream).collect { tracks ->
                    if (generation == token && engine === created && tracks.isNotEmpty()) created.rankSubtitles(tracks)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { }
        }
    }
    private fun failStartup(selection: SelectedStream, token: Long) {
        if (generation != token) return
        clear(endService = true,
            retained = mutableState.value.copy(phase = PlaybackPhase.FAILED, failure = PlaybackFailure.CORE_STARTUP, playWhenReady = false))
    }
    private fun onEvent(event: EngineEvent) {
        // A system STOP (notification dismissed, remote stop) keeps the video's place like a park.
        if (event == EngineEvent.Stopped) { park(); return }
        if (event is EngineEvent.Failed && !foreground && activeSelection != null && !desiredPlaying &&
            (event.failure.retryable || event.failure == PlaybackFailure.CODEC)) {
            // Hidden and paused (e.g. another app took the decoder): show a resumable pause on return.
            park(); return
        }
        if (event is EngineEvent.Failed || event == EngineEvent.Ended) {
            updatePosition()
            val restartForAudio = event is EngineEvent.Failed && event.failure == PlaybackFailure.AUDIO_OUTPUT && !audioRestarted
            // The torrent cache only grows during a session; on small TV storage a long film fills it.
            // Restarting releases the old cache and continues here, but only after real progress.
            val storageBaseline = storageRestartedAtMs ?: mutableState.value.startedFromMs
            val restartForStorage = event is EngineEvent.Failed && event.failure == PlaybackFailure.TORRENT_STORAGE &&
                mutableState.value.positionMs - storageBaseline >= STORAGE_RESTART_PROGRESS_MS
            if (restartForStorage) storageRestartedAtMs = mutableState.value.positionMs
            clear(endService = true, retained = mutableState.value.copy(
                phase = if (event is EngineEvent.Failed) PlaybackPhase.FAILED else PlaybackPhase.ENDED,
                failure = (event as? EngineEvent.Failed)?.failure, playWhenReady = false,
                reconnecting = false, subtitleLoading = false), ended = event == EngineEvent.Ended)
            if (restartForStorage) {
                val token = generation
                scope.launch { if (generation == token) retry() }
            } else if (restartForAudio) {
                // Audio output failed to start (often a receiver refusing bitstream audio): try once more.
                audioRestarted = true
                val token = generation
                scope.launch { if (generation == token) retry() }
            }
            return
        }
        if (event is EngineEvent.PlayIntent) desiredPlaying = event.playWhenReady
        if (event == EngineEvent.Playing) desiredPlaying = true
        mutableState.value = when (event) {
            is EngineEvent.Parameters -> if (event.speed.isFinite() && event.speed > 0f && !event.persist) {
                mutableState.value.copy(effectiveSpeed = event.speed)
            } else if (event.speed.isFinite() && event.speed > 0f) {
                // Actual speed feedback does not acknowledge a fit choice still awaiting application.
                engineOptions?.let { it.applied = it.applied.copy(speed = event.speed) }
                mutableState.value.copy(effectiveSpeed = event.speed,
                    preferences = mutableState.value.preferences.copy(options = mutableState.value.preferences.options.copy(speed = event.speed)))
            } else mutableState.value
            is EngineEvent.Capabilities -> mutableState.value.copy(canSetSpeed = event.canSetSpeed, seekability = event.seekability,
                capabilitiesKnown = true, live = event.live, liveOffsetMs = if (event.live) mutableState.value.liveOffsetMs else null)
            EngineEvent.PositionDiscontinuity -> mutableState.value
            EngineEvent.Buffering -> mutableState.value.copy(phase = if (desiredPlaying) PlaybackPhase.BUFFERING else PlaybackPhase.PAUSED)
            EngineEvent.Playing -> mutableState.value.copy(phase = PlaybackPhase.PLAYING, playWhenReady = true, reconnecting = false)
            EngineEvent.Paused -> mutableState.value.copy(phase = PlaybackPhase.PAUSED)
            EngineEvent.Ended -> mutableState.value.copy(phase = PlaybackPhase.ENDED)
            EngineEvent.Stopped -> mutableState.value
            is EngineEvent.Failed -> mutableState.value.copy(phase = PlaybackPhase.FAILED, failure = event.failure)
            is EngineEvent.Tracks -> mutableState.value.copy(audio = event.audio, subtitles = event.subtitles,
                video = event.video, qualityAutomatic = event.qualityAutomatic)
            // The short-clip warning is this controller's own; the engine's list replaces only the engine's.
            is EngineEvent.Warnings -> mutableState.value.copy(warnings = event.warnings +
                mutableState.value.warnings.filter { it.kind == PlaybackWarningKind.SHORT_SOURCE })
            is EngineEvent.Recovering -> mutableState.value.copy(reconnecting = event.active,
                phase = if (event.active && desiredPlaying) PlaybackPhase.BUFFERING else mutableState.value.phase)
            is EngineEvent.SubtitleStatus -> mutableState.value.copy(subtitleLoading = event.loading, subtitleDelayMs = event.delayMs)
            is EngineEvent.StartPosition -> mutableState.value.copy(startedFromMs = event.positionMs.coerceAtLeast(0),
                positionMs = event.positionMs.coerceAtLeast(0))
            is EngineEvent.SourceStatus -> mutableState.value.copy(sourceStatus = event.status)
            is EngineEvent.VideoAspect -> mutableState.value.copy(videoAspect = event.aspect.takeIf { it.isFinite() && it > 0f })
            is EngineEvent.SourceProgress -> mutableState.value.copy(torrentPeers = event.peers, torrentRateBps = event.rateBytesPerSecond)
            is EngineEvent.PlayIntent -> mutableState.value.copy(playWhenReady = event.playWhenReady,
                phase = when {
                    !event.playWhenReady -> PlaybackPhase.PAUSED
                    mutableState.value.phase == PlaybackPhase.PAUSED -> PlaybackPhase.BUFFERING
                    else -> mutableState.value.phase
                })
        }
        updatePosition()
        if (event == EngineEvent.Paused || event is EngineEvent.PlayIntent && !event.playWhenReady) report()
    }
    private fun updatePosition() { engine?.takeIf { it.progressReady }?.let {
        val current = mutableState.value
        val duration = it.durationMs.coerceAtLeast(0)
        val short = shortSource(duration, current.live)
        mutableState.value = current.copy(positionMs = it.positionMs.coerceAtLeast(0), durationMs = duration, bufferedPositionMs = it.bufferedPositionMs.coerceAtLeast(0),
            liveOffsetMs = if (current.live) it.liveOffsetMs?.coerceAtLeast(0) else null,
            warnings = when {
                short == current.shortSource -> current.warnings
                short -> current.warnings + PlaybackWarning(PlaybackWarningKind.SHORT_SOURCE)
                else -> current.warnings.filter { warning -> warning.kind != PlaybackWarningKind.SHORT_SOURCE }
            })
    } }
    private fun shortSource(durationMs: Long, live: Boolean) = !live && isShortSource(durationMs, activeMetadata?.expectedDurationMs)
    private fun report(seek: Boolean = false, ended: Boolean = false, paused: Boolean = mutableState.value.phase != PlaybackPhase.PLAYING, token: Long = generation,
        live: Boolean = mutableState.value.live): Deferred<CoreCommandResult>? = engine?.takeIf { it.progressReady }?.let {
        // A sample or placeholder clip playing under this title would overwrite the real video's saved place and
        // length, and playing it through would mark the title watched. Nothing about it is saved.
        if (shortSource(it.durationMs, live)) return@let null
        // A live window position is meaningless later: never save a resume point for live streams.
        val duration = if (live) 0 else it.durationMs.coerceAtLeast(0)
        val position = if (live) 0 else it.positionMs.coerceAtLeast(0)
        // The core's TimeChanged only moves the saved offset forward. The first report of a playback
        // (Start over, restart near the end, a shorter source) and any backward move are sent as a
        // Seek, which sets it exactly. Without a known duration the core cannot judge "watched"
        // either: a Seek keeps the resume offset without adding watch time.
        val synced = coreOffsetMs?.let { offset -> position >= offset } == true
        val asSeek = seek || duration == 0L || !synced
        coreOffsetMs = if (asSeek) position else maxOf(coreOffsetMs ?: 0, position)
        val report = CoreCommand.ReportPlayback(position, duration, paused, asSeek, ended && !live)
        lastProgress = report
        send(report, token)
    }
    fun retryProgress() {
        val retry = pendingProgress
        val token = generation
        val retryNative = nativeLibraryFailure
        if ((!retryNative && retry == null) || (retry != null && retry.token != token) || retryJob?.isActive == true) return
        val stopped = engine == null
        // Publish one operation before its first suspension. An import must never combine this
        // retry's Report with an earlier Stop, or miss a rejected retry Start.
        val acknowledged = if (retry != null && stopped) CompletableDeferred<CoreCommandResult>() else null
        if (acknowledged != null) shutdownAcknowledgment = acknowledged
        val work = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (retry != null) {
                    // A synchronous rejection may require restoring the stopped core player and its exact report.
                    if (stopped) {
                        val restored = send(CoreCommand.StartPlayback(retry.selection, retry.selection.metaId ?: retry.selection.videoId), token).await()
                        if (generation != token) return@launch
                        if (restored is CoreCommandResult.Failure) {
                            progressFailed(restored.error.category, retry)
                            acknowledged?.complete(restored)
                            return@launch
                        }
                    }
                    val report = send(retry.report, token)
                    if (stopped) finalReportAcknowledgment = report
                    val reported = report.await()
                    if (generation != token) return@launch
                    if (stopped) {
                        val stoppedResult = send(CoreCommand.StopPlayback, token).await()
                        if (generation != token) return@launch
                        acknowledged?.complete(if (reported is CoreCommandResult.Failure) reported else stoppedResult)
                    }
                }
                // Native memory may already contain the identical report. Persist its authoritative snapshot,
                // without replaying an old session or changing time/identity/membership to force a write.
                if (retryNative || nativeLibraryFailure) send(CoreCommand.RetryLibraryPersistence, token).await()
                // Synchronous Success is not a storage acknowledgement. Only matching native recovery clears it.
            } finally {
                acknowledged?.complete(CoreCommandResult.Failure(CoreError(CoreOperation.PLAYBACK, "shutdown", CoreErrorCategory.CANCELLED)))
            }
        }
        retryJob = work
        // Cancellation can prevent a dispatched coroutine from entering its try/finally at all.
        work.invokeOnCompletion {
            acknowledged?.complete(CoreCommandResult.Failure(CoreError(CoreOperation.PLAYBACK, "shutdown", CoreErrorCategory.CANCELLED)))
        }
        work.start()
    }
    fun resume() {
        if (mutableState.value.parked) {
            val parked = mutableState.value
            activeSelection?.let { play(it.withResume(if (parked.live) 0 else parked.positionMs), activeMetadata) }
            return
        }
        if (mutableState.value.phase in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED)) return
        val token = generation
        val current = engine
        desiredPlaying = true
        backgroundHold = false
        // Pressing play after the sleep timer stopped things means someone is watching again.
        mutableState.value = mutableState.value.copy(playWhenReady = true, sleepExpired = false)
        current?.play()
        if (generation != token || engine !== current) return
        if (current?.playWhenReadyNow == false) {
            // The system refused to play (audio focus held by a call or another app): stay paused honestly.
            desiredPlaying = false
            mutableState.value = mutableState.value.copy(playWhenReady = false, phase = PlaybackPhase.PAUSED)
            return
        }
        if (current?.progressReady != true) mutableState.value = mutableState.value.copy(
            phase = if (mutableState.value.capabilitiesKnown) PlaybackPhase.BUFFERING else PlaybackPhase.RESOLVING)
    }
    /** A completed video is a fresh viewing session, even if its prior report is still being saved. */
    fun replay() {
        if (mutableState.value.phase != PlaybackPhase.ENDED) return
        activeSelection?.let { play(it.withResume(0), activeMetadata) }
    }
    /** Episodes started by autoplay since anyone last touched the player; the UI asks "Still watching?". */
    var unattendedAutoplays = 0
    /** Title/episode of the current source, for in-player headers (imports have no catalog title). */
    val currentMetadata: PlaybackMetadata? get() = activeMetadata
    /** The current (or just finished) stream's binge group, used to keep the release for the next episode. */
    val currentBingeGroup: String? get() = activeSelection?.stream?.let(::streamBingeGroup)
    /**
     * Release the player but keep the source, position and metadata, presenting a paused player.
     * Used when Android stops the background service: returning to Kleer shows the same video paused
     * at the same place instead of "Playback stopped". Progress is saved like a stop.
     */
    fun park() {
        val current = mutableState.value
        if (current.parked) return
        if (current.phase in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED) || activeSelection == null) { stop(); return }
        updatePosition()
        val position = mutableState.value
        clear(endService = true, retained = position.copy(phase = PlaybackPhase.PAUSED, playWhenReady = false, parked = true,
            reconnecting = false, subtitleLoading = false, subtitlesSearching = false, failure = null, sourceStatus = null))
    }
    /** App visibility: failures while hidden and paused park instead of showing an error on return. */
    fun setForeground(visible: Boolean) { foreground = visible }
    /** Restart a failed source where it stopped. Only offered for [PlaybackFailure.retryable] failures. */
    fun retry() {
        val current = mutableState.value
        if (current.phase != PlaybackPhase.FAILED || current.failure?.retryable != true) return
        val selection = activeSelection ?: return
        play(selection.withResume(if (current.live) 0 else current.positionMs), activeMetadata)
    }
    /** Null returns to automatic adaptive quality. */
    fun selectVideo(trackId: String?) {
        if (mutableState.value.phase in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED)) return
        engine?.selectVideo(trackId)
    }
    fun setSubtitleDelay(delayMs: Long) {
        if (mutableState.value.phase in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED)) return
        engine?.setSubtitleDelay(delayMs.coerceIn(-MAX_SUBTITLE_DELAY_MS, MAX_SUBTITLE_DELAY_MS))
    }
    fun adjustSubtitleDelay(deltaMs: Long) = setSubtitleDelay(mutableState.value.subtitleDelayMs + deltaMs)
    fun setSubtitleInset(px: Int) {
        subtitleInsetPx = px.coerceAtLeast(0)
        engine?.setSubtitleInset(subtitleInsetPx)
    }
    fun seekToLiveEdge() {
        if (!mutableState.value.live || mutableState.value.phase in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED)) return
        val token = generation
        val current = engine ?: return
        current.seekToLiveEdge()
        if (generation == token && engine === current) updatePosition()
    }
    fun pause() {
        if (mutableState.value.parked || mutableState.value.phase in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED)) return
        val token = generation
        val current = engine
        desiredPlaying = false
        backgroundHold = false
        mutableState.value = mutableState.value.copy(playWhenReady = false)
        current?.pause()
        if (generation != token || engine !== current) return
        mutableState.value = mutableState.value.copy(phase = PlaybackPhase.PAUSED); report(); updatePosition()
    }
    fun seekTo(positionMs: Long) {
        if (mutableState.value.parked) {
            // No player: remember where to restart.
            val parked = mutableState.value
            if (!parked.live) mutableState.value = parked.copy(positionMs = seekTarget(positionMs, 0, parked.durationMs.takeIf { it > 0 }))
            return
        }
        if (mutableState.value.phase in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED) ||
            mutableState.value.seekability == Seekability.UNSEEKABLE) return
        val token = generation
        val current = engine
        val duration = current?.takeIf { it.progressReady }?.durationMs?.takeIf { it > 0 }
        val target = seekTarget(positionMs, 0, duration)
        current?.seekTo(target)
        if (generation != token || engine !== current) return
        mutableState.value = mutableState.value.copy(positionMs = target)
        report(seek = true); updatePosition()
    }
    /**
     * Leaving the screen: stop playing, but let a source that is still starting (torrent metadata,
     * first pieces) keep loading so it is ready when the user returns.
     */
    fun pauseForBackground() {
        val current = mutableState.value
        if (current.parked || current.phase in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED)) return
        val engine = engine
        if (engine == null && current.phase == PlaybackPhase.RESOLVING) {
            // Still asking the core: start the source held (loading, not playing).
            desiredPlaying = false
            backgroundHold = true
            mutableState.value = current.copy(playWhenReady = false, phase = PlaybackPhase.PAUSED)
            return
        }
        if (engine != null && !engine.progressReady) {
            val token = generation
            desiredPlaying = false
            mutableState.value = current.copy(playWhenReady = false)
            engine.holdStart()
            if (generation == token && this.engine === engine) mutableState.value = mutableState.value.copy(phase = PlaybackPhase.PAUSED)
            return
        }
        pause()
    }
    /** Capture the current position before stop clears the player and invalidates its callbacks. */
    fun stopForSourcePicker(): Long {
        val ended = mutableState.value.phase == PlaybackPhase.ENDED
        updatePosition()
        // After a short clip the next source starts where the title was left, not where the clip stopped.
        val position = if (mutableState.value.shortSource) titleResumeMs else if (ended) 0L else mutableState.value.positionMs
        stop()
        return position
    }
    fun selectAudio(trackId: String) {
        val current = engine ?: return
        val token = generation
        val preferences = state.value.preferences
        normalizePlaybackLanguage(state.value.audio.firstOrNull { it.id == trackId }?.language)?.let { language ->
            updatePreferences(preferences.copy(options = preferences.options.copy(preferredAudioLanguage = language)))
        }
        if (generation == token && engine === current) current.selectAudio(trackId)
    }
    fun selectAudioAutomatically() {
        val current = engine
        val token = generation
        val preferences = state.value.preferences
        updatePreferences(preferences.copy(options = preferences.options.copy(preferredAudioLanguage = null)))
        if (generation == token && engine === current) current?.selectAudioAutomatically()
    }
    fun selectSubtitleAutomatically() {
        val current = engine
        val token = generation
        current?.noteManualSubtitleChoice()
        val preferences = state.value.preferences
        updatePreferences(preferences.copy(options = preferences.options.copy(preferredSubtitleLanguage = null, subtitlesEnabled = true)))
        if (generation == token && engine === current) current?.selectSubtitleAutomatically()
    }
    fun selectSubtitle(trackId: String?) {
        val current = engine
        val token = generation
        current?.noteManualSubtitleChoice()
        val preferences = state.value.preferences
        val language = normalizePlaybackLanguage(state.value.subtitles.firstOrNull { it.id == trackId }?.language)
        updatePreferences(preferences.copy(options = preferences.options.copy(subtitlesEnabled = trackId != null,
            preferredSubtitleLanguage = language ?: preferences.options.preferredSubtitleLanguage)))
        if (generation == token && engine === current) current?.selectSubtitle(trackId)
    }
    fun attachVideo(view: androidx.media3.ui.PlayerView) {
        if (videoView !== view) videoView?.player = null
        videoView = view
        (engine as? Media3Engine)?.attachVideo(view)
    }
    fun detachVideo(view: androidx.media3.ui.PlayerView) {
        if (videoView === view) {
            videoView = null
            (engine as? Media3Engine)?.detachVideo(view)
        }
        view.player = null
    }
    /** Decoder, output and buffer facts for the player's details overlay; empty when nothing is loaded. */
    fun diagnostics(): List<Pair<String, String>> = (engine as? Media3Engine)?.diagnostics() ?: emptyList()
    fun stop() = clear(endService = true)
    /** Await final progress and Stop before reading authoritative resume for a reopened import. */
    suspend fun awaitStopped(): CoreCommandResult {
        // Capture this shutdown; a later playback cannot redirect an already waiting import.
        val acknowledged = shutdownAcknowledgment
        return acknowledged?.await() ?: CoreCommandResult.Success
    }
    private fun clear(endService: Boolean, retained: PlaybackState? = null, ended: Boolean = false, keepSleepTimer: Boolean = false) {
        // Ending, failing or parking keeps a running sleep timer (it also holds back autoplay);
        // stopping or changing videos clears it.
        if (retained == null && !keepSleepTimer) sleepTimer.schedule(null)
        val priorToken = generation
        generation++
        engineOptions = null
        retryJob?.cancel(); retryJob = null
        pendingProgress = null
        // Keep the warning through this engine's final report acknowledgment, without replaying
        // its older failed report. Replacement and an engine-less repeated stop clear attribution.
        if (!endService || engine == null) synchronousFailure = null
        startup?.cancel(); startup = null
        resolving?.cancel(); resolving = null
        ticker?.cancel(); ticker = null
        subtitleJob?.cancel(); subtitleJob = null
        identityJob?.cancel(); identityJob = null
        val outcomeToken = if (endService) generation else priorToken
        val previous = mutableState.value
        mutableState.value = withProgressStatus((retained ?: PlaybackState(
            preferences = previous.preferences, effectiveSpeed = previous.effectiveSpeed)).copy(sourceGeneration = generation))
        report(paused = true, ended = ended, token = outcomeToken, live = previous.live)?.let { finalReportAcknowledgment = it }
        engine?.release(); engine = null
        val report = finalReportAcknowledgment
        val stop = send(CoreCommand.StopPlayback, outcomeToken)
        val acknowledged = scope.async(start = CoroutineStart.LAZY) {
            val reported = report?.await()
            val stopped = stop.await()
            if (reported is CoreCommandResult.Failure) reported else stopped
        }
        shutdownAcknowledgment = acknowledged
        acknowledged.start()
        if (!endService) { activeSelection = null; activeMetadata = null; lastProgress = null }
        if (endService) onStopped()
    }
}
