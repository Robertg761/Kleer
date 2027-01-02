package app.kleer.playback

import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import app.kleer.playback.torrent.TorrentFile
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Downloads, decodes and parses addon/source subtitles outside the player. A bad subtitle can then
 * never fail video playback, switching needs no media reload, and timing can be shifted freely.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class ExternalSubtitleLoader(private val client: OkHttpClient) {
    private val parsers = DefaultSubtitleParserFactory()
    private val cache = object : LinkedHashMap<String, CueTimeline<Cue>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CueTimeline<Cue>>?) = size > 6
    }

    fun cached(subtitle: ExternalSubtitle): CueTimeline<Cue>? = synchronized(cache) { cache[subtitle.url] }

    /**
     * [local] supplies the bytes instead of an HTTP request (a file inside the torrent). Its URL is
     * content-addressed (info hash and file index), so the cache may reuse it across retries.
     */
    suspend fun load(subtitle: ExternalSubtitle, local: (suspend () -> Fetched)? = null): CueTimeline<Cue> {
        cached(subtitle)?.let { return it }
        val timeline = withContext(Dispatchers.IO) {
            val fetched = if (local != null) local().also {
                if (it.bytes.size > MAX_SUBTITLE_DOWNLOAD_BYTES) throw SubtitlePayloadException("Subtitle is too large")
                if (it.bytes.isEmpty()) throw SubtitlePayloadException("Empty subtitle")
            } else fetch(subtitle.url)
            parse(decodeSubtitlePayload(fetched.bytes, fetched.path, fetched.contentType, subtitle.language))
        }
        synchronized(cache) { cache[subtitle.url] = timeline }
        return timeline
    }

    internal class Fetched(val bytes: ByteArray, val contentType: String?, val path: String?)

    private suspend fun fetch(url: String): Fetched {
        val parsed = url.toHttpUrlOrNull() ?: throw SubtitlePayloadException("Unsupported subtitle address")
        val call = client.newCall(Request.Builder().url(parsed).get().build())
        // Cancelling the coroutine cancels the call, which also aborts a body read in progress.
        call.await().use { response ->
            if (!response.isSuccessful) throw SubtitlePayloadException("Subtitle request failed")
            val body = response.body ?: throw SubtitlePayloadException("Empty subtitle")
            if (body.contentLength() > MAX_SUBTITLE_DOWNLOAD_BYTES) throw SubtitlePayloadException("Subtitle is too large")
            val source = body.source()
            val buffer = okio.Buffer()
            while (source.read(buffer, 64 * 1024) != -1L) {
                currentCoroutineContext().ensureActive()
                if (buffer.size > MAX_SUBTITLE_DOWNLOAD_BYTES) throw SubtitlePayloadException("Subtitle is too large")
            }
            if (buffer.size == 0L) throw SubtitlePayloadException("Empty subtitle")
            return Fetched(buffer.readByteArray(), response.header("Content-Type"), response.request.url.encodedPath)
        }
    }

    private fun parse(decoded: DecodedSubtitle): CueTimeline<Cue> {
        val format = Format.Builder().setSampleMimeType(decoded.format.mimeType).build()
        if (!parsers.supportsFormat(format)) throw SubtitlePayloadException("Unsupported subtitle format")
        val entries = ArrayList<CueTimeline.Entry<Cue>>()
        try {
            parsers.create(format).parse(decoded.bytes, SubtitleParser.OutputOptions.allCues()) { cues ->
                if (cues.cues.isEmpty() || cues.startTimeUs == C.TIME_UNSET) return@parse
                val end = if (cues.durationUs == C.TIME_UNSET || cues.endTimeUs == C.TIME_UNSET) cues.startTimeUs + 5_000_000
                    else cues.endTimeUs
                entries += CueTimeline.Entry(cues.startTimeUs, end, cues.cues)
            }
        } catch (error: IOException) { throw error }
        catch (_: RuntimeException) { throw SubtitlePayloadException("Subtitle could not be parsed") }
        val timeline = CueTimeline.build(entries)
        if (timeline.isEmpty) throw SubtitlePayloadException("Subtitle has no cues")
        return timeline
    }
}

/** A torrent subtitle the user chose may wait for a slow swarm; an automatic one gives way to addon subtitles sooner. */
internal const val TORRENT_SUBTITLE_TIMEOUT_MS = 90_000L
internal const val AUTOMATIC_TORRENT_SUBTITLE_TIMEOUT_MS = 20_000L

