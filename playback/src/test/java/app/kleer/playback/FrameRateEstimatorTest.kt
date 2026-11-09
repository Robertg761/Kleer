package app.kleer.playback

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import org.junit.Assert.*
import org.junit.Test

class FrameRateEstimatorTest {
    private val rates = listOf(24000.0 / 1001, 24.0, 25.0, 30000.0 / 1001, 30.0, 50.0, 60000.0 / 1001, 60.0)

    /** Presentation times as MKV (millisecond timecodes) or MPEG-TS (90 kHz clock, floored to us) store them. */
    private fun times(rate: Double, seconds: Double, clock: String, startUs: Long = 0): List<Long> =
        (0 until (rate * seconds).toInt()).map { i ->
            val exact = startUs + i * 1e6 / rate
            when (clock) {
                "ms" -> Math.round(exact / 1000) * 1000
                else -> Math.round(exact * 9 / 100) * 100 / 9
            }
        }

    private fun FrameRateEstimator.feed(times: List<Long>): List<Pair<Long, Float>> =
        times.mapNotNull { t -> onFrame(t)?.let { t to it } }

    @Test fun detectsEachStandardRate() {
        for (rate in rates) for (clock in listOf("ms", "90k")) {
            val decisions = FrameRateEstimator().feed(times(rate, 10.0, clock))
            val (at, decided) = decisions.firstOrNull() ?: throw AssertionError("$rate/$clock: no decision")
            assertEquals("$rate/$clock", rate.toFloat(), decided, 1e-4f)
            assertEquals("$rate/$clock snapped", standardFrameRate(rate.toFloat()), decided)
            assertTrue("$rate/$clock decided at $at us", at <= 4_500_000)
            assertTrue("$rate/$clock changed its mind", decisions.all { it.second == decided })
        }
    }

    @Test fun separatesNtscFromIntegerRates() {
        for ((rate, neighbour) in listOf(24000.0 / 1001 to 24f, 24.0 to 24000f / 1001, 60000.0 / 1001 to 60f, 60.0 to 60000f / 1001,
            30000.0 / 1001 to 30f, 30.0 to 30000f / 1001)) {
            val decisions = FrameRateEstimator().feed(times(rate, 30.0, "ms"))
            assertTrue("$rate", decisions.isNotEmpty())
            assertTrue("$rate reported $neighbour", decisions.none { it.second == neighbour })
        }
    }

    @Test fun toleratesDroppedFrames() {
        for (rate in listOf(24000.0 / 1001, 25.0, 60.0)) {
            val dropped = times(rate, 10.0, "ms").filterIndexed { index, _ -> index % 20 != 19 }
            val decisions = FrameRateEstimator().feed(dropped)
            assertEquals("$rate", rate.toFloat(), decisions.first().second, 1e-4f)
            assertTrue(decisions.all { it.second == decisions.first().second })
        }
        // Several frames missing in a row (a decoder hiccup) are still whole frames.
        val burst = times(25.0, 10.0, "90k").filterIndexed { index, _ -> index % 50 !in 10..12 }
        assertEquals(25f, FrameRateEstimator().feed(burst).first().second, 0f)
    }

    @Test fun resetsOnSeekAndBackwardJump() {
        for (jumpUs in listOf(120_000_000L, -5_000_000L)) {
            val estimator = FrameRateEstimator()
            val before = times(24.0, 2.5, "ms", startUs = 10_000_000)
            assertTrue(estimator.feed(before).isEmpty())
            val resumeAt = before.last() + jumpUs
            val after = times(24.0, 10.0, "ms", startUs = resumeAt)
            val decisions = estimator.feed(after)
            assertTrue("$jumpUs decided before a new window", decisions.first().first - resumeAt >= 3_000_000)
            assertEquals(24f, decisions.first().second, 0f)
        }
        // A short forward skip (under the reset limit) is one irregular gap, not five frames: the rate stays exact.
        val base = times(25.0, 2.0, "ms")
        val skip = times(25.0, 3.0, "ms", startUs = base.last() + 200_000)
        assertEquals(25f, FrameRateEstimator().feed(base + skip).first().second, 0f)
    }

