package app.kleer.playback

import android.content.Context
import android.net.Uri
import android.os.Handler
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import java.util.Locale

/**
 * Process-wide audio output policy. Some receivers/soundbars advertise bitstream formats they then
 * refuse; after one such failure Kleer decodes to PCM for as long as the same audio outputs stay connected.
 * A change of outputs (the receiver switched off and on, another HDMI sink, a headset) gives passthrough
 * another try, so a transient failure does not cost surround sound until the app is force-stopped.
 */
internal object AudioOutputPolicy {
    /** The outputs present when passthrough failed, or null while passthrough is allowed. */
    @Volatile private var disabledFor: Set<String>? = null
    private var watching = false

    val passthroughDisabled: Boolean get() = disabledFor != null

    /** Pure core: remember the outputs passthrough failed on. */
    fun disable(outputs: Set<String>) { disabledFor = outputs }

    /** Pure core: the connected outputs are now [outputs]; a different set lifts the restriction. */
    fun outputsChanged(outputs: Set<String>) { if (disabledFor != null && disabledFor != outputs) disabledFor = null }

    fun reset() { disabledFor = null }

    fun disable(context: Context) {
        val audio = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
        disable(outputs(audio))
        if (audio == null || watching) return
        watching = true
        runCatching {
            // Registration reports the current devices once; that set equals the remembered one and changes nothing.
            audio.registerAudioDeviceCallback(object : android.media.AudioDeviceCallback() {
                override fun onAudioDevicesAdded(added: Array<out android.media.AudioDeviceInfo>?) = outputsChanged(outputs(audio))
                override fun onAudioDevicesRemoved(removed: Array<out android.media.AudioDeviceInfo>?) = outputsChanged(outputs(audio))
            }, Handler(android.os.Looper.getMainLooper()))
        }.onFailure { watching = false }
    }

    private fun outputs(audio: android.media.AudioManager?): Set<String> = runCatching {
        audio?.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)?.map { "${it.type}:${it.id}" }?.toSet()
    }.getOrNull() ?: emptySet()
}

/** Encoded (bitstream) audio formats a TV may pass through to a receiver instead of decoding. */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun isBitstreamAudio(sampleMimeType: String?): Boolean = sampleMimeType?.lowercase(Locale.ROOT) in setOf(
    MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC, MimeTypes.AUDIO_AC4, MimeTypes.AUDIO_TRUEHD,
    MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS, MimeTypes.AUDIO_DTS_X,
).map { it.lowercase(Locale.ROOT) }

@androidx.annotation.OptIn(UnstableApi::class)
internal class KleerRenderersFactory(context: Context, private val pcmOnly: Boolean,
    private val subtitleDelay: SubtitleDelay = SubtitleDelay(),
    /** Read on the playback thread: decode Dolby Vision as its base layer (see [KleerVideoRenderer]). */
    private val dolbyVisionBaseLayerOnly: (codecs: String?) -> Boolean = { false },
    /** Read on the playback thread: the viewer's sound timing (see [SoundDelaySink]). */
    private val soundDelay: SoundDelay = SoundDelay(),
    /** The playback thread reads the Loudness equalization setting (see [ClearerVoicesProcessor]). */
    private val clearerVoices: ClearerVoicesSwitch = ClearerVoicesSwitch()) : DefaultRenderersFactory(context) {
    val cueHistory = MatroskaCueHistory()
    init {
        // Fall back to another (often software) decoder when the preferred hardware decoder cannot start.
        setEnableDecoderFallback(true)
        // The bundled FFmpeg audio decoder (vendor/media3-decoder-ffmpeg) comes after the platform's decoders and
        // passthrough: it only takes formats the device cannot play itself (DTS, TrueHD, AC-3 on many phones).
        setExtensionRendererMode(EXTENSION_RENDERER_MODE_ON)
    }

    override fun buildTextRenderers(context: Context, output: androidx.media3.exoplayer.text.TextOutput, outputLooper: android.os.Looper,
        extensionRendererMode: Int, out: ArrayList<Renderer>) {
        val defaults = ArrayList<Renderer>()
        super.buildTextRenderers(context, output, outputLooper, extensionRendererMode, defaults)
        defaults.mapTo(out) { DelayedTextRenderer(it, subtitleDelay, cueHistory) }
    }

    override fun buildVideoRenderers(context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean, eventHandler: Handler, eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long, out: ArrayList<Renderer>) {
        val defaults = ArrayList<Renderer>()
        super.buildVideoRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, eventHandler,
            eventListener, allowedVideoJoiningTimeMs, defaults)
        out += KleerVideoRenderer(context, codecAdapterFactory, mediaCodecSelector, allowedVideoJoiningTimeMs,
            enableDecoderFallback, eventHandler, eventListener, MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY, dolbyVisionBaseLayerOnly)
        out += defaults.filterNot { it is MediaCodecVideoRenderer }
    }

    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink {
        // Both the platform and the FFmpeg audio renderers write to this one sink.
        val voices = ClearerVoicesProcessor(clearerVoices)
        return SoundDelaySink(ClearerVoicesSink(buildDefaultAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams, voices),
            voices), soundDelay)
    }

    /**
     * Media3's own sink, as DefaultRenderersFactory builds it, with the loudness equalization processor in its chain
     * (inactive, so left out of the chain, while the setting is off).
     */
    private fun buildDefaultAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean,
        voices: ClearerVoicesProcessor): AudioSink {
        // pcmOnly: no Context, so the sink keeps the stereo PCM capabilities instead of following HDMI/ARC reports.
        @Suppress("DEPRECATION")
        val builder = if (pcmOnly) DefaultAudioSink.Builder().setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
            else DefaultAudioSink.Builder(context)
        return builder.setEnableFloatOutput(enableFloatOutput).setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .setAudioProcessors(arrayOf(voices)).build()
    }
}

