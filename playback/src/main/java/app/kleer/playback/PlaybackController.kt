package app.kleer.playback

import app.kleer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class PlaybackPhase { IDLE, RESOLVING, BUFFERING, PLAYING, PAUSED, ENDED, FAILED }
enum class PlaybackFailure(val message: String) {
    UNSUPPORTED_TORRENT("Torrent playback is not supported in this build."),
    UNSUPPORTED_NZB("Usenet playback is not supported in this build."),
    UNSUPPORTED_SOURCE("This source is not supported in this build."),
    MISSING_IDENTITY("Return to the title and choose this episode again."),
    EXPIRED("This link expired. Choose a fresh source."),
    NETWORK("The source could not be reached. Try another source."),
    CODEC("This device cannot decode this source. Choose another source."),
    CORE_STARTUP("Playback history could not start. Retry this source."),
    SOURCE("This source could not be played. Choose another source.")
}
data class PlaybackTrack(val id: String, val label: String, val selected: Boolean = false)
data class PlaybackState(val phase: PlaybackPhase = PlaybackPhase.IDLE, val positionMs: Long = 0,
    val durationMs: Long = 0, val audio: List<PlaybackTrack> = emptyList(), val subtitles: List<PlaybackTrack> = emptyList(),
    val failure: PlaybackFailure? = null, val progressFailure: CoreErrorCategory? = null, val canRetryProgress: Boolean = false)
