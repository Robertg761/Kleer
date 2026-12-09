package app.kleer.playback

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The viewer's sound timing, shared between the engine (main thread) and the audio sink (playback thread).
 * Positive values play the sound later.
 */
internal class SoundDelay {
    @Volatile var delayUs: Long = 0L
}

/**
 * Moves decoded (PCM) sound against the picture by [SoundDelay], in front of the real sink both the platform
 * (MediaCodec) and the FFmpeg audio renderers write to.
 *
 * The audio sink is the player's clock: its position is the media time of the sound being heard, and the picture
 * follows it. So the sound cannot be moved by changing the clock (the picture and the position would jump with it).
 * Instead the sound written to the sink is moved in its own timeline while the clock keeps running from the frames
 * actually played:
 * - later by d: d of silence is written first, then every buffer goes on with its time + d. The clock runs through
 *   the silence, so the picture starts (or carries on) at once and the sound is heard d after its picture.
 * - earlier by d: the next d of sound is left out, and the rest goes on with its time − d.
 * The shifted times keep the sink's own checks (start time, discontinuity re-syncs after a seek) consistent with the
 * frames written, so a re-sync never undoes the offset. After a flush (seek, track change, re-enable) the sink starts
 * over from the first buffer's own time, and the offset is applied again from there: the position never jumps.
 * A change during playback takes effect at the next buffer: a short gap of silence, or a short skip of sound.
 *
 * With no offset, and for sound passed through undecoded (bitstream to a receiver), every call is forwarded
 * unchanged: the offset is not applied to bitstream audio, because encoded audio cannot be cut or padded here.
 * Playback thread, except [SoundDelay.delayUs].
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class SoundDelaySink(private val sink: AudioSink, private val delay: SoundDelay) : ForwardingAudioSink(sink) {
    /** Bytes per PCM frame of the configured input, 0 for non-PCM input (passthrough): nothing is moved then. */
    private var frameSize = 0
    private var sampleRate = 0
    private var silenceByte: Byte = 0
    /** The offset the timeline written to the sink carries now. */
    private var appliedUs = 0L
    private var pendingSilenceFrames = 0L
    private var silenceTimeUs = 0L
    private var pendingTrimFrames = 0L
    /** Reused silence; allocated on configure only, never per buffer. */
    private var silence: ByteBuffer? = null
    private var silenceInSink = false
    private var silenceChunkFrames = 0
    /** A buffer the sink did not take whole: it comes back as is and keeps the time it was first given. */
    private var retryBuffer: ByteBuffer? = null
    private var retryTimeUs = 0L

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        sink.configure(inputFormat, specifiedBufferSize, outputChannels)
        val pcm = MimeTypes.AUDIO_RAW == inputFormat.sampleMimeType && Util.isEncodingLinearPcm(inputFormat.pcmEncoding) &&
            inputFormat.channelCount > 0 && inputFormat.sampleRate > 0
        if (!pcm) { frameSize = 0; clear(); return }
        val previousRate = sampleRate
        frameSize = Util.getPcmFrameSize(inputFormat.pcmEncoding, inputFormat.channelCount)
        sampleRate = inputFormat.sampleRate
        // Unsigned 8-bit PCM is silent at its midpoint; every other encoding at zero.
        silenceByte = if (inputFormat.pcmEncoding == C.ENCODING_PCM_8BIT) 0x80.toByte() else 0
        if (previousRate > 0 && previousRate != sampleRate) {
            pendingSilenceFrames = pendingSilenceFrames * sampleRate / previousRate
            pendingTrimFrames = pendingTrimFrames * sampleRate / previousRate
        }
        if (!silenceInSink) ensureSilence()
    }

    /** Allocates only when the frame size grows (a configure), never per buffer. */
    private fun ensureSilence(): ByteBuffer {
        val needed = frameSize * SILENCE_CHUNK_FRAMES
        silence?.takeIf { it.capacity() >= needed }?.let { return it }
        return ByteBuffer.allocateDirect(needed).order(ByteOrder.LITTLE_ENDIAN).also { silence = it }
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (frameSize == 0) return sink.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        if (buffer === retryBuffer) {
            val taken = sink.handleBuffer(buffer, retryTimeUs, encodedAccessUnitCount)
            if (taken) retryBuffer = null
            return taken
        }
        if (!silenceInSink && pendingSilenceFrames == 0L && pendingTrimFrames == 0L) {
            val target = delay.delayUs
            if (target != appliedUs) {
                val shift = soundShift(appliedUs, target, sampleRate)
                pendingSilenceFrames = shift.silenceFrames
                pendingTrimFrames = shift.trimFrames
                silenceTimeUs = presentationTimeUs + appliedUs
                appliedUs = target
            }
        }
        while (pendingSilenceFrames > 0) {
            val chunk = if (silenceInSink) silence!! else ensureSilence()
            if (!silenceInSink) {
                silenceChunkFrames = minOf(pendingSilenceFrames, SILENCE_CHUNK_FRAMES.toLong()).toInt()
                val bytes = silenceChunkFrames * frameSize
                chunk.clear()
                for (index in 0 until bytes) chunk.put(index, silenceByte)
                chunk.limit(bytes)
                silenceInSink = true
            }
            if (!sink.handleBuffer(chunk, silenceTimeUs, 1)) return false
            silenceInSink = false
            pendingSilenceFrames -= silenceChunkFrames
            silenceTimeUs += soundFramesToUs(silenceChunkFrames.toLong(), sampleRate)
        }
        var timeUs = presentationTimeUs
        if (pendingTrimFrames > 0) {
            val dropped = minOf(pendingTrimFrames, (buffer.remaining() / frameSize).toLong())
            buffer.position(buffer.position() + (dropped * frameSize).toInt())
            pendingTrimFrames -= dropped
            if (!buffer.hasRemaining()) return true
            timeUs += soundFramesToUs(dropped, sampleRate)
        }
        val shifted = timeUs + appliedUs
        val taken = sink.handleBuffer(buffer, shifted, encodedAccessUnitCount)
        if (!taken) { retryBuffer = buffer; retryTimeUs = shifted }
        return taken
    }

    override fun flush() { sink.flush(); clear() }
    override fun reset() { sink.reset(); clear() }

    /** The sink starts over from the next buffer's own time; the offset is applied again from there. */
    private fun clear() {
        appliedUs = 0L
        pendingSilenceFrames = 0L
        pendingTrimFrames = 0L
        silenceInSink = false
        retryBuffer = null
    }

    private companion object {
        /** About 21 ms at 48 kHz: at most 32 KB for 8 channels of 32-bit samples. */
        const val SILENCE_CHUNK_FRAMES = 1024
    }
}
