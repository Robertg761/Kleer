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
    private fun full(channels: Int) = ClearerVoicesDsp(rate, channels).apply { restart(mixAt = 1f) }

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
            // The very first sample must be limited, before the RMS window fills.
            assertTrue(floats.all { abs(it) <= ClearerVoicesDsp.CEILING + 1e-4f })
        }
    }

    @Test fun quietSpeechComesOutLouderAndLoudSoundNotLouder() {
        val quiet = samplesFloat(run(full(2), pcmFloat(48_000, 2) { f, _ -> sine(f, -40.0) }, float = true))
        val quietDb = rmsDb(quiet.drop(9_600).map { it.toDouble() })
        assertTrue("quiet: $quietDb dB", quietDb > -43.0 + 5) // a −40 dBFS sine is −43 dB RMS
        val loud = samplesFloat(run(full(2), pcmFloat(48_000, 2) { f, _ -> sine(f, -1.0) }, float = true))
        val loudDb = rmsDb(loud.drop(9_600).map { it.toDouble() })
        assertTrue("loud: $loudDb dB", loudDb < -4.0 - 3) // −1 dBFS sine is −4 dB RMS; it comes out quieter
        assertTrue("the gap between them shrinks", loudDb - quietDb < 39.0 - 15)
    }

    @Test fun aLoudSceneBetweenTwoLinesOfDialogueIsControlledFromTheFirstPeakAndReleasesPromptly() {
        // Three half-second sections. Centre dialogue for surround, then a loud low-frequency effect
        // on the fronts. Use the same processor throughout so the transitions are measured as well.
        for (channels in listOf(1, 2, 6, 8)) {
            val section = rate / 2
            val input = pcm16(3 * section, channels) { f, c ->
                when {
                    f in section until 2 * section -> if (c < 2) sine(f, -3.0, 100.0) else 0.0
                    channels <= 2 || c == 2 -> sine(f, -27.0, 500.0)
                    else -> 0.0
                }
            }
            val stride = minOf(channels, 2)
            val output = samples16(run(full(channels), input))
            assertEquals(3 * section * stride, output.size)
            fun level(startMs: Int, endMs: Int) = rmsDb((startMs * rate / 1000 until endMs * rate / 1000)
                .map { output[it * stride] / 32768.0 })
            val dialogue = level(300, 500)
            val loud = level(700, 1_000)
            val peak = output.maxOf { abs(it.toInt()) } / 32768.0
            assertTrue("$channels channels, dialogue $dialogue", dialogue in -26.0..-22.0)
            assertTrue("$channels channels, dialogue $dialogue, effect $loud", loud - dialogue in 0.0..5.0)
            assertTrue("$channels channels, peak $peak", peak <= 0.32)
            assertTrue("first burst is too loud", level(500, 520) < -14.0)
            assertEquals("the next line stays audible", dialogue, level(1_150, 1_250), 1.5)
        }
    }

    @Test fun aBriefPeakIsLimitedOnBothSidesWithoutHoldingDownTheRestOfTheLine() {
        val input = pcmFloat(rate, 2) { f, c ->
            val left = if (f == rate / 2) 1.0 else sine(f, -36.0)
            if (c == 0) left else -0.25 * left
        }
        val output = samplesFloat(run(full(2), input, float = true))
        for (i in output.indices step 2) assertEquals(-0.25f * output[i], output[i + 1], 1e-6f)
        assertTrue(output[rate] in 0.2f..0.32f)
        val before = rmsDb(output.slice(rate / 2 until rate).map { it.toDouble() })
        val after = rmsDb(output.slice(rate + rate / 5 until rate + rate / 4).map { it.toDouble() })
        assertEquals("100 ms after one spike", before, after, 1.0)
    }

    @Test fun aBadFloatSampleCannotPoisonTheMeterForTheRestOfTheVideo() {
        val input = pcmFloat(rate / 2, 2) { f, c ->
            when {
                c == 0 && f == 20 -> Double.NaN
                c == 1 && f == 21 -> Double.POSITIVE_INFINITY
                else -> sine(f, -3.0)
            }
        }
        val output = samplesFloat(run(full(2), input, float = true))
        assertTrue(output.all { it.isFinite() && abs(it) <= ClearerVoicesDsp.CEILING + 1e-4f })
        assertTrue(rmsDb(output.takeLast(rate / 4).map { it.toDouble() }) in -21.0..-19.0)
    }

    @Test fun theCentreIsRaisedByTheDesignedAmountInTheDownmix() {
        fun leftOut(channel: Int): Double {
            val out = samplesFloat(run(full(6), pcmFloat(24_000, 6) { f, c -> if (c == channel) sine(f, -30.0) else 0.0 }, float = true))
            return rmsDb(out.toList().chunked(2).drop(4_800).map { it[0].toDouble() })
        }
        val centreOverFront = leftOut(2) - leftOut(0)
        // The usual downmix puts the centre 3 dB under a front channel; here it is CENTRE_BOOST_DB above that.
        assertEquals(-3.0 + ClearerVoicesDsp.CENTRE_BOOST_DB, centreOverFront, 0.1)
        // The LFE at half, as in Android's own downmix, so low effects do not vanish.
        assertEquals(20 * log10(ClearerVoicesDsp.LFE_LEVEL.toDouble()), leftOut(3) - leftOut(0), 0.1)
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

    @Test fun aRestartKeepsTheFadeWhereItStands() {
        val dsp = ClearerVoicesDsp(rate, 2).apply { restart(mixAt = 0f) }
        run(dsp, pcm16(12_000, 2) { f, _ -> sine(f, -40.0) }) // a quarter second into the half-second fade
        val before = dsp.mix
        assertTrue("$before", before in 0.4f..0.6f)
        dsp.restart()
        assertEquals(before, dsp.mix)
    }

    @Test fun itFadesInFromTheUntouchedSoundAndOutAgain() {
        val dsp = ClearerVoicesDsp(rate, 2).apply { restart(mixAt = 0f) }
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

    @Test fun aFadeOutFinishesOnlyWhenFloatSamplesPassThroughExactly() {
        val dsp = full(1)
        val block = pcmFloat(ClearerVoicesDsp.CONTROL_FRAMES, 1) { _, _ -> 0.5 }
        val output = ByteBuffer.allocateDirect(block.capacity()).order(ByteOrder.nativeOrder())
        run(dsp, pcmFloat(rate / 4, 1) { _, _ -> 0.5 }, float = true)
        dsp.target = 0f
        var frames = 0
        while (!dsp.faded && frames < rate) {
            block.rewind()
            output.clear()
            dsp.process(block, output, float = true)
            frames += ClearerVoicesDsp.CONTROL_FRAMES
        }
        assertTrue(dsp.faded)
        block.rewind()
        assertTrue(samplesFloat(run(dsp, block, float = true)).all { it == 0.5f })
    }

    @Test fun theRmsCurveLeavesNoiseAloneAndCompressesAboveTheKnee() {
        assertEquals(ClearerVoicesDsp.MAKEUP_DB, ClearerVoicesDsp.gainDb(0.01f), 0.01f) // −40 dBFS
        assertEquals(0f, ClearerVoicesDsp.gainDb(0f), 0f)
        assertEquals(0f, ClearerVoicesDsp.gainDb(1e-4f), 0.01f) // −80 dBFS: room noise is not lifted
        assertEquals(0f, ClearerVoicesDsp.gainDb(0.001f), 0.01f) // −60 dBFS
        fun output(db: Double) = db + ClearerVoicesDsp.gainDb(Math.pow(10.0, db / 20).toFloat())
        assertEquals(1.0, output(-8.0) - output(-16.0), 0.01)
        assertTrue("dense full-scale audio", output(0.0) < -18.0)
        val curve = (-600..0).map { output(it / 10.0) }
        assertTrue("no jumps or reversals", curve.zipWithNext().all { (a, b) -> b - a in 0.0..0.201 })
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
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, processor.configure(format(10)))
        assertFalse(processor.isActive)
        for (channels in 3..8) assertEquals(format(2), processor.configure(format(channels)))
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

    // Sample rates and layouts other than 48 kHz stereo/5.1.

    private fun leftAndRight(channels: Int, channel: Int, sampleRate: Int = rate): Pair<Double, Double> {
        val dsp = ClearerVoicesDsp(sampleRate, channels).apply { restart(mixAt = 1f) }
        val out = samplesFloat(run(dsp, pcmFloat(sampleRate / 2, channels) { f, c -> if (c == channel) sine(f, -30.0) else 0.0 }, float = true))
        val frames = out.toList().chunked(2).drop(sampleRate / 10)
        return rmsDb(frames.map { it[0].toDouble() }) to rmsDb(frames.map { it[1].toDouble() })
    }

    @Test fun sevenPointOneKeepsEachSideOnItsSideAndRaisesTheCentre() {
        val (frontLeft, frontLeftInRight) = leftAndRight(8, 0)
        assertTrue(frontLeftInRight < -120)
        val (centreLeft, centreRight) = leftAndRight(8, 2)
        assertEquals(centreLeft, centreRight, 0.01)
        assertEquals(-3.0 + ClearerVoicesDsp.CENTRE_BOOST_DB, centreLeft - frontLeft, 0.1)
        val (sideLeft, sideLeftInRight) = leftAndRight(8, 6)
        assertEquals(-3.0, sideLeft - frontLeft, 0.1)
        assertTrue(sideLeftInRight < -120)
        val (sideRightInLeft, sideRight) = leftAndRight(8, 7)
        assertTrue(sideRightInLeft < -120)
        assertEquals(-3.0, sideRight - frontLeft, 0.1)
        val (lfeLeft, lfeRight) = leftAndRight(8, 3)
        assertEquals(-6.0, lfeLeft - frontLeft, 0.1)
        assertEquals(lfeLeft, lfeRight, 0.01)
    }

    @Test fun fivePointZeroAndSixPointOneFollowMediasChannelPositions() {
        // 5 channels: FL FR FC BL BR (no LFE). 7 channels: 5.1 + back centre.
        val (front, _) = leftAndRight(5, 0)
        assertEquals(-3.0 + ClearerVoicesDsp.CENTRE_BOOST_DB, leftAndRight(5, 2).first - front, 0.1)
        assertEquals(-3.0, leftAndRight(5, 3).first - front, 0.1)
        assertTrue(leftAndRight(5, 3).second < -120)
        assertEquals(-3.0, leftAndRight(5, 4).second - front, 0.1)
        val (backCentreLeft, backCentreRight) = leftAndRight(7, 6)
        assertEquals(backCentreLeft, backCentreRight, 0.01)
        assertEquals(-6.0, backCentreLeft - leftAndRight(7, 0).first, 0.1)
    }

    @Test fun at44100TheFadeAndTheCentreAreTheSame() {
        val (front, _) = leftAndRight(6, 0, 44_100)
        assertEquals(-3.0 + ClearerVoicesDsp.CENTRE_BOOST_DB, leftAndRight(6, 2, 44_100).first - front, 0.1)
        val dsp = ClearerVoicesDsp(44_100, 2).apply { restart(mixAt = 0f) }
        run(dsp, pcm16(22_050 - 64, 2) { f, _ -> sine(f, -40.0) })
        assertTrue("not yet: ${dsp.mix}", dsp.mix < 1f)
        run(dsp, pcm16(128, 2) { f, _ -> sine(f, -40.0) })
        assertEquals(1f, dsp.mix)
        val square = { f: Int, _: Int -> if ((f / 22) % 2 == 0) 1.0 else -1.0 }
        val floats = samplesFloat(run(ClearerVoicesDsp(44_100, 8).apply { restart(mixAt = 1f) }, pcmFloat(44_100, 8, square), float = true))
        assertTrue(floats.all { abs(it) <= 1f })
    }

    // F5, F6: a speed change (a flush) keeps the level; a video starting with the setting on starts at full effect.

    private fun startedProcessor(on: Boolean, switchedOn: Boolean): ClearerVoicesProcessor {
        val switch = ClearerVoicesSwitch().apply { this.on = on }
        return ClearerVoicesProcessor(switch).apply {
            configure(format(6)); flush()
            if (switchedOn) { switch.on = true; configure(format(6)); flush() }
        }
    }

    private fun leftDb(processor: ClearerVoicesProcessor, frames: Int, db: Double, skip: Int): Double {
        processor.queueInput(pcm16(frames, 6) { f, c -> if (c == 2) sine(f, db) else 0.0 })
        val out = samples16(processor.output)
        return rmsDb(out.toList().chunked(2).drop(skip).map { it[0] / 32768.0 })
    }

    @Test fun aVideoStartingWithTheSettingOnStartsAtFullEffectAndTheViewersSwitchFadesIn() {
        val startedOn = leftDb(startedProcessor(on = true, switchedOn = false), 4_800, -40.0, 2_400)
        val switched = leftDb(startedProcessor(on = false, switchedOn = true), 4_800, -40.0, 2_400)
        // A sine's RMS is 3 dB under its peak; the untouched downmix puts the centre 3 dB lower again.
        // At full effect the centre boost offsets the downmix headroom and quiet speech is lifted.
        val untouched = -40.0 - 3.0 - 3.0
        assertTrue("started on: $startedOn", startedOn > untouched + 4.0)
        assertTrue("switched: $switched", switched < untouched + 2.5)
    }

    @Test fun aSpeedChangeFlushKeepsTheLevel() {
        val flushed = startedProcessor(on = true, switchedOn = false)
        val steady = startedProcessor(on = true, switchedOn = false)
        leftDb(flushed, 48_000, -3.0, 0)
        leftDb(steady, 48_000, -3.0, 0)
        // DefaultAudioSink flushes its processors on every speed change.
        flushed.flush()
        val afterFlush = leftDb(flushed, 480, -3.0, 0)
        val carriedOn = leftDb(steady, 480, -3.0, 0)
        assertEquals(carriedOn, afterFlush, 0.5)
    }
}