/**
 * The user's subtitle timing, shared between the engine (main thread) and the text renderer (playback
 * thread). Positive values show subtitles later.
 */
internal class SubtitleDelay {
    @Volatile var delayUs: Long = 0L
}

/**
 * Applies [SubtitleDelay] to embedded subtitles. Media3 1.5.1 has no offset API for them and its
 * TextRenderer is final, so this forwards everything and renders cues for the position minus the delay:
 * cues already read stay queued in the renderer until their shifted time comes (positive delay), and
 * cues ahead are read from the buffered sample queue early (negative delay).
 *
 * ExoPlayer hands the final stream's end position only to a TextRenderer it recognises by type. Without
 * it a delayed renderer could hold cues past the end of the media and never report ended, so it reports
 * ended once its final stream has been read to the end; the player still waits for the period's duration
 * and the other renderers before ending playback.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class DelayedTextRenderer(private val renderer: Renderer, private val delay: SubtitleDelay, private val history: MatroskaCueHistory) :
    androidx.media3.exoplayer.ForwardingRenderer(renderer) {
    override fun enable(configuration: RendererConfiguration, formats: Array<out Format>, stream: SampleStream,
        positionUs: Long, joining: Boolean, mayRenderStartOfStream: Boolean, startPositionUs: Long,
        offsetUs: Long, mediaPeriodId: MediaPeriodId) =
        super.enable(configuration, formats, cueStream(formats, stream, offsetUs), positionUs, joining,
            mayRenderStartOfStream, startPositionUs, offsetUs, mediaPeriodId)

    override fun replaceStream(formats: Array<out Format>, stream: SampleStream, startPositionUs: Long,
        offsetUs: Long, mediaPeriodId: MediaPeriodId) =
        super.replaceStream(formats, cueStream(formats, stream, offsetUs), startPositionUs, offsetUs, mediaPeriodId)

    private fun cueStream(formats: Array<out Format>, stream: SampleStream, offsetUs: Long): SampleStream =
        if (formats.singleOrNull()?.canReplayText == true)
            RecentCueStream(stream, offsetUs, formats.first().id, history) else stream

    // ExoPlayer identifies a period's stream by reference.
    override fun getStream() = (renderer.stream as? RecentCueStream)?.source ?: renderer.stream

    override fun resetPosition(positionUs: Long) {
        (renderer.stream as? RecentCueStream)?.clear()
        super.resetPosition(positionUs)
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        val delayUs = delay.delayUs
        val subtitleUs = delayedRenderPositionUs(positionUs, delayUs)
        val cues = renderer.stream as? RecentCueStream
        if (cues != null && cues.replayIfEarlier(subtitleUs, delayUs)) {
            val final = renderer.isCurrentStreamFinal
            renderer.resetPosition(subtitleUs)
            if (final) renderer.setCurrentStreamFinal()
        }
        renderer.render(subtitleUs, elapsedRealtimeUs)
        // Media3 1.5 reads only one transcoded cue per render. After a seek it can take several
        // calls to reach the line already in progress, a second apart when paused. Drain only
        // ready samples through that position, with a cap on work per frame.
        var remaining = 16
        while (cues != null && renderer.readingPositionUs <= maxOf(positionUs, subtitleUs) && !renderer.hasReadStreamToEnd() &&
            remaining-- > 0 && cues.isReady) {
            renderer.render(subtitleUs, elapsedRealtimeUs)
        }
    }

    override fun isEnded(): Boolean = renderer.isEnded || (renderer.isCurrentStreamFinal && renderer.hasReadStreamToEnd())
}

/**
 * Renderer time to render text for. Renderer positions carry Media3's renderer offset (10^12 µs for the
 * first period), so subtracting even the largest allowed delay cannot go negative; the floor is a guard.
 */
internal fun delayedRenderPositionUs(positionUs: Long, delayUs: Long): Long =
    if (delayUs == 0L) positionUs else (positionUs - delayUs).coerceAtLeast(0L)

/** Container extensions worth passing to the extractor ordering as a hint. */
private val hintableExtensions = setOf("mkv", "mk3d", "webm", "mp4", "m4v", "mov", "qt", "f4v", "3gp", "3g2", "avi", "divx",
    "ts", "m2t", "trp", "tsv", "m2ts", "mts", "mpg", "mpeg", "vob", "flv", "mp3", "aac", "ac3", "ec3", "flac", "ogg", "opus", "wav", "m4a")
/** Names Blu-ray and AVCHD clips use; Media3 does not know them, so the BDAV extractor is tried first for them. */
private val bdavExtensions = setOf("m2ts", "mts")

