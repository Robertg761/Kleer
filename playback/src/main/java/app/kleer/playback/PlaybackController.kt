package app.kleer.playback

import app.kleer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class Seekability { UNKNOWN, SEEKABLE, UNSEEKABLE }
enum class PlaybackPhase { IDLE, RESOLVING, BUFFERING, PLAYING, PAUSED, ENDED, FAILED }
enum class PlaybackFailure(val message: String) {
    UNSUPPORTED_NZB("Usenet playback is not supported in this build."),
    UNSUPPORTED_SOURCE("This source is not supported in this build."),
    MISSING_IDENTITY("Return to the title and choose this episode again."),
    EXPIRED("This link expired. Choose a fresh source."),
    NETWORK("The source could not be reached. Try another source."),
    CODEC("This TV can't play this file's video. Choose another source."),
    DOLBY_VISION("This TV can't play this Dolby Vision file. Choose a source without DV or DoVi in its name."),
    CORE_STARTUP("Playback history could not start. Retry this source."),
    SOURCE("This source could not be played. Choose another source."),
    TORRENT_STORAGE("There is not enough storage for this torrent. Free some space and retry."),
    TORRENT_FILE("The selected torrent file is unavailable. Choose another source."),
    TORRENT_NATIVE("This torrent could not be read. Retry or choose another source."),
    TORRENT_RELEASE("The previous torrent could not be stopped safely. Restart Kleer before retrying.")
}
enum class TorrentPlaybackStatus { FINDING_PEERS, BUFFERING, READY, STALLED, PAUSED }
data class PlaybackTrack(val id: String, val label: String, val selected: Boolean = false, val language: String? = null)
data class PlaybackState(val phase: PlaybackPhase = PlaybackPhase.IDLE, val positionMs: Long = 0,
    val durationMs: Long = 0, val audio: List<PlaybackTrack> = emptyList(), val subtitles: List<PlaybackTrack> = emptyList(),
    val failure: PlaybackFailure? = null, val progressFailure: CoreErrorCategory? = null, val canRetryProgress: Boolean = false,
    val sourceStatus: TorrentPlaybackStatus? = null, val playWhenReady: Boolean = false,
    val preferences: PlaybackPreferences = PlaybackPreferences(), val effectiveSpeed: Float = 1f,
    val canSetSpeed: Boolean = false, val seekability: Seekability = Seekability.UNKNOWN,
    val bufferedPositionMs: Long = 0, val sourceGeneration: Long = 0, val capabilitiesKnown: Boolean = false)