/**
 * Bytes of a subtitle file inside the torrent, read in the background once start-up is over ([startup]),
 * so it never competes with the first pieces. A read that cannot finish in [timeoutMs] of unpaused time (no
 * peers with the file, a starved swarm) fails like a download would; while [paused] the torrent reads nothing,
 * so that time does not count. Cancelling the caller releases its pieces.
 */
internal fun torrentSubtitleBytes(startup: Deferred<Unit>, file: TorrentFile, read: suspend (TorrentFile, Long, Int) -> ByteArray,
    timeoutMs: Long = TORRENT_SUBTITLE_TIMEOUT_MS, paused: Flow<Boolean> = flowOf(false),
    clock: TimeSource = TimeSource.Monotonic): suspend () -> ExternalSubtitleLoader.Fetched = {
    startup.await()
    if (file.size !in 1..MAX_SUBTITLE_DOWNLOAD_BYTES.toLong()) throw SubtitlePayloadException("Subtitle is too large")
    val bytes = try { withUnpausedTimeoutOrNull(timeoutMs, paused, clock) { read(file, 0, file.size.toInt()) } }
        catch (stopped: CancellationException) {
            // The torrent stopping under a live caller is a failed load, not a silent cancellation.
            currentCoroutineContext().ensureActive()
            throw SubtitlePayloadException("Subtitle read stopped")
        } ?: throw SubtitlePayloadException("Subtitle read timed out")
    // The path's extension and the subtitle's language (legacy code page) guide decoding.
    ExternalSubtitleLoader.Fetched(bytes, null, file.path)
}

/**
 * [block]'s result, or null once it has run for [timeoutMs] while [paused] was false. A paused torrent issues no
 * reads at all (not even of verified pieces), so a pause must not use up a background read's budget: the
 * timer stops while paused and goes on with what is left on resume. Exceptions from [block] propagate.
 */
internal suspend fun <T> withUnpausedTimeoutOrNull(timeoutMs: Long, paused: Flow<Boolean>, clock: TimeSource = TimeSource.Monotonic,
    block: suspend () -> T): T? = coroutineScope {
    val work = async { block() }
    val budget = async {
        var left = timeoutMs.milliseconds
        while (left.isPositive()) {
            paused.firstOrNull { !it }
            val running = clock.markNow()
            // Null: the budget ran out unpaused. A flow that ends never pauses again.
            withTimeoutOrNull(left) { paused.firstOrNull { it } ?: awaitCancellation() } ?: break
            left -= running.elapsedNow()
        }
    }
    select<T?> {
        work.onAwait { budget.cancel(); it }
        budget.onAwait { work.cancel(); null }
    }
}

/**
 * Starts [block] once [previous] (cancelled here) has finished unwinding. A cancelled torrent subtitle read gives
 * its background-read slot back only in its finally blocks on an IO thread; starting the next read before that can
 * find both slots taken (with the video-hash read) and fail. A replacement cancelled while waiting still waits, so
 * quick successive choices stay in order.
 */
internal fun CoroutineScope.launchReplacing(previous: Job?, block: suspend CoroutineScope.() -> Unit): Job {
    previous?.cancel()
    return launch {
        if (previous != null) withContext(NonCancellable) { previous.join() }
        ensureActive()
        block()
    }
}

/**
 * Starts subtitle loads in [scope]. Only a torrent read holds a background-read slot, so only the next torrent read
 * waits for the last one to unwind (launchReplacing). A download holds none and starts at once: a new choice never
 * waits behind a replaced one's stalled body read (up to the client's 30 s read timeout) or its parse.
 */
internal class SubtitleLoads(private val scope: CoroutineScope) {
    private var lastTorrentRead: Job? = null

    fun launch(torrentRead: Boolean, block: suspend CoroutineScope.() -> Unit): Job =
        scope.launchReplacing(lastTorrentRead?.takeIf { torrentRead }, block).also { if (torrentRead) lastTorrentRead = it }

    /** A new torrent session has slots of its own. */
    fun reset() { lastTorrentRead = null }
}