/** Media3 1.5.1's TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES (600 packets of 188 bytes), which is unstable API. */
private const val MEDIA3_TS_TIMESTAMP_SEARCH_BYTES = 600 * 188
/** High-bitrate transport streams need a wider search window to find their duration. */
private const val TS_TIMESTAMP_SEARCH_BYTES = MEDIA3_TS_TIMESTAMP_SEARCH_BYTES * 4
/**
 * Blu-ray transport streams reach 48 Mbps (UHD discs 128 Mbps) with PCRs up to 100 ms apart, about 1.6 MB
 * at worst; a window without a PCR leaves the file without a duration and unseekable. Only the start-up
 * duration read and each binary-search seek step read this much.
 */
internal const val BDAV_TIMESTAMP_SEARCH_BYTES = MEDIA3_TS_TIMESTAMP_SEARCH_BYTES * 16

internal fun extensionHint(name: String?): String? = name?.substringAfterLast('/')?.substringAfterLast('.', "")
    ?.lowercase(Locale.ROOT)?.takeIf { it in hintableExtensions }

/**
 * Extractors are tried in an order derived from the URL and Content-Type. Torrent URIs and opaque
 * debrid/proxy URLs carry neither, so an MP3-headed AVI could be sniffed as audio only. When the URL
 * itself has no usable extension, order the extractors by the file name the source declared.
 * [matroskaFrameRate] exposes each MKV video track's declared frame rate (see DeclaredFrameRate.kt).
 * Blu-ray/AVCHD (192-byte packet) transport streams get their own extractor (see Bdav.kt).
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun kleerExtractors(hintExtension: String?, matroskaFrameRate: Boolean = false,
    cueHistory: MatroskaCueHistory? = null): ExtractorsFactory {
    val defaults = DefaultExtractorsFactory()
        // Seek in MP3/ADTS/AMR files that have no seek table instead of reporting them unseekable.
        .setConstantBitrateSeekingEnabled(true)
        .setTsExtractorTimestampSearchBytes(TS_TIMESTAMP_SEARCH_BYTES)
    return KleerExtractorsFactory(defaults, hintExtension, matroskaFrameRate, cueHistory)
}

/**
 * BDAV goes first when the name says .m2ts/.mts and last otherwise: it only claims files whose packets
 * are 192 bytes apart, so a plain TS named .m2ts still reaches TsExtractor, and an extensionless debrid
 * link is tried with every default extractor before it.
 */
internal fun <T> orderWithBdav(base: List<T>, bdav: T, first: Boolean): List<T> = if (first) listOf(bdav) + base else base + bdav

/**
 * The media source factory configures subtitle transcoding through these setters; a wrapper must
 * forward them, or embedded text tracks would reach the renderer untranscoded and fail playback.
 * They are also kept here because a substituted MatroskaExtractor and the BDAV extractor must be built the same way.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class KleerExtractorsFactory(private val delegate: ExtractorsFactory, private val hintExtension: String?,
    private val matroskaFrameRate: Boolean, private val cueHistory: MatroskaCueHistory? = null,
    private val bdav: (textTranscoding: Boolean, SubtitleParser.Factory) -> Extractor = { transcoding, parsers ->
        BdavExtractor.create(transcoding, parsers, BDAV_TIMESTAMP_SEARCH_BYTES)
    }) : ExtractorsFactory {
    // DefaultExtractorsFactory's own defaults; the setters run on the main thread, createExtractors on loaders.
    @Volatile private var textTranscoding = true
    @Volatile private var subtitleParserFactory: SubtitleParser.Factory = DefaultSubtitleParserFactory()

    override fun experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled: Boolean): ExtractorsFactory {
        delegate.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled)
        textTranscoding = textTrackTranscodingEnabled
        return this
    }
    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory {
        delegate.setSubtitleParserFactory(subtitleParserFactory)
        this.subtitleParserFactory = subtitleParserFactory
        return this
    }
    override fun createExtractors(): Array<Extractor> =
        orderWithBdav(substitute(delegate.createExtractors()).asList(), bdav(textTranscoding, subtitleParserFactory),
            first = hintExtension in bdavExtensions).toTypedArray()
    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> {
        val named = extensionHint(uri.lastPathSegment)
        val hinted = if (hintExtension == null || named != null) uri else Uri.parse("hint:///media.$hintExtension")
        return orderWithBdav(substitute(delegate.createExtractors(hinted, responseHeaders)).asList(),
            bdav(textTranscoding, subtitleParserFactory), first = (named ?: hintExtension) in bdavExtensions).toTypedArray()
    }

    /**
     * Mirrors DefaultExtractorsFactory's `MatroskaExtractor(subtitleParserFactory, matroskaFlags |
     * (textTrackTranscodingEnabled ? 0 : FLAG_EMIT_RAW_SUBTITLE_DATA))`. Kleer never sets matroskaFlags;
     * if it starts to, pass them here too. Subclasses (none today) are left alone. The substitute is used on every
     * device, because it also puts a mislabelled Dolby Vision codec right; only the frame rate is optional.
     */
    private fun substitute(extractors: Array<Extractor>): Array<Extractor> =
        Array(extractors.size) { index ->
            val extractor = extractors[index]
            if (extractor.javaClass != MatroskaExtractor::class.java) extractor else FrameRateTaggingExtractor(
                DurationRecordingMatroskaExtractor(subtitleParserFactory, if (textTranscoding) 0 else MatroskaExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA),
                tagFrameRate = matroskaFrameRate, cueHistory = cueHistory)
        }
}


