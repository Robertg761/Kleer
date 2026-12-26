package app.kleer.playback

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer

/** The viewer's "Loudness equalization" setting, set on the main thread and read on the playback thread. */
internal class ClearerVoicesSwitch {
    @Volatile var on: Boolean = false
}

/**
 * Runs [ClearerVoicesDsp] in the audio sink's processor chain (before the speed change), on decoded 16-bit or float
 * PCM with 1 to 8 channels. It is inactive, and so left out of the chain at no cost, while the setting is off,
 * for any other format, and for passthrough (the sink runs no processors for bitstream audio).
 *
 * Whether a processor is in the chain is settled when the sink is configured, so a change of the setting asks
 * [ClearerVoicesSink] to configure the sink again ([needsReconfigure]); turning off first fades the effect out.
 * Playback thread.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class ClearerVoicesProcessor(private val setting: ClearerVoicesSwitch) : BaseAudioProcessor() {
    private var dsp: ClearerVoicesDsp? = null
    /** The last configure made the processor active (it is, or is about to be, in the chain). */
    private var configuredActive = false
    private var configuredSupported = false
    /** Coming into the chain because the viewer switched it on: the effect fades in from nothing. */
    private var fadeIn = false
    /** The setting as the last configure saw it; null before the first (a video starting with it on starts at full effect). */
    private var seenOn: Boolean? = null

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val encoding = inputAudioFormat.encoding
        configuredSupported = (encoding == C.ENCODING_PCM_16BIT || encoding == C.ENCODING_PCM_FLOAT) &&
            inputAudioFormat.sampleRate > 0 && ClearerVoicesDsp.supports(inputAudioFormat.channelCount)
        // Stays in while a fade out is still under way.
        val wanted = configuredSupported && (setting.on || (configuredActive && dsp?.faded == false))
        // Only the viewer's own switch fades in; a video that starts with the setting on starts at full effect.
        if (wanted && !configuredActive && seenOn == false) fadeIn = true
        seenOn = setting.on
        configuredActive = wanted
        if (!wanted) return AudioProcessor.AudioFormat.NOT_SET
        return AudioProcessor.AudioFormat(inputAudioFormat.sampleRate, if (inputAudioFormat.channelCount > 2) 2 else
            inputAudioFormat.channelCount, encoding)
    }

    override fun onFlush() {
        if (!isActive) { dsp = null; return }
        val format = inputAudioFormat
        val kept = dsp?.takeIf { it.inputChannels == format.channelCount && it.sampleRate == format.sampleRate }
        val current = kept ?: ClearerVoicesDsp(format.sampleRate, format.channelCount).also { dsp = it }
        current.target = if (setting.on) 1f else 0f
        // A flush (a seek, or a speed change) keeps the gain and the fade where they stand; coming in, it fades in;
        // a new format starts where the setting is.
        current.restart(mixAt = if (fadeIn) 0f else if (kept != null) current.mix else current.target)
        fadeIn = false
    }

    override fun onReset() { dsp = null; configuredActive = false; fadeIn = false; seenOn = null }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val dsp = dsp ?: return
        val float = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        val bytes = if (float) 4 else 2
        val frames = inputBuffer.remaining() / (bytes * dsp.inputChannels)
        if (frames == 0) { inputBuffer.position(inputBuffer.limit()); return }
        dsp.target = if (setting.on) 1f else 0f
        val output = replaceOutputBuffer(frames * bytes * dsp.outputChannels)
        dsp.process(inputBuffer, output, float)
        output.flip()
    }

    /** The sink must be configured again for the setting to take effect (in or out of the chain). */
    fun needsReconfigure(): Boolean = configuredSupported &&
        (if (setting.on) !configuredActive else configuredActive && dsp?.faded != false)
}

/**
 * Configures the real sink again, between buffers, when [ClearerVoicesProcessor] needs to join or leave its chain.
 * The sink then finishes what it holds, and goes on with the new chain on the same AudioTrack when its output is
 * unchanged (stereo, mono); a surround source mixed down to stereo needs a new AudioTrack: a short gap in the sound,
 * and the picture holds for that moment too (the audio is the player's clock). Lip sync is kept either way.
 *
 * The configure again is in the middle of a stream, which Media3 does not expect: given the format's encoder delay
 * and padding (MP4 edit lists, iTunSMPB, MP3 LAME info) the sink would trim the delay again from the next sound
 * (lost sound, and the sound early from then on). So it is given the format with both at 0: the start of the file
 * has been trimmed already, and the end padding (a few ms, near silence) is then heard at the very end of the file
 * instead of real sound being lost at every switch. Media3 still drops the end frames it held back as possible
 * padding (about 11 ms) once, at the first switch of such a stream (ClearerVoicesRealSinkTest counts the frames).
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class ClearerVoicesSink(private val sink: AudioSink, private val processor: ClearerVoicesProcessor) :
    ForwardingAudioSink(sink) {
    private var format: Format? = null
    /** [format] without encoder delay and padding, made at the first switch (see the class comment). */
    private var midStreamFormat: Format? = null
    private var bufferSize = 0
    private var channels: IntArray? = null
    /** A buffer the sink did not take whole; nothing is configured until it has been. */
    private var held: ByteBuffer? = null

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        sink.configure(inputFormat, specifiedBufferSize, outputChannels)
        format = inputFormat; bufferSize = specifiedBufferSize; channels = outputChannels; midStreamFormat = null
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (buffer !== held) {
            held = null
            val current = format
            // Processors run on decoded PCM only: passthrough is never configured again here.
            if (current != null && current.sampleMimeType == MimeTypes.AUDIO_RAW && processor.needsReconfigure()) {
                val again = midStreamFormat ?: midStreamFormat(current).also { midStreamFormat = it }
                try { sink.configure(again, bufferSize, channels) }
                catch (_: AudioSink.ConfigurationException) { format = null } // Left as it is until the renderer configures again.
            }
        }
        val taken = sink.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        held = if (taken) null else buffer
        return taken
    }

    override fun flush() { sink.flush(); held = null }
    override fun reset() { sink.reset(); held = null }
}

/** [format] for a configure in the middle of its stream: the encoder delay and padding are not trimmed again. */
internal fun midStreamFormat(format: Format): Format =
    if (format.encoderDelay == 0 && format.encoderPadding == 0) format
    else format.buildUpon().setEncoderDelay(0).setEncoderPadding(0).build()
