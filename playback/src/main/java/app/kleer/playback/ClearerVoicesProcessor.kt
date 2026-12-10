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

/** The viewer's "Clearer voices" setting, set on the main thread and read on the playback thread. */
internal class ClearerVoicesSwitch {
    @Volatile var on: Boolean = false
}

/**
 * Runs [ClearerVoicesDsp] in the audio sink's processor chain (before the speed change), on decoded 16-bit or float
 * PCM in mono, stereo, 5.1 or 7.1. It is inactive, and so left out of the chain at no cost, while the setting is off,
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
    /** Coming into the chain: the effect fades in from nothing. */
    private var fadeIn = false

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val encoding = inputAudioFormat.encoding
        configuredSupported = (encoding == C.ENCODING_PCM_16BIT || encoding == C.ENCODING_PCM_FLOAT) &&
            inputAudioFormat.sampleRate > 0 && ClearerVoicesDsp.supports(inputAudioFormat.channelCount)
        // Stays in while a fade out is still under way.
        val wanted = configuredSupported && (setting.on || (configuredActive && dsp?.faded == false))
        if (wanted && !configuredActive) fadeIn = true
        configuredActive = wanted
        if (!wanted) return AudioProcessor.AudioFormat.NOT_SET
        return AudioProcessor.AudioFormat(inputAudioFormat.sampleRate, if (inputAudioFormat.channelCount > 2) 2 else
            inputAudioFormat.channelCount, encoding)
    }

    override fun onFlush() {
        if (!isActive) { dsp = null; return }
        val format = inputAudioFormat
        val current = dsp?.takeIf { it.inputChannels == format.channelCount && it.sampleRate == format.sampleRate }
            ?: ClearerVoicesDsp(format.sampleRate, format.channelCount).also { dsp = it }
        // A seek keeps the effect where it stands; coming in, it fades in.
        current.reset(mixAt = if (fadeIn) 0f else current.target)
        current.target = if (setting.on) 1f else 0f
        fadeIn = false
    }

    override fun onReset() { dsp = null; configuredActive = false; fadeIn = false }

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
 * unchanged (stereo, mono); a surround source mixed down to stereo needs a new AudioTrack, a short gap in the sound.
 * The clock follows the frames played, so the picture and position carry on undisturbed either way.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class ClearerVoicesSink(private val sink: AudioSink, private val processor: ClearerVoicesProcessor) :
    ForwardingAudioSink(sink) {
    private var format: Format? = null
    private var bufferSize = 0
    private var channels: IntArray? = null
    /** A buffer the sink did not take whole; nothing is configured until it has been. */
    private var held: ByteBuffer? = null

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        sink.configure(inputFormat, specifiedBufferSize, outputChannels)
        format = inputFormat; bufferSize = specifiedBufferSize; channels = outputChannels
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (buffer !== held) {
            held = null
            val current = format
            // Processors run on decoded PCM only: passthrough is never configured again here.
            if (current != null && current.sampleMimeType == MimeTypes.AUDIO_RAW && processor.needsReconfigure()) {
                try { sink.configure(current, bufferSize, channels) }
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
