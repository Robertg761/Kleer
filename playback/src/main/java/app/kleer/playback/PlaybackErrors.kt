package app.kleer.playback

import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy

/** What the engine does about a player error before (or instead of) reporting it. */
internal enum class ErrorRecovery {
    /** Report the failure. */
    NONE,
    /** Transient: wait for connectivity/backoff, then prepare again at the same position. */
    REPREPARE,
    /** Live playback fell behind the available window: rejoin the live edge. */
    LIVE_EDGE,
}

internal data class ErrorDecision(val failure: PlaybackFailure, val recovery: ErrorRecovery)

/**
 * Pure mapping from Media3's error code and the innermost HTTP status (if any) to a user-facing
 * failure and an automatic recovery. Kept free of exception types so it is unit-testable.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun classifyPlaybackError(errorCode: Int, httpStatus: Int?, live: Boolean = false, played: Boolean = false): ErrorDecision {
    httpStatus?.let { status ->
        return when (status) {
            // A live segment that already rotated out of the window: rejoin the live edge.
            404, 410 -> if (live) ErrorDecision(PlaybackFailure.EXPIRED, ErrorRecovery.LIVE_EDGE) else ErrorDecision(PlaybackFailure.EXPIRED, ErrorRecovery.NONE)
            401, 403 -> ErrorDecision(PlaybackFailure.EXPIRED, ErrorRecovery.NONE)
            408, 425, 429, 500, 502, 503, 504, 520, 521, 522, 523, 524 -> ErrorDecision(PlaybackFailure.NETWORK, ErrorRecovery.REPREPARE)
            416 -> ErrorDecision(PlaybackFailure.SOURCE, ErrorRecovery.NONE)
            else -> if (status >= 500) ErrorDecision(PlaybackFailure.NETWORK, ErrorRecovery.REPREPARE)
                else ErrorDecision(PlaybackFailure.SOURCE, ErrorRecovery.NONE)
        }
    }
    return when (errorCode) {
        PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> ErrorDecision(PlaybackFailure.SOURCE, ErrorRecovery.LIVE_EDGE)
        PlaybackException.ERROR_CODE_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> ErrorDecision(PlaybackFailure.NETWORK, ErrorRecovery.REPREPARE)
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> ErrorDecision(PlaybackFailure.NETWORK, ErrorRecovery.REPREPARE)
        PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED -> ErrorDecision(PlaybackFailure.CLEARTEXT_BLOCKED, ErrorRecovery.NONE)
        PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE -> ErrorDecision(PlaybackFailure.NOT_MEDIA, ErrorRecovery.NONE)
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> ErrorDecision(PlaybackFailure.EXPIRED, ErrorRecovery.NONE)
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED -> ErrorDecision(PlaybackFailure.FORMAT, ErrorRecovery.NONE)
        // A file that was playing and then reads as damaged was damaged on the way (a connection that carried on with
        // the wrong bytes, a cut-off response): reading it again from here usually works. One that never played is bad.
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ->
            ErrorDecision(PlaybackFailure.SOURCE, if (played) ErrorRecovery.REPREPARE else ErrorRecovery.NONE)
        // The system took the decoder for another app (or a resource-constrained TV); it can be reacquired.
        PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED -> ErrorDecision(PlaybackFailure.CODEC, ErrorRecovery.REPREPARE)
        // Audio output can fail transiently when routes change (HDMI/Bluetooth hand-off, passthrough renegotiation).
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED -> ErrorDecision(PlaybackFailure.AUDIO_OUTPUT, ErrorRecovery.REPREPARE)
        // A decoder that was showing this very stream and then failed (a damaged frame, a display mode or HDR switch)
        // usually works again when reopened. One that never produced a picture is a real incompatibility.
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ->
            ErrorDecision(PlaybackFailure.CODEC, if (played) ErrorRecovery.REPREPARE else ErrorRecovery.NONE)
        in 4000..4999 -> ErrorDecision(PlaybackFailure.CODEC, ErrorRecovery.NONE)
        in 6000..6999 -> ErrorDecision(PlaybackFailure.PROTECTED, ErrorRecovery.NONE)
        in 7000..7999 -> ErrorDecision(PlaybackFailure.CODEC, ErrorRecovery.NONE)
        in 2000..2999 -> ErrorDecision(PlaybackFailure.NETWORK, ErrorRecovery.NONE)
        else -> ErrorDecision(PlaybackFailure.SOURCE, ErrorRecovery.NONE)
    }
}

/** Innermost HTTP status in a Media3 error's cause chain, if the failure was an HTTP response. */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun httpStatusOf(error: Throwable): Int? {
    var cause: Throwable? = error
    var depth = 0
    while (cause != null && depth++ < 16) {
        if (cause is HttpDataSource.InvalidResponseCodeException) return cause.responseCode
        cause = cause.cause
    }
    return null
}

/**
 * Automatic re-prepare budget for one playback. Errors more than [resetAfterMs] after the previous
 * attempt are a new incident and start a fresh budget; a persistent fault cannot loop quickly.
 */