/**
 * On Android 12+ TVs, ask the display to switch to the content's frame rate even when the switch is
 * not seamless; the system then follows the user's "Match content frame rate" setting (Never /
 * Seamless only / Always). Media3's default only requests seamless switches, so 24p films judder on
 * 60 Hz output for users who chose "Always". Phones keep Media3's default behaviour.
 * The rate comes from the container (MP4, MKV DefaultDuration, HLS/DASH manifests) or, when it
 * declares none, from the timestamps of rendered frames (TS, AVI, MPG).
 *
 * One matcher serves the process ([shared]), because the mode outlives a player: every start of a source (the next
 * episode, a restart after a fault, another source in place of a dead one) is a new engine with a new player on
 * the same surface. A TV blanks for seconds on each change of mode, so the mode a source leaves is kept for the
 * source that follows it, and a source does not start playing while the TV is changing mode for it ([StartHold]).
 *
 * The surface's vote alone does neither on a Google TV Streamer (seen 2026-11-12): the system acts on it only while
 * frames are being shown, so a paused first frame changes nothing, and it falls back to the default mode the moment
 * the old player's decoder leaves the surface. So where the viewer chose "Always", the mode is also asked for by the
 * window (preferredDisplayModeId), which needs no frames. The window request is not checked against the viewer's
 * setting by the system, which is why it is made only under "Always".
 *
 * The window's request also outlives the player's view: the next episode is found on another screen, so the view
 * and its surface are gone for those seconds. The request ends when a source needs another mode, when nothing
 * follows a source for [HANDOVER_MS], or when the app says playback is over ([leave], [releaseDisplayMode]).
 * Main thread.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class FrameRateMatcher private constructor(context: Context) {
    private val television = context.getSystemService(android.app.UiModeManager::class.java)?.currentModeType ==
        android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
    internal val enabled = television && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S
    private val main = Handler(android.os.Looper.getMainLooper())
    private val displays = if (enabled) context.getSystemService(android.hardware.display.DisplayManager::class.java) else null
    private var view: androidx.media3.ui.PlayerView? = null
    private var frameListener: RenderedFrameRateListener? = null
    // Its source is the current player; the bookkeeping lives apart from Android (see FrameRateVote).
    private val votes = FrameRateVote<androidx.media3.exoplayer.ExoPlayer>(enabled, ::vote)
    private val hold = StartHold({ delayMs, action ->
        val posted = Runnable(action)
        main.postDelayed(posted, delayMs)
        val cancel = { main.removeCallbacks(posted) }
        cancel
    })
    private var watchingDisplay = false
    // The window asked for a display mode, and the mode; held weakly, the activity is not ours to keep.
    private var windowAsked: java.lang.ref.WeakReference<android.view.Window>? = null
    private var windowModeId = 0
    private val displayListener = object : android.hardware.display.DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != android.view.Display.DEFAULT_DISPLAY) return
            val rate = displayMode()?.refreshRate ?: return
            if (hold.displayChanged(rate)) note("display at ${hz(rate)} Hz, starting in $MODE_SETTLE_MS ms")
        }
    }
    /** No source took over the mode the last one left: give the display back. */
    private val expire = Runnable { if (votes.source == null) { note("mode given back: nothing followed"); giveUp() } }

    /**
     * A new player on this display. Media3 keeps its seamless-only estimate until the content frame rate is actually
     * known. Returns true when the player must not be started yet: [start] is then called, once, when the display
     * is ready for it (at once when no change of mode is coming). A source that ends first is never started.
     */
    fun configure(next: androidx.media3.exoplayer.ExoPlayer, start: () -> Unit = {}): Boolean {
        removeFrameListener()
        main.removeCallbacks(expire)
        hold.cancel()
        votes.begin(next)
        if (!enabled) return false
        // Media3 clears the frame rate of every surface it is newly given (it cannot know what was set before), which
        // would undo the mode the last source left. Called before the player gets the surface, this stops it.
        if (modeHeld) setMedia3Matching(next, on = false)
        // The listener reports at most once, on the playback thread; a report for a replaced or cleared player is dropped.
        val listener = RenderedFrameRateListener { rate -> main.post { votes.report(next, rate) } }
        try { next.setVideoFrameMetadataListener(listener); frameListener = listener } catch (_: RuntimeException) {}
        // Only a change the viewer allowed to blank the screen is waited for; a seamless one needs no wait.
        if (!blankingSwitchesAllowed() || hold.declined) return false
        watchDisplay()
        hold.arm {
            if (hold.declined) note("the display did not change in $MODE_SWITCH_WAIT_MS ms: starting, and not waiting again")
            start()
        }
        return true
    }

    private fun removeFrameListener() {
        val listener = frameListener ?: return
        frameListener = null
        try { votes.source?.clearVideoFrameMetadataListener(listener) } catch (_: RuntimeException) {}
    }

    /** [from]'s video format is known. A rate it declares is voted for; without one, a mode left by the source before goes. */
    fun video(from: androidx.media3.exoplayer.ExoPlayer, frameRate: Float) {
        if (from !== votes.source) return
        val declared = frameRate.isFinite() && frameRate in 10f..240f
        if (declared) votes.apply(frameRate) else giveUpInherited(from)
        if (!hold.holding || hold.decided) return
        // Wait only for a mode the window was asked for and the display is not in yet. A surface vote alone is not
        // waited for: the system does not act on it before the video plays.
        // Nor is anything waited for without a surface on screen: a window that is not showing changes no mode.
        val mode = displayMode()
        if (declared && windowModeId != 0 && mode != null && mode.modeId != windowModeId && holder?.surface?.isValid == true) {
            note("holding the start for mode $windowModeId, display at ${hz(mode.refreshRate)} Hz")
            hold.await(mode.refreshRate)
        } else hold.release()
    }

    /** [from] plays no video (audio only, or no video track this device can decode). */
    fun noVideo(from: androidx.media3.exoplayer.ExoPlayer) {
        if (from !== votes.source) return
        giveUpInherited(from)
        hold.release()
    }

    /** No rate is known for [from]: a mode it inherited goes, and Media3's own seamless-only matching is its again. */
    private fun giveUpInherited(from: androidx.media3.exoplayer.ExoPlayer) {
        val inherited = modeHeld
        votes.undeclared()
        if (!votes.rated) askWindow(0f)
        if (inherited && !modeHeld) setMedia3Matching(from, on = true)
    }

    private fun setMedia3Matching(player: androidx.media3.exoplayer.ExoPlayer, on: Boolean) {
        try {
            player.setVideoChangeFrameRateStrategy(if (on) androidx.media3.common.C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
                else androidx.media3.common.C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
        } catch (_: RuntimeException) {}
    }

    /** [from] is ready to play. A start still held without a mode being awaited (nothing reported a format) goes ahead. */
    fun ready(from: androidx.media3.exoplayer.ExoPlayer) {
        if (from === votes.source && hold.holding && !hold.decided) hold.release()
    }

    private var holder: android.view.SurfaceHolder? = null
    // A recreated surface (screensaver, Home and back) has no frame-rate vote: request it again.
    private val surfaceCallback = object : android.view.SurfaceHolder.Callback {
        override fun surfaceCreated(h: android.view.SurfaceHolder) { votes.surfaceLost(); votes.renew() }
        override fun surfaceChanged(h: android.view.SurfaceHolder, format: Int, width: Int, height: Int) {}
        override fun surfaceDestroyed(h: android.view.SurfaceHolder) {
            votes.surfaceLost()
            // A start is not held for a picture that is not on screen (Home, or the TV going to sleep, during the wait).
            hold.release()
            // Between sources the view is let go. What the window was asked stands: the next source may be on its way.
            if (votes.source == null) dropView()
        }
    }

    fun attach(next: androidx.media3.ui.PlayerView) {
        if (view === next) return
        dropView()
        // A view in the same window keeps the mode asked of that window: dropping it and asking again could send
        // the TV through its default mode. One in another window starts over.
        if (windowAsked?.get().let { it != null && it !== windowOf(next) }) askWindow(0f)
        view = next
        holder = if (enabled) (next.videoSurfaceView as? android.view.SurfaceView)?.holder?.also { it.addCallback(surfaceCallback) } else null
        // A replacement view keeps the source's rate: its surface callback requests it, or now if the surface exists.
        if (holder?.surface?.isValid == true) votes.renew()
    }

    /**
     * [player]'s source ended. Its player is let go, so a rate report it posted just before (or during) its release
     * finds no source and cannot vote. Its mode stays for [HANDOVER_MS]: the next source on this surface (which is
     * usually at the same rate) then plays without the TV changing mode twice in between.
     */
    fun clear(player: androidx.media3.exoplayer.ExoPlayer?) {
        if (player == null || player !== votes.source) return
        removeFrameListener()
        hold.cancel()
        votes.end()
        main.removeCallbacks(expire)
        if (modeHeld) main.postDelayed(expire, HANDOVER_MS) else unbindIfIdle()
    }

    /**
     * [gone] left the screen: its surface's vote goes with it, and the long-lived holder must not keep us. The mode
     * asked of the window stands, for the next episode being found on another screen; [leave] or [clear] end it.
     */
    fun detach(gone: androidx.media3.ui.PlayerView) {
        if (view !== gone) return
        hold.release()
        dropView()
    }

    /** Playback is over as far as the viewer is concerned (back among the browse screens): the display's own mode returns now. */
    fun leave() {
        if (!modeHeld) return
        hold.release()
        giveUp()
    }

    /** The engine that played [player] (null when it never made one) is released. A mode it leaves is kept as in [clear]. */
    fun release(player: androidx.media3.exoplayer.ExoPlayer?) {
        clear(player)
        unbindIfIdle()
    }

    /** A mode is asked for, by the surface's vote or of the window. */
    private val modeHeld: Boolean get() = votes.standing != 0f || windowModeId != 0

    private fun unbindIfIdle() { if (votes.source == null && !modeHeld) dropView() }

    /** Withdraws everything asked of the display. */
    private fun giveUp() {
        main.removeCallbacks(expire)
        votes.withdraw()
        askWindow(0f)
    }

    /** Lets the view go, and the vote on its surface with it. */
    private fun dropView() {
        if (votes.standing != 0f) set(0f)
        votes.surfaceLost()
        holder?.removeCallback(surfaceCallback)
        holder = null
        view = null
    }

    /** The display and what was asked of it, for the playback details; null where nothing is matched (phones). */
    fun describe(): String? {
        if (!enabled) return null
        val mode = displayMode() ?: return null
        val asked = votes.standing
        return "${mode.physicalWidth}×${mode.physicalHeight} · ${hz(mode.refreshRate)} Hz" + when {
            asked == 0f -> " · not matched to the video"
            showsFrameRateEvenly(mode.refreshRate, asked) -> " · matched"
            else -> " · asked for ${hz(asked)}"
        }
    }

    private fun displayMode(): android.view.Display.Mode? =
        try { displays?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.mode } catch (_: RuntimeException) { null }

    @android.annotation.SuppressLint("NewApi")
    private fun blankingSwitchesAllowed(): Boolean = try {
        displays?.matchContentFrameRateUserPreference == android.hardware.display.DisplayManager.MATCH_CONTENT_FRAMERATE_ALWAYS
    } catch (_: RuntimeException) { false }

    private fun windowOf(view: android.view.View?): android.view.Window? {
        var context = view?.context
        while (context is android.content.ContextWrapper) {
            if (context is android.app.Activity) return context.window
            context = context.baseContext
        }
        return null
    }

    /**
     * Asks the player's window for the display mode that shows [rate] fps (0 gives the request up). Nothing is asked
     * when the display's mode already shows the rate, or can reach one that does without blanking: a request made
     * earlier then stands, and the surface's vote covers the rest.
     */
    @android.annotation.SuppressLint("NewApi")
    private fun askWindow(rate: Float) {
        try {
            if (rate == 0f || !blankingSwitchesAllowed()) { setWindowMode(windowAsked?.get(), 0); return }
            // Between views (the next episode is on its way) the window asked before is the one to ask again.
            val window = windowOf(view) ?: windowAsked?.get() ?: return
            val mode = displayMode() ?: return
            val offered = displays?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.supportedModes.orEmpty()
                .filter { it.physicalWidth == mode.physicalWidth && it.physicalHeight == mode.physicalHeight }
            val pick = modeFor(mode.refreshRate, mode.alternativeRefreshRates, FloatArray(offered.size) { offered[it].refreshRate }, rate)
            if (pick < 0) return
            windowAsked?.get()?.let { if (it !== window) setWindowMode(it, 0) }
            setWindowMode(window, offered[pick].modeId)
            note("window asked for mode ${offered[pick].modeId} (${hz(offered[pick].refreshRate)} Hz), display at ${hz(mode.refreshRate)} Hz")
        } catch (_: RuntimeException) {}
    }

    private fun setWindowMode(window: android.view.Window?, modeId: Int) {
        if (modeId == 0) {
            if (windowModeId != 0) note("window mode given up")
            windowAsked = null; windowModeId = 0
        }
        if (window == null) return
        val attributes = window.attributes
        if (attributes.preferredDisplayModeId != modeId) {
            attributes.preferredDisplayModeId = modeId
            window.attributes = attributes
        }
        if (modeId != 0) { windowAsked = java.lang.ref.WeakReference(window); windowModeId = modeId }
    }

    private fun watchDisplay() {
        if (watchingDisplay) return
        try { displays?.registerDisplayListener(displayListener, main); watchingDisplay = true } catch (_: RuntimeException) {}
    }

    private fun vote(rate: Float): Boolean {
        val player = votes.source
        if (rate != 0f && player != null) {
            setMedia3Matching(player, on = false)
            // Media3 takes that in on its playback thread. A seamless-only vote it was just making there lands after
            // ours and replaces it, and the film stays on 60 Hz (seen with a Dolby Vision file on a Google TV
            // Streamer). This message is handled after the change, so asking again then is the last word.
            try {
                player.createMessage { _, _ -> if (votes.source === player && votes.standing == rate) set(rate) }
                    .setLooper(main.looper).send()
            } catch (_: RuntimeException) {}
        }
        askWindow(rate)
        return set(rate).also { taken ->
            if (taken) note(if (rate == 0f) "vote withdrawn" else "vote ${hz(rate)} fps, display at ${displayMode()?.refreshRate?.let(::hz)} Hz")
        }
    }

    @android.annotation.SuppressLint("NewApi")
    private fun set(rate: Float): Boolean {
        val surface = (view?.videoSurfaceView as? android.view.SurfaceView)?.holder?.surface ?: return false
        if (!surface.isValid) return false
        return try {
            surface.setFrameRate(rate, android.view.Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                android.view.Surface.CHANGE_FRAME_RATE_ALWAYS)
            true
        } catch (_: RuntimeException) { false }
    }

    /** Numbers only (rates and times): what the display was asked and when, readable afterwards with `adb logcat -s KleerVideo`. */
    private fun note(message: String) { try { android.util.Log.i(TAG, message) } catch (_: RuntimeException) {} }

    companion object {
        private const val TAG = "KleerVideo"
        /**
         * How long a mode outlives its source. Covers the countdown to the next episode (10 s) and a slow start of
         * it, and a restart after a fault; past it the ended or error screen gets the display's own mode back.
         */
        const val HANDOVER_MS = 45_000L
        @Volatile private var instance: FrameRateMatcher? = null
        /** The matcher, if anything has played in this process. */
        fun existing(): FrameRateMatcher? = instance
        fun shared(context: Context): FrameRateMatcher = instance ?: synchronized(this) {
            instance ?: FrameRateMatcher(context.applicationContext).also { instance = it }
        }
        private fun hz(rate: Float) = String.format(Locale.ROOT, "%.3f", rate)
    }
}

