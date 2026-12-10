package app.kleer.playback

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Clearer voices: lifts dialogue and evens out loud scenes for TV speakers at low volume. Plain DSP here (no Media3),
 * shared with the tests; [ClearerVoicesProcessor] puts it in the audio sink's processor chain.
 *
 * Per frame, allocation-free:
 * 1. 5.1 and 7.1 are mixed down to stereo with the centre channel (where dialogue lives) raised [CENTRE_BOOST_DB]
 *    above the usual (ITU) downmix, the LFE left out as the usual downmix does, and [DOWNMIX_HEADROOM_DB] of headroom.
 *    Stereo and mono keep their channels.
 * 2. A compressor on the louder channel (linked, so the stereo image does not shift): above [THRESHOLD_DB] the level
 *    rises 1 dB for every [RATIO] dB, and [MAKEUP_DB] lifts what is quiet. Below [GATE_DB] the lift fades out, so hiss
 *    and room noise are not raised. Attack [ATTACK_MS], release [RELEASE_MS]: slow enough not to pump on speech.
 *    The gain is worked out every [CONTROL_FRAMES] frames and moved there sample by sample (no steps, no clicks).
 * 3. A peak limiter that never lets a sample past [CEILING] (instant attack, [LIMITER_RELEASE_MS] release), and a
 *    final clamp to full scale, so nothing clips whatever the input.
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

    private val attack = coefficient(ATTACK_MS)
    private val release = coefficient(RELEASE_MS)
    private val limiterRelease = coefficient(LIMITER_RELEASE_MS)
    private val rampStep = CONTROL_FRAMES * 1000f / (RAMP_MS * sampleRate)
    private var envelope = 0f
    private var gain = 1f
    private var gainStep = 0f
    private var limiter = 1f
    private var frameInBlock = 0
    /** Reused for one frame's samples. */
    private val frame = FloatArray(8)

    private fun coefficient(ms: Float) = exp(-1000f / (ms * sampleRate)).toFloat()

    /** Forgets the sound so far (a seek or a flush); [mixAt] sets where the fade stands. */
    fun reset(mixAt: Float = mix) {
        envelope = 0f; gain = 1f; gainStep = 0f; limiter = 1f; frameInBlock = 0
        mix = mixAt.coerceIn(0f, 1f)
    }

    /** True once a fade out has finished: the processing can be left out with no audible change. */
    val faded: Boolean get() = target == 0f && mix == 0f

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
                frame[channel] = if (float) input.getFloat(at + channel * 4) else input.getShort(at + channel * 2) / 32768f
            }
            at += inFrame
            if (frameInBlock == 0) control()
            frameInBlock = (frameInBlock + 1) % CONTROL_FRAMES
            var left: Float
            var right: Float
            when (inputChannels) {
                1 -> { left = frame[0]; right = left }
                2 -> { left = frame[0]; right = frame[1] }
                else -> {
                    // WAV/Android order: FL FR FC LFE BL BR (SL SR).
                    val centre = lerp(ITU_CENTRE, BOOSTED_CENTRE, mix) * frame[2]
                    var backLeft = frame[4]
                    var backRight = frame[5]
                    if (inputChannels == 8) { backLeft += frame[6]; backRight += frame[7] }
                    val scale = lerp(1f, HEADROOM, mix)
                    left = scale * (frame[0] + centre + ITU_SURROUND * backLeft)
                    right = scale * (frame[1] + centre + ITU_SURROUND * backRight)
                }
            }
            // Detector: linked peak follower.
            val level = max(abs(left), abs(right))
            envelope = if (level > envelope) attack * envelope + (1 - attack) * level else release * envelope + (1 - release) * level
            gain += gainStep
            left *= gain; right *= gain
            // Limiter: instant down, slow back up.
            // Faded out, the ceiling is full scale: stereo then passes exactly as it came.
            val ceiling = lerp(1f, CEILING, mix)
            val peak = max(abs(left), abs(right)) * limiter
            limiter = if (peak > ceiling) limiter * ceiling / peak else limiterRelease * limiter + (1 - limiterRelease)
            left = (left * limiter).coerceIn(-1f, 1f)
            right = (right * limiter).coerceIn(-1f, 1f)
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

    /** Once per block: the fade, and the gain to reach by the block's end. */
    private fun control() {
        if (mix != target) mix = if (mix < target) minOf(target, mix + rampStep) else maxOf(target, mix - rampStep)
        val wanted = 10f.pow(mix * gainDb(envelope) / 20f)
        gainStep = (wanted - gain) / CONTROL_FRAMES
    }

    companion object {
        const val CENTRE_BOOST_DB = 6f
        const val DOWNMIX_HEADROOM_DB = -6f
        const val THRESHOLD_DB = -24f
        const val RATIO = 3f
        const val MAKEUP_DB = 6f
        const val GATE_DB = -60f
        const val ATTACK_MS = 5f
        const val RELEASE_MS = 300f
        const val LIMITER_RELEASE_MS = 80f
        const val RAMP_MS = 500f
        const val CONTROL_FRAMES = 16
        const val CEILING = 0.97f
        const val ITU_CENTRE = 0.70710677f
        const val ITU_SURROUND = 0.70710677f
        val BOOSTED_CENTRE = ITU_CENTRE * 10f.pow(CENTRE_BOOST_DB / 20f)
        val HEADROOM = 10f.pow(DOWNMIX_HEADROOM_DB / 20f)

        /** Supported layouts: mono, stereo, 5.1 and 7.1. */
        fun supports(channels: Int) = channels == 1 || channels == 2 || channels == 6 || channels == 8

        /** The static curve: gain in dB for a detected peak level ([level], linear full scale = 1). */
        fun gainDb(level: Float): Float {
            if (level <= 1e-6f) return 0f
            val db = 20f * log10(level)
            return when {
                db > THRESHOLD_DB -> (THRESHOLD_DB + (db - THRESHOLD_DB) / RATIO) - db + MAKEUP_DB
                db < GATE_DB -> max(0f, MAKEUP_DB - (GATE_DB - db))
                else -> MAKEUP_DB
            }
        }

        private fun lerp(from: Float, to: Float, at: Float) = from + (to - from) * at
        private fun toShort(sample: Float): Short = (sample * 32768f).roundToInt().coerceIn(-32768, 32767).toShort()
    }
}
