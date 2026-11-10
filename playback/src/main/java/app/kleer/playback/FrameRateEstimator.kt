@file:androidx.annotation.OptIn(UnstableApi::class)

package app.kleer.playback

import android.media.MediaFormat
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Measures a constant frame rate from the presentation times of rendered frames, for sources that
 * declare none (TS/IPTV, AVI, MPG, MKV without DefaultDuration, HLS without FRAME-RATE). Only one of
 * the standard rates is ever reported, and only after [minSpanUs] of regular frames gave the same
 * answer twice. Timestamps going backwards or jumping (seeks, discontinuities) start a new window;
 * dropped frames (gaps of 2-4 frames) still count. Irregular spacing (VFR, telecine cadence, jitter)
 * reports nothing. Single-threaded and allocation-free per frame.
 */
internal class FrameRateEstimator(private val minSpanUs: Long = 3_000_000, private val capacity: Int = 600,
    private val evaluateEvery: Int = 12) {
    private val times = LongArray(capacity)
    private val scratch = LongArray(capacity)
    private var first = 0
    private var count = 0
    private var sinceEvaluation = 0
    private var candidate = 0f
    private var agreeing = 0

    fun reset() { first = 0; count = 0; sinceEvaluation = 0; candidate = 0f; agreeing = 0 }

    fun onFrame(presentationTimeUs: Long): Float? {
        if (count > 0) {
            val delta = presentationTimeUs - at(count - 1)
            if (delta <= 0 || delta > MAX_GAP_US) reset()
        }
        if (count == capacity) { first = (first + 1) % capacity; count-- }
        times[(first + count) % capacity] = presentationTimeUs
        count++
        if (++sinceEvaluation < evaluateEvery || count < MIN_FRAMES) return null
        if (at(count - 1) - at(0) < minSpanUs && count < capacity) return null
        sinceEvaluation = 0
        val rate = evaluate()
        if (rate == null) { agreeing = 0; return null }
        if (rate == candidate) agreeing++ else { candidate = rate; agreeing = 1 }
        return if (agreeing >= 2) rate else null
    }

    private fun at(index: Int) = times[(first + index) % capacity]

    private fun evaluate(): Float? {
        val deltas = count - 1
        for (i in 0 until deltas) scratch[i] = at(i + 1) - at(i)
        java.util.Arrays.sort(scratch, 0, deltas)
        val base = scratch[deltas / 2]
        if (base < 4_000 || base > 100_000) return null
        // Absorbs millisecond timestamp rounding (MKV's alternating 41/42 ms) without accepting jitter.
        val tolerance = max(1_500.0, base * 0.03)
        var frames = 0L
        var elapsed = 0L
        var irregular = 0
        for (i in 0 until deltas) {
            val delta = at(i + 1) - at(i)
            val k = (delta + base / 2) / base
            if (k < 1 || k > 4 || abs(delta - k * base) > tolerance * sqrt(k.toDouble())) { irregular++; continue }
            frames += k
            elapsed += delta
        }
        if (irregular * 20 > deltas || elapsed <= 0) return null
        // Summing whole runs of deltas averages away per-frame rounding; the result must still land
        // on a standard rate, which also rejects a glitch that slipped through the checks above.
        return standardFrameRate((frames * 1e6 / elapsed).toFloat())
    }

    private companion object {
        const val MAX_GAP_US = 250_000L
        const val MIN_FRAMES = 30
    }
}

/**
 * Feeds rendered frames to a [FrameRateEstimator] on the playback thread and reports a measured rate
 * at most once per player: a later re-measurement would blank a TV a second time for little gain.
 * Formats that declare a rate are left to the container path. Nothing may escape into the renderer.
 */
internal class RenderedFrameRateListener(private val deliver: (Float) -> Unit) : VideoFrameMetadataListener {
    private val estimator = FrameRateEstimator()
    private var mimeType: String? = null
    private var width = Format.NO_VALUE
    private var height = Format.NO_VALUE
    private var done = false

    override fun onVideoFrameAboutToBeRendered(presentationTimeUs: Long, releaseTimeNs: Long, format: Format, mediaFormat: MediaFormat?) {
        if (done) return
        try {
            if (format.frameRate in 10f..240f) { estimator.reset(); return }
            if (format.sampleMimeType != mimeType || format.width != width || format.height != height) {
                estimator.reset()
                mimeType = format.sampleMimeType; width = format.width; height = format.height
            }
            val rate = estimator.onFrame(presentationTimeUs) ?: return
            done = true
            deliver(rate)
        } catch (_: RuntimeException) {
            done = true
        }
    }
}