internal class RecoveryBudget(private val maxAttempts: Int = 4, private val resetAfterMs: Long = 60_000) {
    var attempts = 0
        private set
    private var lastAttemptMs: Long? = null

    /** Backoff before the next attempt, or null when the budget is spent. */
    fun nextDelayMs(nowMs: Long, limit: Int = maxAttempts): Long? {
        lastAttemptMs?.let { if (nowMs - it > resetAfterMs) attempts = 0 }
        if (attempts >= minOf(limit, maxAttempts)) return null
        attempts++
        lastAttemptMs = nowMs
        return when (attempts) { 1 -> 500L; 2 -> 2_000L; 3 -> 5_000L; else -> 10_000L }
    }
}

/**
 * Network media loads retry with exponential backoff (and honour Retry-After). While the device is
 * offline they keep retrying, so the player stays BUFFERING with its notification and wake locks,
 * for up to [OFFLINE_GRACE_MS]. Deterministic answers (TLS, DNS while online, cleartext policy, web
 * pages instead of media, dead links) fail at once instead of spinning.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class KleerLoadErrorPolicy(private val adaptive: Boolean, private val network: NetworkMonitor? = null,
    /** The source has shown playback: its server and link are real, so trouble reaching it now is passing trouble. */
    private val established: () -> Boolean = { false },
    nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) :
    DefaultLoadErrorHandlingPolicy(6) {
    private val expired = ExpiredLinkRetries(established, nowMs)
    override fun getMinimumLoadableRetryCount(dataType: Int): Int {
        val offline = network?.offlineForMs
        if (offline != null && offline < OFFLINE_GRACE_MS) return Int.MAX_VALUE
        // Just reconnected: errors counted while offline get extra room before they surface, but a
        // bounded amount (adaptive loads capture this count when they start; never buffer forever).
        if (offline == null && network?.unsettled == true) return super.getMinimumLoadableRetryCount(dataType) + 6
        return super.getMinimumLoadableRetryCount(dataType)
    }

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val error = loadErrorInfo.exception
        val online = network?.online != false
        transportFailure(error, network?.unsettled != true)?.let { failure ->
            // DNS hiccups and reset TLS handshakes are often transient: a few backed-off retries first.
            // Certificate problems, cleartext policy and web pages instead of media are final at once.
            val transient = isPassingTransportFailure(failure, error)
            // A name that stops resolving or a handshake that is reset while the film is playing is the network, not
            // the server: giving up here would end playback when the buffer ran out, minutes after a ten-second blip.
            if (transient && established()) return backoffMs(loadErrorInfo.errorCount)
            return if (transient && loadErrorInfo.errorCount <= 3) backoffMs(loadErrorInfo.errorCount) else C.TIME_UNSET
        }
        if (error is HttpDataSource.InvalidResponseCodeException) {
            val status = error.responseCode
            // Addon resolver URLs re-resolve on every request, so one quick retry heals an expired CDN link.
            if (status in setOf(401, 403, 410) || (!adaptive && status == 404)) return expired.nextDelayMs() ?: C.TIME_UNSET
            if (status == 416) return C.TIME_UNSET
            if (status == 429 || status == 503) {
                retryAfterMs(error.headerFields["Retry-After"] ?: error.headerFields["retry-after"])?.let { return it }
            }
        }
        val base = super.getRetryDelayMsFor(loadErrorInfo)
        if (base == C.TIME_UNSET) return base
        if (!online) return 1_500
        return backoffMs(loadErrorInfo.errorCount)
    }
}

/** DNS failures and reset TLS handshakes come and go with the network; a bad certificate or a blocked scheme does not. */
internal fun isPassingTransportFailure(failure: PlaybackFailure, error: Throwable): Boolean =
    failure == PlaybackFailure.HOST_NOT_FOUND || failure == PlaybackFailure.SECURE_CONNECTION && !isCertificateProblem(error)

/**
 * Whether a dead-link answer (401, 403, 404, 410) gets another quick try. The resolver hands out a fresh link on every
 * request, so one try heals an expired link; a source that was playing gets three, spread over a few seconds, for a
 * provider that stumbles. Counted here rather than by the load's own error count: an expired link usually shows up
 * right after its connection was cut, that cut is an error too, and counting both gave up on the first dead-link
 * answer. Answers more than [incidentMs] apart are separate incidents. Called on loader threads.
 */
internal class ExpiredLinkRetries(private val established: () -> Boolean, private val nowMs: () -> Long,
    private val incidentMs: Long = 30_000) {
    private var sinceMs = Long.MIN_VALUE
    private var retries = 0
    /** The wait before the next try, or null when this incident has had its tries. */
    @Synchronized fun nextDelayMs(): Long? {
        val now = nowMs()
        if (sinceMs == Long.MIN_VALUE || now - sinceMs > incidentMs) { sinceMs = now; retries = 0 }
        if (retries >= (if (established()) 3 else 1)) return null
        return when (++retries) { 1 -> 250L; 2 -> 2_000L; else -> 4_000L }
    }
}

