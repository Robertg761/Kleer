package app.kleer.playback

import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.audio.AudioSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class SoundDelaySinkTest {
    private val rate = 48_000
    /** Renderer times carry Media3's renderer offset. */
    private val start = 1_000_000_000_000L
    private val framesPerBuffer = 960 // 20 ms

    /** One write the fake sink saw arrive: its time and the frames it held (32-bit mono: the original frame number, 0 = silence). */
    private class Write(val timeUs: Long, val frames: IntArray)

    /**
     * Stands in for DefaultAudioSink: takes at most [room] frames per call and keeps a buffer it did not take whole
     * (the same buffer must come back), starts its timeline at the first time after a flush, and checks every new
     * buffer's time against the frames written so far, as DefaultAudioSink does (it re-syncs beyond 200 ms).
     */
    private class FakeSink : AudioSink {
        var room = Int.MAX_VALUE
        var format: Format? = null
        val writes = mutableListOf<Write>()
        var held: ByteBuffer? = null
        var startUs: Long? = null
        var framesWritten = 0L
        var worstMismatchUs = 0L
        var flushes = 0
        val identities = mutableListOf<ByteBuffer>()
        private val frameSize get() = if (format?.sampleMimeType == MimeTypes.AUDIO_RAW) 4 else 1

        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            if (held != null) assertSame("a held buffer must come back", held, buffer)
            if (held == null) {
                identities += buffer
                if (!buffer.hasRemaining()) return true
                val begin = startUs ?: presentationTimeUs.also { startUs = it }
                if (format?.sampleMimeType == MimeTypes.AUDIO_RAW) {
                    val expected = begin + framesWritten * 1_000_000 / 48_000
                    worstMismatchUs = maxOf(worstMismatchUs, abs(expected - presentationTimeUs))
                    val frames = IntArray(buffer.remaining() / frameSize) { buffer.getInt(buffer.position() + it * 4) }
                    writes += Write(presentationTimeUs, frames)
                    framesWritten += frames.size
                } else writes += Write(presentationTimeUs, IntArray(0))
                held = buffer
            }
            val take = minOf(room.toLong() * frameSize, buffer.remaining().toLong()).toInt()
            buffer.position(buffer.position() + take)
            if (buffer.hasRemaining()) return false
            held = null
            return true
        }
        override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) { format = inputFormat }
        override fun flush() { flushes++; held = null; startUs = null; framesWritten = 0 }
        override fun reset() = flush()
        override fun setListener(listener: AudioSink.Listener) {}
        override fun supportsFormat(format: Format) = true
        override fun getFormatSupport(format: Format) = AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
        override fun getCurrentPositionUs(sourceEnded: Boolean) = AudioSink.CURRENT_POSITION_NOT_SET
        override fun play() {}
        override fun handleDiscontinuity() {}
        override fun playToEndOfStream() {}
        override fun isEnded() = false
        override fun hasPendingData() = held != null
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

    private val fake = FakeSink()
    private val delay = SoundDelay()
    private val sink = SoundDelaySink(fake, delay)

    private fun pcm(encoding: Int = C.ENCODING_PCM_32BIT, channels: Int = 1) = Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_RAW).setPcmEncoding(encoding).setChannelCount(channels).setSampleRate(rate).build()

    /** Original frame numbers start at 1 so that silence (0) is told apart. */
    private fun buffer(firstFrame: Int, frames: Int = framesPerBuffer): ByteBuffer {
        val data = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) data.putInt(firstFrame + i)
        data.flip()
        return data
    }

    private fun timeOf(frame: Int) = start + (frame - 1).toLong() * 1_000_000 / rate

    /** Feeds [count] buffers from frame [fromFrame], retrying each until taken, as the renderers do. */
    private fun feed(fromFrame: Int, count: Int, onEach: (Int) -> Unit = {}): Int {
        var frame = fromFrame
        repeat(count) { index ->
            onEach(index)
            val data = buffer(frame)
            var tries = 0
            while (!sink.handleBuffer(data, timeOf(frame), 1)) check(++tries < 10_000)
            frame += framesPerBuffer
        }
        return frame
    }

    private fun played() = fake.writes.flatMap { it.frames.asList() }

    @Test fun inSyncForwardsTheSameBuffersAndTimesUntouched() {
        sink.configure(pcm(), 0, null)
        val data = buffer(1)
        assertTrue(sink.handleBuffer(data, timeOf(1), 1))
        assertSame(data, fake.identities.single())
        assertEquals(timeOf(1), fake.writes.single().timeUs)
        assertEquals(timeOf(1), fake.startUs)
    }

    @Test fun soundLaterStartsWithSilenceAndTheTimelineStartsWhereThePictureDoes() {
        sink.configure(pcm(), 0, null)
        delay.delayUs = 250_000
        feed(1, 20)
        val frames = played()
        // 250 ms at 48 kHz: 12 000 frames of silence, then the sound from its first frame.
        assertEquals(12_000, frames.indexOfFirst { it != 0 })
        assertEquals(1, frames[12_000])
        assertEquals("the sink's clock starts at the picture's start", timeOf(1), fake.startUs)
        assertTrue("times stay consistent with the frames written", fake.worstMismatchUs <= 21)
        assertEquals(timeOf(1) + 250_000, fake.writes.first { it.frames[0] == 1 }.timeUs)
    }

    @Test fun soundEarlierLeavesOutTheFirstStretchAndStartsAtThePicturesStart() {
        sink.configure(pcm(), 0, null)
        delay.delayUs = -250_000
        feed(1, 20)
        val frames = played()
        assertEquals("the sound heard at the start is the sound from 250 ms in", 12_001, frames.first())
        assertEquals(timeOf(1), fake.startUs)
        assertTrue(fake.worstMismatchUs <= 21)
        assertEquals((12_001 until 1 + 20 * framesPerBuffer).toList(), frames)
    }

    @Test fun changesDuringPlaybackMoveTheSoundWithoutAFlushOrAJumpInTheTimeline() {
        sink.configure(pcm(), 0, null)
        feed(1, 10) { index -> if (index == 5) delay.delayUs = 100_000 }
        var frames = played()
        val gapAt = 5 * framesPerBuffer
        assertEquals((1..gapAt).toList(), frames.subList(0, gapAt))
        assertTrue(frames.subList(gapAt, gapAt + 4_800).all { it == 0 })
        assertEquals(gapAt + 1, frames[gapAt + 4_800])
        // Then 150 ms earlier (to -50 ms): 7 200 frames are left out, and nothing else changes.
        val writtenBefore = frames.size
        val next = feed(1 + 10 * framesPerBuffer, 15) { index -> if (index == 0) delay.delayUs = -50_000 }
        frames = played()
        assertEquals(1 + 10 * framesPerBuffer + 7_200, frames[writtenBefore])
        assertEquals(next - 1, frames.last())
        assertEquals(0, fake.flushes)
        assertTrue(fake.worstMismatchUs <= 42)
    }

    @Test fun aBufferTheSinkCouldNotTakeWholeComesBackWithItsTimeAndAChangeWaitsForIt() {
        sink.configure(pcm(), 0, null)
        delay.delayUs = -10_000 // 480 frames left out of the first buffer
        fake.room = 100
        val first = buffer(1)
        assertFalse(sink.handleBuffer(first, timeOf(1), 1))
        delay.delayUs = 500_000
        // Retried with the renderer's own time: the sink keeps the time it was first given.
        while (!sink.handleBuffer(first, timeOf(1), 1)) Unit
        assertEquals(1, fake.writes.size)
        assertEquals(timeOf(1), fake.writes.single().timeUs)
        assertEquals(481, fake.writes.single().frames.first())
        fake.room = Int.MAX_VALUE
        feed(1 + framesPerBuffer, 2)
        // The change came at the next buffer: 510 ms of silence (from -10 to +500).
        assertTrue(fake.writes[1].frames.all { it == 0 })
        assertEquals(24_480, played().subList(framesPerBuffer - 480, played().size).indexOfFirst { it != 0 })
    }

    @Test fun silenceThatTheSinkTakesInPiecesIsNotRefilledWhileHeld() {
        sink.configure(pcm(), 0, null)
        delay.delayUs = 100_000
        fake.room = 300
        feed(1, 3)
        val frames = played()
        assertEquals(4_800, frames.indexOfFirst { it != 0 })
        assertTrue(fake.worstMismatchUs <= 21)
    }

    @Test fun aFlushStartsTheTimelineAgainFromTheNextBufferAndAppliesTheOffsetAgain() {
        sink.configure(pcm(), 0, null)
        delay.delayUs = 50_000
        feed(1, 5)
        sink.flush()
        fake.writes.clear()
        val seekFrame = 48_000 * 60 + 1
        feed(seekFrame, 5)
        assertEquals(timeOf(seekFrame), fake.startUs)
        assertEquals(2_400, played().indexOfFirst { it != 0 })
        assertEquals(seekFrame, played()[2_400])
        // Reset also forgets the applied offset: back in sync the sound is untouched.
        sink.reset()
        fake.writes.clear()
        delay.delayUs = 0
        feed(seekFrame, 2)
        assertEquals(seekFrame, played().first())
    }

    @Test fun passthroughIsForwardedUnchangedWhateverTheTiming() {
        sink.configure(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AC3).setChannelCount(6).setSampleRate(rate).build(), 0, null)
        delay.delayUs = 400_000
        val frame = ByteBuffer.allocateDirect(1_536).order(ByteOrder.LITTLE_ENDIAN)
        assertTrue(sink.handleBuffer(frame, timeOf(1), 1))
        assertSame(frame, fake.identities.single())
        assertEquals(timeOf(1), fake.writes.single().timeUs)
    }

    @Test fun silenceMatchesTheEncoding() {
        fun firstSilentBytes(encoding: Int): List<Byte> {
            val fake = FakeSink()
            val seen = mutableListOf<Byte>()
            val probe = object : AudioSink by fake {
                override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
                    if (seen.isEmpty()) for (i in buffer.position() until buffer.limit()) seen += buffer.get(i)
                    buffer.position(buffer.limit())
                    return true
                }
            }
            val wrapped = SoundDelaySink(probe, SoundDelay().apply { delayUs = 1_000 })
            wrapped.configure(pcm(encoding, channels = 2), 0, null)
            val data = ByteBuffer.allocateDirect(64).order(ByteOrder.LITTLE_ENDIAN)
            wrapped.handleBuffer(data, start, 1)
            return seen
        }
        // 1 ms at 48 kHz is 48 frames.
        assertEquals(List(48 * 2) { 0x80.toByte() }, firstSilentBytes(C.ENCODING_PCM_8BIT))
        assertEquals(List(48 * 2 * 2) { 0.toByte() }, firstSilentBytes(C.ENCODING_PCM_16BIT))
        assertEquals(List(48 * 2 * 4) { 0.toByte() }, firstSilentBytes(C.ENCODING_PCM_FLOAT))
    }

    @Test fun offsetMaths() {
        assertEquals(12_000L, soundFramesFor(250_000, 48_000))
        assertEquals(2_205L, soundFramesFor(50_000, 44_100))
        assertEquals(0L, soundFramesFor(-5, 48_000))
        assertEquals(1_000_000L, soundFramesToUs(48_000, 48_000))
        assertEquals(SoundShift(2_400, 0), soundShift(0, 50_000, 48_000))
        assertEquals(SoundShift(0, 7_200), soundShift(100_000, -50_000, 48_000))
        assertEquals(SoundShift(0, 0), soundShift(30_000, 30_000, 48_000))
        assertEquals(MAX_SOUND_DELAY_MS, clampSoundDelayMs(9_000))
        assertEquals(-MAX_SOUND_DELAY_MS, clampSoundDelayMs(-9_000))
        assertEquals(150L, clampSoundDelayMs(150))
    }
}