/**
 * Playback is over for the viewer: the player and the screen that prepares the next video are both gone. Gives the
 * display its own mode back at once, where a video's mode would otherwise be kept a while for a source that follows.
 * Main thread.
 */
fun releaseDisplayMode() { FrameRateMatcher.existing()?.leave() }

/**
 * The display-mode vote of [FrameRateMatcher], kept apart from Android so source switches are
 * unit-testable. Only reports from [source] (the current player) count; [vote] asks the surface for a
 * rate (0 withdraws it) and says whether the surface took it.
 */
internal class FrameRateVote<P : Any>(private val enabled: Boolean, private val vote: (Float) -> Boolean) {
    var source: P? = null
        private set
    // The rate this source's display mode was chosen for; kept across view and surface changes.
    private var lastRate: Float? = null
    private var rateChanges = 0
    private var requested = 0f
    // Whether this source has asked for [requested] itself; a vote it inherited was the previous player's.
    private var asserted = false
    /** The rate the surface currently holds a vote for; 0 when none. */
    val standing: Float get() = requested
    /** Whether a rate is known for the source, declared or measured. */
    val rated: Boolean get() = lastRate != null

    /**
     * A new player. The vote of the source before it is left standing: most sources follow one of the same rate (the
     * next episode, the same source started again), and withdrawing it would send the TV through its default mode
     * and back, blanking twice. The new source keeps it, replaces it, or drops it ([undeclared]).
     */
    fun begin(next: P) {
        forget()
        source = next
    }

