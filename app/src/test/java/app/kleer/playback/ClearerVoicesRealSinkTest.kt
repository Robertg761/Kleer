// The loudness equalization sink and processor are internal to :playback. Only :app has Robolectric for DefaultAudioSink.
@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package app.kleer.playback

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import kotlin.math.abs

/**
 * Switching Loudness equalization in the middle of a video configures Media3's real DefaultAudioSink again mid-stream.
 * With a source that carries gapless info (MP4 edit list / iTunSMPB, MP3 LAME: encoder delay and padding) that
 * configure must not trim the encoder delay again: that loses real sound and moves the sound early until the next seek.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class ClearerVoicesRealSinkTest {
    private val rate = 48_000
    private val total = 40_960
    private val chunk = 1_024

    /** Frames that come out of the processors (after Media3's trimming) for [total] frames in, switching at [switchAt]. */
    private fun framesOut(delay: Int, padding: Int, switchAt: List<Int>, samples: ShortBuffer? = null): Long {
        var counted = 0L
        val tee = TeeAudioProcessor(object : TeeAudioProcessor.AudioBufferSink {
            override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {}
            override fun handleBuffer(buffer: ByteBuffer) {
                counted += buffer.remaining() / 4
                samples?.put(buffer.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer())
            }
        })
        val setting = ClearerVoicesSwitch()
        val voices = ClearerVoicesProcessor(setting)
        val real = DefaultAudioSink.Builder(ApplicationProvider.getApplicationContext())
            .setAudioProcessors(arrayOf<AudioProcessor>(voices, tee)).build()
        val sink = ClearerVoicesSink(real, voices)
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setPcmEncoding(C.ENCODING_PCM_16BIT)
            .setChannelCount(2).setSampleRate(rate).setEncoderDelay(delay).setEncoderPadding(padding).build()
        sink.configure(format, 0, null)
        sink.play()
        var written = 0
        while (written < total) {
            if (written in switchAt) setting.on = !setting.on
            val buffer = ByteBuffer.allocateDirect(chunk * 4).order(ByteOrder.nativeOrder())
            for (i in 0 until chunk) {
                val sample: Short = if ((written + i) % 48 < 24) 24_000 else -24_000
                buffer.putShort(sample).putShort(sample)
            }
            buffer.flip()
            var tries = 0
            while (!sink.handleBuffer(buffer, written * 1_000_000L / rate, 1)) check(tries++ < 10_000) { "the sink never took the buffer" }
            written += chunk
        }
        repeat(20) { sink.playToEndOfStream() }
        sink.reset()
        return counted
    }

    @Test fun switchingOnDuringPlaybackActuallyReducesLoudPcmAtTheSink() {
        val samples = ShortBuffer.allocate(total * 2)
        val start = total / 4
        assertEquals(total.toLong(), framesOut(0, 0, listOf(start), samples))
        // Same loud signal throughout, tapped immediately after the processor in Media3's actual chain.
        assertTrue((0 until start).all { abs(samples[it * 2].toInt()) == 24_000 })
        assertTrue((total - chunk until total).all { abs(samples[it * 2].toInt()) in 3_000..4_000 })
    }

    @Test fun aSwitchLosesNoRealSoundWithEncoderDelayAndPadding() {
        // Media3 trims the delay at the start (its end-padding trim does not show in this harness's count).
        val untouched = framesOut(delay = 1_024, padding = 512, switchAt = emptyList())
        assertEquals((total - 1_024).toLong(), untouched)
        // Switched on half way (same AudioTrack, stereo): before the fix 37 888 came out (1 536 frames, 32 ms, of real
        // sound lost and the sound 21 ms early from then on). Now the delay is not trimmed again (no shift in sync);
        // only the 512 frames Media3 held back as possible end padding are dropped, once, at the first switch.
        assertEquals(untouched - 512, framesOut(delay = 1_024, padding = 512, switchAt = listOf(total / 2)))
    }

    @Test fun withoutGaplessInfoNothingIsTrimmedEitherWay() {
        assertEquals(total.toLong(), framesOut(delay = 0, padding = 0, switchAt = emptyList()))
        assertEquals(total.toLong(), framesOut(delay = 0, padding = 0, switchAt = listOf(total / 4)))
    }
}
