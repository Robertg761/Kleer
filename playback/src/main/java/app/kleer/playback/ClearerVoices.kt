package app.kleer.playback

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** For the player's row: whether a track with [channels] (as the engine reports it; 0 = not known) can be processed. */
fun clearerVoicesCanProcess(channels: Int): Boolean = channels <= 0 || ClearerVoicesDsp.supports(channels)

/**
 * Loudness equalization for TV speakers. Plain DSP here (no Media3),
 * shared with the tests; [ClearerVoicesProcessor] puts it in the audio sink's processor chain.
 *
 * Per frame, allocation-free:
 * 1. Sound with 3 to 8 channels is mixed down to stereo (for TV speakers: surround plays as stereo) with the centre
 *    channel (where dialogue lives) raised [CENTRE_BOOST_DB] above the usual (ITU) downmix, the LFE kept at [LFE_LEVEL]
 *    like Android's own downmix (so low effects do not vanish), and [DOWNMIX_HEADROOM_DB] of headroom.
 *    Channel positions are the ones Media3 gives the AudioTrack (`Util.getAudioTrackChannelConfig`, 1.5.1):
 *    3 = FL FR FC, 4 = FL FR BL BR, 5 = FL FR FC BL BR, 6 = 5.1, 7 = 5.1 + back centre, 8 = 7.1.
 *    At no effect ([mix] 0) the matrix is the platform's (fronts 1, centre and surrounds 0.707, LFE 0.5, no headroom),
 *    so the hand-over when the effect fades out is level. Stereo and mono keep their channels.
 * 2. Measure short-term RMS after the downmix. Sustained loud scenes get more attenuation than brief peaks.
 *    Smooth gain changes in dB, then interpolate between updates sample by sample. Both channels share the
 *    same gain so the stereo image stays put. The meter remembers only the last [WINDOW_MS] milliseconds.
 * 3. Limit sudden peaks immediately, including the first sample of a loud scene before the meter can react.
 *    The limiter and compressor constrain the same gain so a peak cannot turn the sound down twice.
 * No look-ahead: the processing adds no latency, so lip sync and the sound timing are unchanged.
 * Turning it on or off fades the effect in or out over [RAMP_MS] ([mix] from 0 to 1): no jump in loudness.
 */
internal class ClearerVoicesDsp(val sampleRate: Int, val inputChannels: Int) {
    val outputChannels = if (inputChannels > 2) 2 else inputChannels

    /** 0 = untouched (plain downmix for surround), 1 = full effect. */
    var mix = 0f
        private set
    /** Where [mix] is heading: 1 while on, 0 while turning off. */
    var target = 1f

    private val attack = response(ATTACK_MS)
    private val release = response(RELEASE_MS)
    private val fastRelease = response(FAST_RELEASE_MS)
    private val peakDecay = exp(-1000f / (LIMITER_RELEASE_MS * sampleRate))
    private val rampStep = CONTROL_FRAMES * 1000f / (RAMP_MS * sampleRate)
    // One sum per block, independent of the size and boundaries of the decoder's buffers.
    private val energy = DoubleArray((WINDOW_MS * sampleRate / (1000f * CONTROL_FRAMES)).roundToInt().coerceAtLeast(1))
    private var oldest = 0
    private var windowEnergy = 0.0
    private var blockEnergy = 0.0
    private var smoothedDb = 0f
    private var gain = 1f
    private var endGain = 1f
    private var gainStep = 0f
    private var peak = 0f
    private var frameInBlock = 0
    /** Reused for one frame's samples. */
    private val frame = FloatArray(8)

    private fun response(ms: Float) = 1f - exp(-1000f * CONTROL_FRAMES / (ms * sampleRate))

    /**
     * Keep the meter, gain and partial block across flushes (including speed changes). [mixAt] sets the
     * starting point of the fade when the processor joins the chain.
     */
    fun restart(mixAt: Float = mix) {
        mix = mixAt.coerceIn(0f, 1f)
    }

    /** The gain reaches unity one block after the mix reaches zero. Let that interpolation finish. */
    val faded: Boolean get() = target == 0f && mix == 0f && gainStep == 0f