    @Test fun rejectsVfrAndOffListRates() {
        val vfr = generateSequence(0L to 0) { (t, i) -> t + listOf(33_000L, 41_000L, 50_000L)[i % 3] to i + 1 }
            .map { it.first }.take(800).toList()
        assertTrue(FrameRateEstimator().feed(vfr).isEmpty())
        // 3:2 pulldown cadence on a 59.94 field clock: 2 and 3 field durations alternate.
        val telecine = generateSequence(0L to 0) { (t, i) -> t + (if (i % 2 == 0) 33_367L else 50_050L) to i + 1 }
            .map { it.first }.take(800).toList()
        assertTrue(FrameRateEstimator().feed(telecine).isEmpty())
        assertTrue(FrameRateEstimator().feed(times(120.0, 30.0, "90k")).isEmpty())
        assertTrue(FrameRateEstimator().feed(times(12.5, 30.0, "90k")).isEmpty())
        assertTrue(FrameRateEstimator().feed(times(48.0, 30.0, "90k")).isEmpty())
        val random = java.util.Random(7)
        val jitter = times(24.0, 30.0, "90k").map { it + random.nextInt(6_001) - 3_000 }
        assertTrue(FrameRateEstimator().feed(jitter).isEmpty())
    }

    @Test fun duplicateTimestampsDoNotCrash() {
        val estimator = FrameRateEstimator()
        val doubled = times(25.0, 5.0, "90k").flatMap { listOf(it, it) }
        assertTrue(estimator.feed(doubled).isEmpty())
        val clean = times(25.0, 6.0, "90k", startUs = doubled.last() + 40_000)
        assertEquals(25f, estimator.feed(clean).first().second, 0f)
        // Extreme inputs are rejected quietly.
        val odd = FrameRateEstimator()
        listOf(Long.MIN_VALUE, Long.MAX_VALUE, 0L, -1L, Long.MAX_VALUE).forEach { odd.onFrame(it) }
        assertTrue(odd.feed((0 until 2_000).map { it * 1_000L }).isEmpty()) // 1000 fps: off the list
    }

    @Test fun ringOverflowStaysBounded() {
        // 240 fps fills the ring before the span is reached; it must neither crash nor report.
        assertTrue(FrameRateEstimator(capacity = 100).feed(times(240.0, 10.0, "90k")).isEmpty())
        assertEquals(25f, FrameRateEstimator(capacity = 100).feed(times(25.0, 10.0, "90k")).first().second, 0f)
    }
}

class RenderedFrameRateListenerTest {
    private fun format(height: Int = 1080, rate: Float = Format.NO_VALUE.toFloat()) =
        Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).setWidth(height * 16 / 9).setHeight(height).setFrameRate(rate).build()

    private fun play(listener: RenderedFrameRateListener, rate: Double, seconds: Double, startUs: Long = 0, format: (Long) -> Format) {
        for (i in 0 until (rate * seconds).toInt()) {
            val t = startUs + Math.round(i * 1e6 / rate)
            listener.onVideoFrameAboutToBeRendered(t, t * 1000, format(t), null)
        }
    }

    @Test fun containerRateSuppressesEstimation() {
        val delivered = mutableListOf<Float>()
        val listener = RenderedFrameRateListener { delivered += it }
        val declared = format(rate = 25f)
        play(listener, 25.0, 20.0) { declared }
        assertTrue(delivered.isEmpty())
    }

    @Test fun deliversOnceWhenStable() {
        val delivered = mutableListOf<Float>()
        val listener = RenderedFrameRateListener { delivered += it }
        val plain = format()
        play(listener, 24.0, 20.0) { plain }
        // A seek and a second stretch of different-looking content do not switch again.
        play(listener, 50.0, 20.0, startUs = 600_000_000) { plain }
        assertEquals(listOf(24f), delivered)
    }

    @Test fun formatChangeResets() {
        var deliveredAt = -1L
        var now = 0L
        val listener = RenderedFrameRateListener { deliveredAt = now }
        val sd = format(720); val hd = format(1080)
        for (i in 0 until 25 * 20) {
            now = i * 40_000L
            listener.onVideoFrameAboutToBeRendered(now, now * 1000, if (now < 2_500_000) sd else hd, null)
        }
        assertTrue("delivered at $deliveredAt", deliveredAt >= 2_500_000 + 3_000_000)
    }

    @Test fun exceptionsNeverEscape() {
        var calls = 0
        val listener = RenderedFrameRateListener { calls++; throw IllegalStateException("boom") }
        val plain = format()
        play(listener, 25.0, 20.0) { plain }
        play(listener, 25.0, 20.0, startUs = 100_000_000) { plain }
        assertEquals(1, calls)
    }
}