sealed interface EngineEvent {
    data class Parameters(val speed: Float) : EngineEvent
    data class Capabilities(val canSetSpeed: Boolean, val seekability: Seekability) : EngineEvent
    data object PositionDiscontinuity : EngineEvent
    data object Buffering : EngineEvent
    data object Playing : EngineEvent
    data object Paused : EngineEvent
    data object Ended : EngineEvent
    data object Stopped : EngineEvent
    class Tracks(val audio: List<PlaybackTrack>, val subtitles: List<PlaybackTrack>) : EngineEvent
    class Failed(val failure: PlaybackFailure) : EngineEvent
    class SourceStatus(val status: TorrentPlaybackStatus) : EngineEvent
    class PlayIntent(val playWhenReady: Boolean) : EngineEvent
}
class ExternalSubtitle(val id: String, val language: String, val url: String) {
    override fun toString() = "ExternalSubtitle([private])"
}
class PlaybackRequest(val selection: SelectedStream, val subtitles: List<ExternalSubtitle>,
    val resumeMs: Long = selection.resumeMs, val playWhenReady: Boolean = true,
    val options: PlaybackOptions = PlaybackOptions()) {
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
    val sleepTimer = PlaybackSleepTimer(scope, { pause() })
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
    private var retryJob: Job? = null
    private var activeSelection: SelectedStream? = null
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
        val current = engine
        val position = if (current?.progressReady == true) current.positionMs else mutableState.value.positionMs
        val duration = current?.takeIf { it.progressReady }?.durationMs?.takeIf { it > 0 }
        seekTo(seekTarget(position, deltaMs, duration))
    }
    fun play(selection: SelectedStream) {
        clear(endService = false)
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
        desiredPlaying = true
        mutableState.value = withProgressStatus(PlaybackState(PlaybackPhase.RESOLVING, selection.resumeMs, playWhenReady = true, preferences = mutableState.value.preferences, effectiveSpeed = mutableState.value.effectiveSpeed, sourceGeneration = generation))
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
                created.bindSessionControls(
                    seekTo = { position -> if (generation == token && engine === created) seekTo(position) },
                    seekBy = { delta -> if (generation == token && engine === created) seekBy(delta) },
                )
                if (generation != token || engine !== created) return@launch
                created.updateSeekStep(mutableState.value.preferences.seekStepMs)
                if (generation != token || engine !== created) return@launch
                videoView?.let { (created as? Media3Engine)?.attachVideo(it) }
                if (generation != token || engine !== created) return@launch
                val request = PlaybackRequest(selection, streamSubtitles(selection.stream), mutableState.value.positionMs,
                    desiredPlaying, mutableState.value.preferences.options)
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
                    val tracks = try { subtitleResolver.resolve(selection.type, selection.videoId, selection.stream) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { emptyList() }
                    if (generation == token && engine === created) created.addSubtitles(tracks)
                }
                ticker = scope.launch {
                    var samples = 0
                    while (isActive) {
                        delay(500)
                        if (generation != token || engine !== created) break
                        updatePosition()
                        if (++samples == 10) { samples = 0; report() }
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
    private fun failStartup(selection: SelectedStream, token: Long) {
        if (generation != token) return
        clear(endService = true,
            retained = mutableState.value.copy(phase = PlaybackPhase.FAILED, failure = PlaybackFailure.CORE_STARTUP, playWhenReady = false))
    }
    private fun onEvent(event: EngineEvent) {
        if (event == EngineEvent.Stopped) { stop(); return }
        if (event is EngineEvent.Failed || event == EngineEvent.Ended) {
            updatePosition()
            clear(endService = true, retained = mutableState.value.copy(
                phase = if (event is EngineEvent.Failed) PlaybackPhase.FAILED else PlaybackPhase.ENDED,
                failure = (event as? EngineEvent.Failed)?.failure, playWhenReady = false), ended = event == EngineEvent.Ended)
            return
        }
        if (event is EngineEvent.PlayIntent) desiredPlaying = event.playWhenReady
        if (event == EngineEvent.Playing) desiredPlaying = true
        mutableState.value = when (event) {
            is EngineEvent.Parameters -> if (event.speed.isFinite() && event.speed > 0f) {
                // Actual speed feedback does not acknowledge a fit choice still awaiting application.
                engineOptions?.let { it.applied = it.applied.copy(speed = event.speed) }
                mutableState.value.copy(effectiveSpeed = event.speed,
                    preferences = mutableState.value.preferences.copy(options = mutableState.value.preferences.options.copy(speed = event.speed)))
            } else mutableState.value
            is EngineEvent.Capabilities -> mutableState.value.copy(canSetSpeed = event.canSetSpeed, seekability = event.seekability, capabilitiesKnown = true)
            EngineEvent.PositionDiscontinuity -> mutableState.value
            EngineEvent.Buffering -> mutableState.value.copy(phase = if (desiredPlaying) PlaybackPhase.BUFFERING else PlaybackPhase.PAUSED)
            EngineEvent.Playing -> mutableState.value.copy(phase = PlaybackPhase.PLAYING, playWhenReady = true)
            EngineEvent.Paused -> mutableState.value.copy(phase = PlaybackPhase.PAUSED)
            EngineEvent.Ended -> mutableState.value.copy(phase = PlaybackPhase.ENDED)
            EngineEvent.Stopped -> mutableState.value
            is EngineEvent.Failed -> mutableState.value.copy(phase = PlaybackPhase.FAILED, failure = event.failure)
            is EngineEvent.Tracks -> mutableState.value.copy(audio = event.audio, subtitles = event.subtitles)
            is EngineEvent.SourceStatus -> mutableState.value.copy(sourceStatus = event.status)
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
    private fun updatePosition() { engine?.takeIf { it.progressReady }?.let { mutableState.value = mutableState.value.copy(positionMs = it.positionMs.coerceAtLeast(0), durationMs = it.durationMs.coerceAtLeast(0), bufferedPositionMs = it.bufferedPositionMs.coerceAtLeast(0)) } }
    private fun report(seek: Boolean = false, ended: Boolean = false, paused: Boolean = mutableState.value.phase != PlaybackPhase.PLAYING, token: Long = generation): Deferred<CoreCommandResult>? = engine?.takeIf { it.progressReady }?.let {
        val report = CoreCommand.ReportPlayback(it.positionMs.coerceAtLeast(0), it.durationMs.coerceAtLeast(0), paused, seek, ended)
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
        if (mutableState.value.phase in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED)) return
        val token = generation
        val current = engine
        desiredPlaying = true
        mutableState.value = mutableState.value.copy(playWhenReady = true)
        current?.play()
        if (generation != token || engine !== current) return
        if (current?.progressReady != true) mutableState.value = mutableState.value.copy(
            phase = if (mutableState.value.capabilitiesKnown) PlaybackPhase.BUFFERING else PlaybackPhase.RESOLVING)
    }
    /** A completed video is a fresh viewing session, even if its prior report is still being saved. */
    fun replay() {
        if (mutableState.value.phase != PlaybackPhase.ENDED) return
        activeSelection?.let { play(it.withResume(0)) }
    }
    fun pause() {
        if (mutableState.value.phase in setOf(PlaybackPhase.IDLE, PlaybackPhase.FAILED, PlaybackPhase.ENDED)) return
        val token = generation
        val current = engine
        desiredPlaying = false
        mutableState.value = mutableState.value.copy(playWhenReady = false)
        current?.pause()
        if (generation != token || engine !== current) return
        mutableState.value = mutableState.value.copy(phase = PlaybackPhase.PAUSED); report(); updatePosition()
    }
    fun seekTo(positionMs: Long) {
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
    /** Capture the current position before stop clears the player and invalidates its callbacks. */
    fun stopForSourcePicker(): Long {
        val ended = mutableState.value.phase == PlaybackPhase.ENDED
        updatePosition()
        val position = if (ended) 0L else mutableState.value.positionMs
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
        val preferences = state.value.preferences
        updatePreferences(preferences.copy(options = preferences.options.copy(preferredSubtitleLanguage = null, subtitlesEnabled = true)))
        if (generation == token && engine === current) current?.selectSubtitleAutomatically()
    }
    fun selectSubtitle(trackId: String?) {
        val current = engine
        val token = generation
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
    fun stop() = clear(endService = true)
    /** Await final progress and Stop before reading authoritative resume for a reopened import. */
    suspend fun awaitStopped(): CoreCommandResult {
        // Capture this shutdown; a later playback cannot redirect an already waiting import.
        val acknowledged = shutdownAcknowledgment
        return acknowledged?.await() ?: CoreCommandResult.Success
    }
    private fun clear(endService: Boolean, retained: PlaybackState? = null, ended: Boolean = false) {
        sleepTimer.schedule(null)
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
        val outcomeToken = if (endService) generation else priorToken
        val previous = mutableState.value
        mutableState.value = withProgressStatus((retained ?: PlaybackState(
            preferences = previous.preferences, effectiveSpeed = previous.effectiveSpeed)).copy(sourceGeneration = generation))
        report(paused = true, ended = ended, token = outcomeToken)?.let { finalReportAcknowledgment = it }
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
        if (!endService) { activeSelection = null; lastProgress = null }
        if (endService) onStopped()
    }
}
