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
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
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

    suspend fun load(subtitle: ExternalSubtitle): CueTimeline<Cue> {
        synchronized(cache) { cache[subtitle.url] }?.let { return it }
        val timeline = withContext(Dispatchers.IO) {
            val fetched = fetch(subtitle.url)
            val decoded = decodeSubtitlePayload(fetched.bytes, fetched.path, fetched.contentType, subtitle.language)
            parse(decoded)
        }
        synchronized(cache) { cache[subtitle.url] = timeline }
        return timeline
    }

    private class Fetched(val bytes: ByteArray, val contentType: String?, val path: String?)

    private suspend fun fetch(url: String): Fetched {
        val parsed = url.toHttpUrlOrNull() ?: throw SubtitlePayloadException("Unsupported subtitle address")
        val call = client.newCall(Request.Builder().url(parsed).get().build())
        val registration = currentCoroutineContext()[Job]?.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) throw SubtitlePayloadException("Subtitle request failed")
                val body = response.body ?: throw SubtitlePayloadException("Empty subtitle")
                if (body.contentLength() > MAX_SUBTITLE_DOWNLOAD_BYTES) throw SubtitlePayloadException("Subtitle is too large")
                val source = body.source()
                val buffer = okio.Buffer()
                while (source.read(buffer, 64 * 1024) != -1L) {
                    if (buffer.size > MAX_SUBTITLE_DOWNLOAD_BYTES) throw SubtitlePayloadException("Subtitle is too large")
                }
                if (buffer.size == 0L) throw SubtitlePayloadException("Empty subtitle")
                return Fetched(buffer.readByteArray(), response.header("Content-Type"), response.request.url.encodedPath)
            }
        } finally {
            registration?.dispose()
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