sealed interface EngineEvent {
    data object Buffering : EngineEvent
    data object Playing : EngineEvent
    data object Paused : EngineEvent
    data object Ended : EngineEvent
    data object Stopped : EngineEvent
    class Tracks(val audio: List<PlaybackTrack>, val subtitles: List<PlaybackTrack>) : EngineEvent
    class Failed(val failure: PlaybackFailure) : EngineEvent
}
class ExternalSubtitle(val id: String, val language: String, val url: String) {
    override fun toString() = "ExternalSubtitle([private])"
}
class PlaybackRequest(val selection: SelectedStream, val subtitles: List<ExternalSubtitle>) {
    val resumeMs get() = selection.resumeMs
    override fun toString() = "PlaybackRequest([private])"
}
interface PlaybackEngine {
    val positionMs: Long
    val durationMs: Long
    fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit)
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    fun selectAudio(trackId: String)
    fun selectSubtitle(trackId: String?)
    fun addSubtitles(tracks: List<ExternalSubtitle>) {}
    fun release()
}
/** Call from the owner scope's dispatcher (Android uses Main.immediate). */
class PlaybackController(private val scope: CoroutineScope, private val factory: () -> PlaybackEngine,
    private val dispatch: suspend (CoreCommand) -> CoreCommandResult,
    private val subtitleResolver: SubtitleResolver = SubtitleResolver.StreamOnly,
    private val onStopped: () -> Unit = {},
    runtimeErrors: Flow<List<CoreError>> = emptyFlow()) {
    private val mutableState = MutableStateFlow(PlaybackState())
    val state = mutableState.asStateFlow()
    private var engine: PlaybackEngine? = null
    private var generation = 0L
    private var resolving: Job? = null
    private var startup: Deferred<CoreCommandResult>? = null
    private var ticker: Job? = null
    private var subtitleJob: Job? = null
    private var retryJob: Job? = null
    private var activeSelection: SelectedStream? = null
    private var lastProgress: CoreCommand.ReportPlayback? = null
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
            if (command.value is CoreCommand.StartPlayback) {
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
    fun play(selection: SelectedStream) {
        clear(endService = false)
        val token = generation
        val payload = selection.stream.payload
        val url = payload.text("url").orEmpty()
        val direct = url.startsWith("https://", true) || url.startsWith("http://", true)
        val failure = when {
            !direct && (payload.text("infoHash") != null || url.startsWith("magnet:", true)) -> PlaybackFailure.UNSUPPORTED_TORRENT
            !direct && (payload.text("nzbUrl") != null || payload["nzbUrls"] is kotlinx.serialization.json.JsonArray || payload.text("nzb") != null) -> PlaybackFailure.UNSUPPORTED_NZB
            !direct -> PlaybackFailure.UNSUPPORTED_SOURCE
            selection.metaId == null && selection.type != "movie" -> PlaybackFailure.MISSING_IDENTITY
            else -> null
        }
        if (failure != null) { mutableState.value = withProgressStatus(PlaybackState(PlaybackPhase.FAILED, selection.resumeMs, failure = failure)); onStopped(); return }
        activeSelection = selection
        mutableState.value = withProgressStatus(PlaybackState(PlaybackPhase.RESOLVING, selection.resumeMs))
        resolving = scope.launch {
            val started = send(CoreCommand.StartPlayback(selection, selection.metaId ?: selection.videoId), token).await()
            if (generation != token) return@launch
            if (started is CoreCommandResult.Failure) { failStartup(selection, token); return@launch }
            val hints = payload.objectValue("behaviorHints")
            val parameters = send(CoreCommand.SetVideoParameters(hints.text("videoHash"), hints.text("videoSize")?.toLongOrNull(), hints.text("filename")), token).await()
            if (generation != token) return@launch
            if (parameters is CoreCommandResult.Failure) { failStartup(selection, token); return@launch }
            try {
                val created = factory()
                engine = created
                created.prepare(PlaybackRequest(selection, streamSubtitles(selection.stream))) { event ->
                    if (generation == token && engine === created) onEvent(event)
                }
                if (generation != token || engine !== created) return@launch
                subtitleJob = scope.launch {
                    val tracks = try { subtitleResolver.resolve(selection.type, selection.videoId, selection.stream) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { emptyList() }
                    if (generation == token && engine === created) created.addSubtitles(tracks)
                }
                ticker = scope.launch {
                    while (isActive) { delay(5_000); report(); updatePosition() }
                }
            } catch (_: Exception) {
                clear(endService = true)
                mutableState.value = withProgressStatus(PlaybackState(PlaybackPhase.FAILED, selection.resumeMs, failure = PlaybackFailure.SOURCE))
            }
        }
    }
    private fun failStartup(selection: SelectedStream, token: Long) {
        if (generation != token) return
        clear(endService = true)
        mutableState.value = withProgressStatus(PlaybackState(PlaybackPhase.FAILED, selection.resumeMs, failure = PlaybackFailure.CORE_STARTUP))
    }
    private fun onEvent(event: EngineEvent) {
        if (event == EngineEvent.Stopped) { stop(); return }
        mutableState.value = when (event) {
            EngineEvent.Buffering -> mutableState.value.copy(phase = PlaybackPhase.BUFFERING)
            EngineEvent.Playing -> mutableState.value.copy(phase = PlaybackPhase.PLAYING)
            EngineEvent.Paused -> mutableState.value.copy(phase = PlaybackPhase.PAUSED)
            EngineEvent.Ended -> mutableState.value.copy(phase = PlaybackPhase.ENDED)
            EngineEvent.Stopped -> mutableState.value
            is EngineEvent.Failed -> mutableState.value.copy(phase = PlaybackPhase.FAILED, failure = event.failure)
            is EngineEvent.Tracks -> mutableState.value.copy(audio = event.audio, subtitles = event.subtitles)
        }
        updatePosition()
        if (event == EngineEvent.Paused || event == EngineEvent.Ended || event is EngineEvent.Failed) report(ended = event == EngineEvent.Ended)
    }
    private fun updatePosition() { engine?.let { mutableState.value = mutableState.value.copy(positionMs = it.positionMs.coerceAtLeast(0), durationMs = it.durationMs.coerceAtLeast(0)) } }
    private fun report(seek: Boolean = false, ended: Boolean = false, paused: Boolean = mutableState.value.phase != PlaybackPhase.PLAYING, token: Long = generation) { engine?.let {
        val report = CoreCommand.ReportPlayback(it.positionMs.coerceAtLeast(0), it.durationMs.coerceAtLeast(0), paused, seek, ended)
        lastProgress = report
        send(report, token)
    } }
    fun retryProgress() {
        val retry = pendingProgress
        val token = generation
        val retryNative = nativeLibraryFailure
        if ((!retryNative && retry == null) || (retry != null && retry.token != token) || retryJob?.isActive == true) return
        retryJob = scope.launch {
            if (retry != null) {
                // A synchronous rejection may require restoring the stopped core player and its exact report.
                val stopped = engine == null
                if (stopped) {
                    val restored = send(CoreCommand.StartPlayback(retry.selection, retry.selection.metaId ?: retry.selection.videoId), token).await()
                    if (generation != token) return@launch
                    if (restored is CoreCommandResult.Failure) { progressFailed(restored.error.category, retry); return@launch }
                }
                send(retry.report, token).await()
                if (generation != token) return@launch
                if (stopped) send(CoreCommand.StopPlayback, token).await()
                if (generation != token) return@launch
            }
            // Native memory may already contain the identical report. Persist its authoritative snapshot,
            // without replaying an old session or changing time/identity/membership to force a write.
            if (retryNative || nativeLibraryFailure) send(CoreCommand.RetryLibraryPersistence, token).await()
            // Synchronous Success is not a storage acknowledgement. Only the matching native recovery clears it.
        }
    }
    fun resume() { engine?.play() }
    fun pause() {
        if (mutableState.value.phase == PlaybackPhase.FAILED || engine == null) return
        engine?.pause(); mutableState.value = mutableState.value.copy(phase = PlaybackPhase.PAUSED); report(); updatePosition()
    }
    fun seekTo(positionMs: Long) { engine?.seekTo(positionMs.coerceAtLeast(0)); report(seek = true); updatePosition() }
    fun selectAudio(trackId: String) { engine?.selectAudio(trackId) }
    fun selectSubtitle(trackId: String?) { engine?.selectSubtitle(trackId) }
    fun attachVideo(view: androidx.media3.ui.PlayerView) { (engine as? Media3Engine)?.attachVideo(view) }
    fun detachVideo(view: androidx.media3.ui.PlayerView) { (engine as? Media3Engine)?.detachVideo(view); view.player = null }
    fun stop() = clear(endService = true)
    private fun clear(endService: Boolean) {
        val priorToken = generation
        generation++
        retryJob?.cancel(); retryJob = null
        pendingProgress = null
        synchronousFailure = null
        startup?.cancel(); startup = null
        resolving?.cancel(); resolving = null
        ticker?.cancel(); ticker = null
        subtitleJob?.cancel(); subtitleJob = null
        val outcomeToken = if (endService) generation else priorToken
        mutableState.value = withProgressStatus(PlaybackState())
        report(paused = true, token = outcomeToken)
        engine?.release(); engine = null
        send(CoreCommand.StopPlayback, outcomeToken)
        if (!endService) { activeSelection = null; lastProgress = null }
        if (endService) onStopped()
    }
}