    /** The source ended: forget it, so reports its player still has queued are dropped. Its vote stands (see [begin]). */
    fun end() {
        forget()
        source = null
    }

    /** A rate measured on [from]'s rendered frames, posted from the playback thread. */
    fun report(from: P, rate: Float) { if (from === source) apply(rate) }

    fun apply(frameRate: Float?) {
        if (!enabled || source == null || frameRate == null || !frameRate.isFinite() || frameRate < 10f || frameRate > 240f) return
        // A mode inherited from the source before counts as held: one that shows this rate evenly is kept.
        val target = frameRateTarget(lastRate ?: requested.takeIf { it != 0f }, rateChanges, snapFrameRate(frameRate))
        if (target != lastRate) rateChanges++
        lastRate = target
        // Asked even when the surface already holds this rate from the source before: the vote also takes the
        // decision away from this player's Media3, which would otherwise replace it with a seamless-only one.
        if ((target != requested || !asserted) && vote(target)) { requested = target; asserted = true }
    }

    /**
     * The source's video declares no rate, or it has no video. A mode inherited from the source before is given up,
     * so a source whose rate is never known does not keep the last one's mode; a rate measured later votes afresh.
     */
    fun undeclared() { if (source != null && lastRate == null) withdraw() }

    /** The surface was destroyed or recreated, and its vote with it. */
    fun surfaceLost() { requested = 0f; asserted = false }