internal fun backoffMs(errorCount: Int): Long = (1_000L shl (errorCount - 1).coerceIn(0, 3)).coerceAtMost(8_000L)

internal fun retryAfterMs(values: List<String>?): Long? =
    values?.firstOrNull()?.trim()?.toLongOrNull()?.takeIf { it >= 0 }?.let { (it * 1_000).coerceIn(500, 15_000) }

internal fun isCertificateProblem(error: Throwable): Boolean {
    var cause: Throwable? = error
    var depth = 0
    while (cause != null && depth++ < 16) {
        if (cause is javax.net.ssl.SSLPeerUnverifiedException || cause is java.security.cert.CertificateException) return true
        cause = cause.cause
    }
    return false
}

/** A redirect from an https origin to plain http was refused. */
internal class InsecureRedirectException : java.io.IOException("Refusing an https to http redirect")

/**
 * Transport failures that retrying cannot fix, with the message the user needs. Walks the whole
 * cause chain because Media3 and OkHttp wrap the root exception several times.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun transportFailure(error: Throwable, online: Boolean): PlaybackFailure? {
    var cause: Throwable? = error
    var depth = 0
    while (cause != null && depth++ < 16) {
        when {
            cause is InsecureRedirectException -> return PlaybackFailure.INSECURE_REDIRECT
            cause is HttpDataSource.InvalidContentTypeException -> return PlaybackFailure.NOT_MEDIA
            cause is HttpDataSource.HttpDataSourceException &&
                cause.reason == androidx.media3.common.PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED -> return PlaybackFailure.CLEARTEXT_BLOCKED
            cause is java.net.UnknownServiceException && cause.message?.contains("CLEARTEXT", ignoreCase = true) == true ->
                return PlaybackFailure.CLEARTEXT_BLOCKED
            cause is javax.net.ssl.SSLHandshakeException || cause is javax.net.ssl.SSLPeerUnverifiedException ||
                cause is java.security.cert.CertificateException -> return if (online) PlaybackFailure.SECURE_CONNECTION else null
            cause is java.net.UnknownHostException -> return if (online) PlaybackFailure.HOST_NOT_FOUND else null
        }
        cause = cause.cause
    }
    return null
}

/**
 * Buffer size for a heap of [maxHeapBytes], or null to keep Media3's default (about 144 MB, which is only some
 * 14 seconds of an 80 Mbit/s remux). Up to two fifths of the heap, capped at 320 MB; the app asks for a large heap.
 */
internal fun bufferTargetBytes(maxHeapBytes: Long): Int? {
    val target = minOf(maxHeapBytes / 5 * 2, 320L * 1024 * 1024)
    return if (target <= 160L * 1024 * 1024) null else target.toInt()
}

/** How far ahead the buffer is kept at low bitrates, where the byte budget is never the limit. */
internal const val BUFFER_AHEAD_MS = 120_000

/**
 * Media3's defaults, with a larger byte budget where memory allows and up to two minutes buffered at low bitrates.
 * The buffer is topped up continuously (minimum equal to maximum, as in Media3's own default) rather than filled to two
 * minutes and left to drain to fifty seconds: that left the connection unread for seventy seconds at a time, and a
 * debrid server that is not read for about a minute carries on with the wrong bytes (see [StaleConnectionGuard]).
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun kleerLoadControl(maxHeapBytes: Long): androidx.media3.exoplayer.DefaultLoadControl {
    val builder = androidx.media3.exoplayer.DefaultLoadControl.Builder()
    val target = bufferTargetBytes(maxHeapBytes) ?: return builder.build()
    return builder.setTargetBufferBytes(target)
        .setBufferDurationsMs(BUFFER_AHEAD_MS, BUFFER_AHEAD_MS,
            androidx.media3.exoplayer.DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
            androidx.media3.exoplayer.DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS)
        .build()
}

/**
 * Says when an open download has gone unread for too long to trust. Measured against Real-Debrid on 2026-11-11: a
 * response left unread for 75 seconds resumed with bytes that differ from the file (the first megabytes, already in
 * flight, are right; what follows is not), while 20 and 40 seconds were harmless. Nothing in HTTP reports it, so the
 * player met it as a malformed file a minute or two after any long pause. Past [maxIdleMs] the caller asks for the
 * rest of the file on a fresh connection instead.
 */
internal class StaleConnectionGuard(private val maxIdleMs: Long = 30_000, private val nowMs: () -> Long) {
    private var lastReadMs = Long.MIN_VALUE
    /** A connection was opened, or a read on it returned. */
    fun touched() { lastReadMs = nowMs() }
    /** True when the next read would continue a connection left idle for longer than is safe. */
    fun stale(): Boolean = lastReadMs != Long.MIN_VALUE && nowMs() - lastReadMs > maxIdleMs
}
