package app.kleer.playback

import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.audio.AudioSink
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class ClearerVoicesTest {
    private val rate = 48_000

    /** Interleaved 16-bit PCM from per-channel generators of the frame index. */
    private fun pcm16(frames: Int, channels: Int, sample: (frame: Int, channel: Int) -> Double): ByteBuffer {
        val data = ByteBuffer.allocateDirect(frames * channels * 2).order(ByteOrder.nativeOrder())
        for (f in 0 until frames) for (c in 0 until channels) data.putShort((sample(f, c) * 32768).toInt().coerceIn(-32768, 32767).toShort())
        data.flip()
        return data
    }

    private fun pcmFloat(frames: Int, channels: Int, sample: (frame: Int, channel: Int) -> Double): ByteBuffer {
        val data = ByteBuffer.allocateDirect(frames * channels * 4).order(ByteOrder.nativeOrder())
        for (f in 0 until frames) for (c in 0 until channels) data.putFloat(sample(f, c).toFloat())
        data.flip()
        return data
    }

    private fun run(dsp: ClearerVoicesDsp, input: ByteBuffer, float: Boolean = false): ByteBuffer {
        val bytes = if (float) 4 else 2
        val frames = input.remaining() / (bytes * dsp.inputChannels)
        val out = ByteBuffer.allocateDirect(frames * bytes * dsp.outputChannels).order(ByteOrder.nativeOrder())
        dsp.process(input, out, float)
        out.flip()
        return out
    }

    private fun samples16(buffer: ByteBuffer) = ShortArray(buffer.remaining() / 2) { buffer.getShort(buffer.position() + it * 2) }
    private fun samplesFloat(buffer: ByteBuffer) = FloatArray(buffer.remaining() / 4) { buffer.getFloat(buffer.position() + it * 4) }
    private fun sine(frame: Int, db: Double, hz: Double = 1_000.0) = Math.pow(10.0, db / 20) * sin(2 * PI * hz * frame / 48_000)
    private fun rmsDb(values: List<Double>) = 20 * log10(sqrt(values.sumOf { it * it } / values.size))

    /** A processor at full effect (the fade-in over). */
    private fun full(channels: Int) = ClearerVoicesDsp(rate, channels).apply { reset(mixAt = 1f) }

    @Test fun silenceStaysSilence() {
        for (channels in listOf(1, 2, 6, 8)) {
            val out = samples16(run(full(channels), pcm16(4_800, channels) { _, _ -> 0.0 }))
            assertTrue("$channels channels", out.all { it == 0.toShort() })
            val floats = samplesFloat(run(full(channels), pcmFloat(4_800, channels) { _, _ -> 0.0 }, float = true))
            assertTrue(floats.all { it == 0f })
        }
    }

    @Test fun fullScaleInputNeverGoesPastFullScale() {
        // Worst cases: full-scale square waves on every channel, so the downmix sums far past full scale.
        for (channels in listOf(1, 2, 6, 8)) {
            val square = { f: Int, _: Int -> if ((f / 24) % 2 == 0) 1.0 else -1.0 }
            val out = samples16(run(full(channels), pcm16(48_000, channels, square)))
            assertTrue(out.isNotEmpty())
            val floats = samplesFloat(run(full(channels), pcmFloat(48_000, channels, square), float = true))
            assertTrue("$channels channels: ${floats.maxOf { abs(it) }}", floats.all { abs(it) <= 1f })
            // After the first instant of the attack, the limiter holds the ceiling.
            assertTrue(floats.drop(channels * 10).all { abs(it) <= ClearerVoicesDsp.CEILING + 1e-4f })
        }
    }

    @Test fun quietSpeechComesOutLouderAndLoudSoundNotLouder() {
        val quiet = samplesFloat(run(full(2), pcmFloat(48_000, 2) { f, _ -> sine(f, -40.0) }, float = true))
        val quietDb = rmsDb(quiet.drop(9_600).map { it.toDouble() })
        assertTrue("quiet: $quietDb dB", quietDb > -43.0 + 5) // a −40 dBFS sine is −43 dB RMS; +6 dB lift
        val loud = samplesFloat(run(full(2), pcmFloat(48_000, 2) { f, _ -> sine(f, -1.0) }, float = true))
        val loudDb = rmsDb(loud.drop(9_600).map { it.toDouble() })
        assertTrue("loud: $loudDb dB", loudDb < -4.0 - 3) // −1 dBFS sine is −4 dB RMS; it comes out quieter
        assertTrue("the gap between them shrinks", loudDb - quietDb < 39.0 - 15)
    }

    @Test fun theCentreIsRaisedByTheDesignedAmountInTheDownmix() {
        fun leftOut(channel: Int): Double {
            val out = samplesFloat(run(full(6), pcmFloat(24_000, 6) { f, c -> if (c == channel) sine(f, -30.0) else 0.0 }, float = true))
            return rmsDb(out.toList().chunked(2).drop(4_800).map { it[0].toDouble() })
        }
        val centreOverFront = leftOut(2) - leftOut(0)
        // The usual downmix puts the centre 3 dB under a front channel; here it is CENTRE_BOOST_DB above that.
        assertEquals(-3.0 + ClearerVoicesDsp.CENTRE_BOOST_DB, centreOverFront, 0.1)
        // The LFE is left out, as in the usual downmix.
        assertTrue(leftOut(3) < -120)
    }

    @Test fun buffersSplitAnywhereGiveTheSameSound() {
        val signal = { f: Int, c: Int -> sine(f, if (f < 20_000) -35.0 else -3.0, 440.0 + c * 110) }
        val whole = samples16(run(full(6), pcm16(48_000, 6, signal)))
        val split = full(6)
        val all = pcm16(48_000, 6, signal)
        val pieces = mutableListOf<Short>()
        var at = 0
        val sizes = listOf(1, 7, 333, 1_024, 4_801, 17)
        var index = 0
        while (at < 48_000) {
            val frames = minOf(sizes[index++ % sizes.size], 48_000 - at)
            val piece = all.duplicate().order(ByteOrder.nativeOrder())
            piece.position(at * 12); piece.limit((at + frames) * 12)
            pieces += samples16(run(split, piece.slice().order(ByteOrder.nativeOrder()))).asList()
            at += frames
        }
        assertArrayEquals(whole, pieces.toShortArray())
        // And no step bigger than the signal itself can make, where the level jumps.
        val left = whole.toList().chunked(2).map { it[0].toInt() }
        assertTrue(left.zipWithNext().all { (a, b) -> abs(a - b) < 32768 * 0.2 })
    }

    @Test fun aResetForgetsEverythingButWhereTheFadeStands() {
        val loudThenQuiet = full(2)
        run(loudThenQuiet, pcm16(24_000, 2) { f, _ -> sine(f, -1.0) })
        loudThenQuiet.reset()
        val after = samples16(run(loudThenQuiet, pcm16(9_600, 2) { f, _ -> sine(f, -40.0) }))
        val fresh = samples16(run(full(2), pcm16(9_600, 2) { f, _ -> sine(f, -40.0) }))
        assertArrayEquals(fresh, after)
    }

    @Test fun itFadesInFromTheUntouchedSoundAndOutAgain() {
        val dsp = ClearerVoicesDsp(rate, 2).apply { reset(mixAt = 0f) }
        val input = pcm16(48_000, 2) { f, _ -> sine(f, -40.0) }
        val inputSamples = samples16(input)
        val out = samples16(run(dsp, input))
        // The first block passes as it came: no jump in loudness when switched on.
        assertArrayEquals(inputSamples.copyOfRange(0, 32), out.copyOfRange(0, 32))
        assertEquals(1f, dsp.mix)
        dsp.target = 0f
        val fadedOut = pcm16(48_000, 2) { f, _ -> sine(f, -40.0) }
        val tail = samples16(run(dsp, fadedOut))
        assertTrue(dsp.faded)
        // Faded out, stereo passes exactly as it came (16-bit in, 16-bit out).
        assertArrayEquals(samples16(pcm16(48_000, 2) { f, _ -> sine(f, -40.0) }).copyOfRange(80_000, 96_000), tail.copyOfRange(80_000, 96_000))
    }

    @Test fun theStaticCurve() {
        assertEquals(ClearerVoicesDsp.MAKEUP_DB, ClearerVoicesDsp.gainDb(0.01f), 0.01f) // −40 dBFS
        assertEquals(0f, ClearerVoicesDsp.gainDb(0f), 0f)
        assertEquals(0f, ClearerVoicesDsp.gainDb(1e-4f), 0.01f) // −80 dBFS: room noise is not lifted
        assertTrue(ClearerVoicesDsp.gainDb(1f) < -9f) // full scale comes down
        assertEquals(ClearerVoicesDsp.MAKEUP_DB, ClearerVoicesDsp.gainDb(Math.pow(10.0, -24 / 20.0).toFloat()), 0.01f)
    }

    // The Media3 side: when the processor is in the sink's chain.

    private val setting = ClearerVoicesSwitch()
    private val processor = ClearerVoicesProcessor(setting)
    private fun format(channels: Int, encoding: Int = C.ENCODING_PCM_16BIT) = AudioProcessor.AudioFormat(rate, channels, encoding)

    @Test fun offOrUnsupportedIsLeftOutOfTheChain() {
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, processor.configure(format(6)))
        assertFalse(processor.isActive)
        setting.on = true
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, processor.configure(format(2, C.ENCODING_PCM_24BIT)))
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, processor.configure(format(3)))
        assertFalse(processor.isActive)
        assertEquals(format(2), processor.configure(format(6)))
        assertEquals(format(2, C.ENCODING_PCM_FLOAT), processor.configure(format(8, C.ENCODING_PCM_FLOAT)))
        assertEquals(format(1), processor.configure(format(1)))
    }

    @Test fun switchingAsksForTheSinkToBeConfiguredAgainOnceAndFadesOutFirst() {
        processor.configure(format(2)); processor.flush()
        assertFalse(processor.needsReconfigure())
        setting.on = true
        assertTrue(processor.needsReconfigure())
        processor.configure(format(2)); processor.flush()
        assertTrue(processor.isActive)
        assertFalse(processor.needsReconfigure())
        processor.queueInput(pcm16(48_000, 2) { f, _ -> sine(f, -40.0) })
        assertEquals(96_000 * 2, processor.output.remaining())
        setting.on = false
        processor.queueInput(pcm16(4_800, 2) { f, _ -> sine(f, -40.0) }); processor.output
        assertFalse("still fading out", processor.needsReconfigure())
        processor.queueInput(pcm16(48_000, 2) { f, _ -> sine(f, -40.0) }); processor.output
        assertTrue(processor.needsReconfigure())
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, processor.configure(format(2)))
        processor.flush()
        assertFalse(processor.isActive)
        assertFalse(processor.needsReconfigure())
    }

    private class CountingSink : AudioSink {
        var configures = 0
        var holdNext = false
        override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) { configures++ }
        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            if (holdNext) { holdNext = false; return false }
            buffer.position(buffer.limit()); return true
        }
        override fun flush() {}
        override fun reset() {}
        override fun setListener(listener: AudioSink.Listener) {}
        override fun supportsFormat(format: Format) = true
        override fun getFormatSupport(format: Format) = AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
        override fun getCurrentPositionUs(sourceEnded: Boolean) = AudioSink.CURRENT_POSITION_NOT_SET
        override fun play() {}
        override fun handleDiscontinuity() {}
        override fun playToEndOfStream() {}
        override fun isEnded() = false
        override fun hasPendingData() = false
        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {}
        override fun getPlaybackParameters(): PlaybackParameters = PlaybackParameters.DEFAULT
        override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {}
        override fun getSkipSilenceEnabled() = false
        override fun setAudioAttributes(audioAttributes: AudioAttributes) {}
        override fun getAudioAttributes(): AudioAttributes? = null
        override fun setAudioSessionId(audioSessionId: Int) {}
        override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) {}
        override fun enableTunnelingV21() {}
        override fun disableTunneling() {}
        override fun setVolume(volume: Float) {}
        override fun pause() {}
    }

    @Test fun theSinkIsConfiguredAgainBetweenBuffersOnlyForDecodedSound() {
        val real = CountingSink()
        val sink = ClearerVoicesSink(real, processor)
        val stereo = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setPcmEncoding(C.ENCODING_PCM_16BIT)
            .setChannelCount(2).setSampleRate(rate).build()
        sink.configure(stereo, 0, null)
        processor.configure(format(2)); processor.flush() // as the real sink would
        assertEquals(1, real.configures)
        setting.on = true
        // A buffer the sink holds comes back first: nothing is configured in the middle of it.
        val held = pcm16(10, 2) { _, _ -> 0.0 }
        real.holdNext = true
        sink.handleBuffer(held, 0, 1)
        assertEquals(2, real.configures) // configured before it was first given
        processor.configure(format(2)); processor.flush()
        sink.handleBuffer(held, 0, 1)
        sink.handleBuffer(pcm16(10, 2) { _, _ -> 0.0 }, 0, 1)
        assertEquals(2, real.configures)
        // Passthrough is never configured again.
        val ac3 = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AC3).setChannelCount(6).setSampleRate(rate).build()
        val idle = ClearerVoicesProcessor(setting)
        val passthrough = ClearerVoicesSink(real, idle)
        setting.on = false
        idle.configure(format(2)); idle.flush()
        setting.on = true
        assertTrue(idle.needsReconfigure())
        passthrough.configure(ac3, 0, null)
        repeat(3) { passthrough.handleBuffer(ByteBuffer.allocateDirect(16), 0, 1) }
        assertEquals(3, real.configures) // the passthrough configure itself, and no more
    }
}