    /** Ask again for the source's rate: a recreated surface or a new view. */
    fun renew() { lastRate?.let(::apply) }

    fun withdraw() {
        if (enabled && requested != 0f) vote(0f)
        requested = 0f
        asserted = false
    }

    private fun forget() {
        lastRate = null
        rateChanges = 0
        asserted = false
    }
}

/**
 * True when the display is about to change mode, with a blank screen, for [content] fps: its mode at [current] Hz
 * does not show the rate evenly, no mode it can reach without blanking ([seamless]) does, and one of the modes it
 * [offered] at this resolution does. 23.976 on 24 Hz or 59.94 on 60 Hz is not even: the system changes mode for those too.
 */
internal fun expectsModeSwitch(current: Float, seamless: FloatArray, offered: FloatArray, content: Float): Boolean =
    modeFor(current, seamless, offered, content) >= 0

/**
 * Which of the modes [offered] (refresh rates, at the display's resolution) to ask for so [content] fps is shown
 * evenly, or -1 when there is nothing to ask: the mode at [current] Hz already shows it, one reachable without
 * blanking ([seamless]) does, or no mode offered suits. The exact rate comes before a multiple of it (25 before 50),
 * and both before a mode that is only close (24 for 23.976 on a display without 23.976).
 */
internal fun modeFor(current: Float, seamless: FloatArray, offered: FloatArray, content: Float): Int {
    if (showsFrameRateEvenly(current, content) || seamless.any { showsFrameRateEvenly(it, content) }) return -1
    val exact = offered.indices.filter { showsFrameRateEvenly(offered[it], content) }.minByOrNull { offered[it] }
    if (exact != null) return exact
    return offered.indices.filter { nearlyShowsFrameRate(offered[it], content) }
        .minWithOrNull(compareBy({ kotlin.math.round(offered[it] / content) }, { kotlin.math.abs(offered[it] / kotlin.math.round(offered[it] / content) - content) })) ?: -1
}