    /**
     * Processes whole frames from [input] (position to limit) into [output] in 16-bit or float PCM, in the buffers'
     * own byte order. Advances [input] to its limit; [output] gets frames × [outputChannels] samples.
     */
    fun process(input: ByteBuffer, output: ByteBuffer, float: Boolean) {
        val bytes = if (float) 4 else 2
        val inFrame = bytes * inputChannels
        var at = input.position()
        val end = at + (input.remaining() / inFrame) * inFrame
        while (at < end) {
            for (channel in 0 until inputChannels) {
                frame[channel] = if (float) {
                    // Never let a malformed sample enter the running sum or the peak follower.
                    val sample = input.getFloat(at + channel * 4)
                    if (sample.isFinite()) sample else 0f
                } else input.getShort(at + channel * 2) / 32768f
            }
            at += inFrame
            var left: Float
            var right: Float
            when (inputChannels) {
                1 -> { left = frame[0]; right = left }
                2 -> { left = frame[0]; right = frame[1] }
                else -> {
                    // Media3/Android positions (see the class comment).
                    var centre = 0f
                    var lfe = 0f
                    var backLeft = 0f
                    var backRight = 0f
                    when (inputChannels) {
                        3 -> centre = frame[2]
                        4 -> { backLeft = frame[2]; backRight = frame[3] }
                        5 -> { centre = frame[2]; backLeft = frame[3]; backRight = frame[4] }
                        else -> {
                            centre = frame[2]; lfe = frame[3]; backLeft = frame[4]; backRight = frame[5]
                            // 6.1: the back centre goes to both sides; 7.1: the side pair joins the back pair.
                            if (inputChannels == 7) { backLeft += ITU_CENTRE * frame[6]; backRight += ITU_CENTRE * frame[6] }
                            if (inputChannels == 8) { backLeft += frame[6]; backRight += frame[7] }
                        }
                    }
                    val middle = lerp(ITU_CENTRE, BOOSTED_CENTRE, mix) * centre + LFE_LEVEL * lfe
                    val scale = lerp(1f, HEADROOM, mix)
                    left = scale * (frame[0] + middle + ITU_SURROUND * backLeft)
                    right = scale * (frame[1] + middle + ITU_SURROUND * backRight)
                }
            }
            val level = max(abs(left), abs(right))
            blockEnergy += level * level
            peak = max(level, peak * peakDecay)
            gain += gainStep
            val ceiling = lerp(1f, CEILING, mix)
            val applied = if (peak * gain > ceiling) ceiling / peak else gain
            left = (left * applied).coerceIn(-1f, 1f)
            right = (right * applied).coerceIn(-1f, 1f)
            if (++frameInBlock == CONTROL_FRAMES) control()
            if (float) {
                output.putFloat(left)
                if (outputChannels == 2) output.putFloat(right)
            } else {
                output.putShort(toShort(left))
                if (outputChannels == 2) output.putShort(toShort(right))
            }
        }
        input.position(input.limit())
    }

    /** At the end of each block, set the gain to reach by the end of the next one. */
    private fun control() {
        frameInBlock = 0
        windowEnergy += blockEnergy - energy[oldest]
        energy[oldest] = blockEnergy
        oldest = (oldest + 1) % energy.size
        blockEnergy = 0.0
        val rms = sqrt(windowEnergy.coerceAtLeast(0.0) / (energy.size * CONTROL_FRAMES)).toFloat()
        val change = gainDb(rms) - smoothedDb
        // Recover promptly when loud effects cut to dialogue. Ride out small dips between syllables.
        smoothedDb += change * when {
            change < 0f -> attack
            change > 6f -> fastRelease
            else -> release
        }
        if (mix != target) mix = if (mix < target) minOf(target, mix + rampStep) else maxOf(target, mix - rampStep)
        // Carry the exact endpoint forward, without rounding error from repeated additions.
        gain = endGain
        endGain = 10f.pow(mix * smoothedDb / 20f)
        gainStep = (endGain - gain) / CONTROL_FRAMES
    }

    companion object {
        const val CENTRE_BOOST_DB = 6f
        const val DOWNMIX_HEADROOM_DB = -6f
        const val WINDOW_MS = 20f
        // Above the knee, an 8 dB rise in a sustained sound adds only 1 dB at the output.
        const val THRESHOLD_DB = -31f
        const val RATIO = 8f
        const val MAKEUP_DB = 8f
        const val HALF_KNEE_DB = 3f
        const val GATE_DB = -60f
        const val ATTACK_MS = 2f
        const val RELEASE_MS = 80f
        const val FAST_RELEASE_MS = 12f
        const val LIMITER_RELEASE_MS = 15f
        const val RAMP_MS = 500f
        const val CONTROL_FRAMES = 16
        val CEILING = 10f.pow(-10f / 20f) // −10 dBFS at full effect
        private val noiseFloor = 10f.pow(GATE_DB / 20f)
        const val ITU_CENTRE = 0.70710677f
        const val ITU_SURROUND = 0.70710677f
        /** The LFE's share in each side, as in Android's own downmix (AOSP audio_utils ChannelMix). */
        const val LFE_LEVEL = 0.5f
        val BOOSTED_CENTRE = ITU_CENTRE * 10f.pow(CENTRE_BOOST_DB / 20f)
        val HEADROOM = 10f.pow(DOWNMIX_HEADROOM_DB / 20f)

        /** Supported layouts: 1 to 8 channels (every layout Media3 maps up to 7.1). */
        fun supports(channels: Int) = channels in 1..8

        /** Gain in dB for the window's RMS. Leave the noise floor alone and ease into compression over 6 dB. */
        fun gainDb(rms: Float): Float {
            if (rms <= noiseFloor) return 0f
            val db = 20f * log10(rms)
            val boost = minOf(MAKEUP_DB, db - GATE_DB)
            val over = db - THRESHOLD_DB
            val compressed = when {
                over <= -HALF_KNEE_DB -> 0f
                over >= HALF_KNEE_DB -> over
                else -> (over + HALF_KNEE_DB) * (over + HALF_KNEE_DB) / (4f * HALF_KNEE_DB)
            }
            return boost - compressed * (1f - 1f / RATIO)
        }

        private fun lerp(from: Float, to: Float, at: Float) = from + (to - from) * at
        private fun toShort(sample: Float): Short = (sample * 32768f).roundToInt().coerceIn(-32768, 32767).toShort()
    }
}