/**
 * A second [SubtitleView] layered over the player's own, fed from a [CueTimeline] at the player's
 * position minus the user's delay. Main thread only.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class ExternalSubtitleOverlay(private val positionMs: () -> Long?) {
    private val handler = Handler(Looper.getMainLooper())
    private var host: PlayerView? = null
    private var view: SubtitleView? = null
    private var timeline: CueTimeline<Cue>? = null
    private var delayUs = 0L
    private var shown: List<Cue>? = null
    private var styler: ((SubtitleView) -> Unit)? = null
    private val tick = object : Runnable {
        override fun run() {
            update()
            if (timeline != null && view != null) handler.postDelayed(this, TICK_MS)
        }
    }

    val active: Boolean get() = timeline != null
    val subtitleView: SubtitleView? get() = view

    fun attach(playerView: PlayerView) {
        if (host === playerView && view != null) return
        detach()
        host = playerView
        val builtIn = playerView.subtitleView
        val parent = builtIn?.parent as? ViewGroup ?: playerView
        val overlay = SubtitleView(playerView.context)
        parent.addView(overlay, if (builtIn != null) parent.indexOfChild(builtIn) + 1 else parent.childCount,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        view = overlay
        styler?.invoke(overlay)
        shown = null
        restart()
    }

    fun detach(playerView: PlayerView? = null) {
        if (playerView != null && host !== playerView) return
        handler.removeCallbacks(tick)
        view?.let { (it.parent as? ViewGroup)?.removeView(it) }
        view = null
        host = null
        shown = null
    }

    fun style(block: (SubtitleView) -> Unit) {
        styler = block
        view?.let(block)
    }

    fun show(next: CueTimeline<Cue>) {
        timeline = next
        shown = null
        restart()
    }

    fun clear() {
        timeline = null
        handler.removeCallbacks(tick)
        shown = null
        view?.setCues(emptyList())
    }

    fun setDelayMs(delayMs: Long) {
        delayUs = delayMs * 1_000
        update()
    }

    /** Re-evaluate now, e.g. after a seek while paused. */
    fun update() {
        val current = timeline ?: return
        val output = view ?: return
        val position = positionMs() ?: return
        val cues = current.at(position * 1_000 - delayUs)
        if (cues !== shown) {
            shown = cues
            output.setCues(cues)
        }
    }

    private fun restart() {
        handler.removeCallbacks(tick)
        if (timeline != null && view != null) handler.post(tick)
    }

    private companion object { const val TICK_MS = 50L }
}

/**
 * Keeps subtitle text inside the visible screen and above on-screen controls. Media3 positions text
 * relative to the (possibly cropped or letterboxed) video frame; this converts a required distance
 * from the bottom of the *view* into the frame-relative padding every [SubtitleView] uses.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class SubtitlePlacement(private val extraViews: () -> List<SubtitleView>) {
    private var host: PlayerView? = null
    private var frame: android.view.View? = null
    private var insetPx = 0
    private val listener = android.view.View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> apply() }

    fun attach(view: PlayerView) {
        if (host === view) { apply(); return }
        detach()
        host = view
        frame = view.subtitleView?.parent as? android.view.View
        view.addOnLayoutChangeListener(listener)
        frame?.takeIf { it !== view }?.addOnLayoutChangeListener(listener)
        apply()
    }

    fun detach(view: PlayerView? = null) {
        if (view != null && host !== view) return
        host?.removeOnLayoutChangeListener(listener)
        frame?.removeOnLayoutChangeListener(listener)
        host = null
        frame = null
    }

    fun setInsetPx(px: Int) {
        if (insetPx == px) return
        insetPx = px.coerceAtLeast(0)
        apply()
    }

    fun apply() {
        val view = host ?: return
        val content = frame ?: return
        val fraction = subtitleBottomFraction(view.height, content.top, content.bottom, insetPx) ?: return
        view.subtitleView?.setBottomPaddingFraction(fraction)
        extraViews().forEach { it.setBottomPaddingFraction(fraction) }
    }
}

/**
 * Bottom padding (fraction of the frame height) so text sits at the default 8% of the frame, but
 * never below 8% of the view (cropped video) and never under controls covering [insetPx] of the view.
 */
internal fun subtitleBottomFraction(viewHeight: Int, frameTop: Int, frameBottom: Int, insetPx: Int): Float? {
    val frameHeight = frameBottom - frameTop
    if (viewHeight <= 0 || frameHeight <= 0) return null
    val default = SUBTITLE_DEFAULT_BOTTOM_FRACTION * frameHeight
    // Positive when letterboxed (frame ends above the view bottom), negative when cropped below it.
    val gapBelowFrame = viewHeight - frameBottom
    val requiredFromViewBottom = if (insetPx > 0) insetPx + 0.03f * viewHeight else SUBTITLE_DEFAULT_BOTTOM_FRACTION * viewHeight
    val padding = maxOf(default, requiredFromViewBottom - gapBelowFrame)
    return (padding / frameHeight).coerceIn(0f, 0.85f)
}

internal const val SUBTITLE_DEFAULT_BOTTOM_FRACTION = 0.08f