/** Like [showsFrameRateEvenly] within 0.5%: a mode the system may pick for the rate when it has no exact one (24 for 23.976). */
internal fun nearlyShowsFrameRate(mode: Float, content: Float): Boolean {
    if (!(mode > 0f) || !(content > 0f) || !mode.isFinite() || !content.isFinite()) return false
    val ratio = mode / content
    val multiple = kotlin.math.round(ratio)
    return multiple >= 1f && kotlin.math.abs(ratio - multiple) <= multiple * 0.005f
}

/** How long after it is asked the display may take to report its new mode before the video starts anyway. */
internal const val MODE_SWITCH_WAIT_MS = 3_000L
/**
 * How long after the display reports its new mode the video starts. Android reports the change when the output has
 * switched; the TV then needs a moment to lock onto the new signal, and shows and plays nothing until it has.
 */
internal const val MODE_SETTLE_MS = 2_000L

/**
 * Keeps a source from starting while the TV changes display mode for it. The change blanks the TV (picture and its
 * own speakers) for seconds; a video already playing loses those seconds. So the player is created paused ([arm]),
 * the mode is asked for as soon as the video's rate is known ([await]), and the player is started ([release]) when
 * the display has changed and settled, or at once when no change is coming. It loads meanwhile. Kept apart from
 * Android for unit tests: [later] runs an action after a delay and returns its cancellation.
 *
 * If the display does not change within [maxWaitMs] of being asked, the video starts and no later source is held in
 * this process ([declined]): a device that does not act on the request costs one wait, not one per video.
 */
internal class StartHold(private val later: (delayMs: Long, action: () -> Unit) -> () -> Unit,
    private val maxWaitMs: Long = MODE_SWITCH_WAIT_MS, private val settleMs: Long = MODE_SETTLE_MS) {
    private var start: (() -> Unit)? = null
    // The display's rate when the wait for its change began; NaN while none is awaited.
    private var awaitedFrom = Float.NaN
    private var settling = false
    private var cancelTimer: (() -> Unit)? = null
    var declined = false
        private set

    val holding: Boolean get() = start != null
    /** A change of mode is awaited or settling: the start is no longer released for want of one. */
    val decided: Boolean get() = !awaitedFrom.isNaN() || settling

    fun arm(onStart: () -> Unit) {
        cancel()
        start = onStart
    }

    /** The source is gone: it is never started. */
    fun cancel() {
        cancelTimer?.invoke()
        cancelTimer = null
        start = null
        awaitedFrom = Float.NaN
        settling = false
    }

    fun release() {
        val action = start
        cancel()
        action?.invoke()
    }

    /** The display, now at [displayRate] Hz, has just been asked to change mode. */
    fun await(displayRate: Float) {
        if (start == null || decided) return
        awaitedFrom = displayRate
        cancelTimer?.invoke()
        cancelTimer = later(maxWaitMs) { cancelTimer = null; declined = true; release() }
    }

    /** The display is now at [displayRate] Hz. True when that is the awaited change and the start follows after the settling time. */
    fun displayChanged(displayRate: Float): Boolean {
        if (start == null || awaitedFrom.isNaN() || settling || kotlin.math.abs(displayRate - awaitedFrom) < 0.01f) return false
        settling = true
        awaitedFrom = Float.NaN
        cancelTimer?.invoke()
        cancelTimer = later(settleMs) { cancelTimer = null; release() }
        return true
    }
}

/**
 * The rate a source's display mode should follow when [next] arrives. Each non-seamless switch blanks
 * a TV for seconds, so a mode that already shows [next] evenly is kept (adaptive renditions such as
 * 1080p50 / 540p25), and after [MAX_FRAME_RATE_CHANGES] different rates a source keeps its mode.
 */
internal fun frameRateTarget(held: Float?, changes: Int, next: Float): Float = when {
    held == null -> next
    showsFrameRateEvenly(held, next) || changes >= MAX_FRAME_RATE_CHANGES -> held
    else -> next
}

/** The first rate, plus one correction (30 then 60, or a mixed-rate ladder); never an oscillation. */
internal const val MAX_FRAME_RATE_CHANGES = 2

/**
 * True when a display mode chosen for [held] fps already shows [next] fps evenly: the same rate or an
 * exact divisor (30 on 60, 25 on 50, 23.976 on 47.952). 24 on 60 or 23.976 on 24 are not even.
 */
internal fun showsFrameRateEvenly(held: Float, next: Float): Boolean {
    if (!(held > 0f) || !(next > 0f) || !held.isFinite() || !next.isFinite()) return false
    val ratio = held / next
    val multiple = kotlin.math.round(ratio)
    return multiple >= 1f && kotlin.math.abs(ratio - multiple) <= multiple * 0.0002f
}
