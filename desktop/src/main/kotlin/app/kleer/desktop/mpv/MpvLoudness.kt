package app.kleer.desktop.mpv

import app.kleer.desktop.Platform
import app.kleer.ui.LOUDNESS_EQUALIZATION

/** One labelled filter per player. Never replace the viewer's filters or change mpv's volume. */
internal class MpvLoudness(private val player: Mpv, private val supported: Boolean = supportedAtStartup) {
    private val passthroughConfigured = !player.get("audio-spdif").isNullOrBlank()
    private var format: String? = null
    private var installed = false
    private var enabled = false

    private val unavailable: String? get() = when {
        format?.startsWith("spdif-") == true -> "unavailable with audio passthrough"
        !supported -> "unavailable with this mpv build"
        else -> null
    }

    init {
        player.command("keybind", "Ctrl+l", "script-message kleer loudness")
        if (Platform.mac) player.command("keybind", "Meta+l", "script-message kleer loudness")
        player.observe("audio-params/format", LibMpv.FORMAT_STRING)
    }

    fun setEnabled(value: Boolean, announce: Boolean = false) {
        enabled = value
        update(announce)
    }

    /** A track switch can move from decoded audio to a receiver's bitstream and back. */
    fun audioFormatChanged(value: String?) {
        if (value == null || value == format) return
        val previous = unavailable
        format = value
        update(announce = enabled && (previous != unavailable || !supported))
    }

    /** Keep the saved choice when the current track cannot use it. */
    fun acceptShortcut(): Boolean {
        val reason = unavailable ?: return true
        show(reason)
        return false
    }

    private fun update(announce: Boolean) {
        // Usually install before loadfile so even the first sample is limited. With a receiver configured,
        // wait for the decoder: trying to filter a bitstream makes mpv disable the filter.
        if (enabled && passthroughConfigured && format == null) return
        val want = enabled && unavailable == null
        if (want != installed) {
            val ok = if (want) player.command("af", "add", FILTER) else player.command("af", "remove", LABEL)
            if (!ok) {
                show(if (want) "unavailable with this mpv build" else "could not be turned off")
                return
            }
            installed = want
        }
        if (announce) show(unavailable ?: if (installed) "on" else "off")
    }

    private fun show(message: String) {
        val text = "$LOUDNESS_EQUALIZATION $message"
        if (!player.command("script-message-to", "kleer_controls", "kleer-notice", text)) {
            player.command("show-text", text, "2000")
        }
    }

    companion object {
        private const val LABEL = "@kleer-loudness"
        // Match Android's 6 dB centre emphasis relative to the usual downmix. Mix in float before
        // compression so even correlated surround channels retain headroom. Mono stays mono.
        private const val MIX = "aformat=sample_fmts=fltp,aresample=clev=1.414:slev=0.707:lfe_mix_level=0.5," +
            "aformat=channel_layouts=mono|stereo"
        // Cancel the 8 dB makeup below the noise floor. Compress above -31 dBFS at 8:1, following
        // the louder channel so the stereo image stays put. Attack and release are in milliseconds.
        private const val GATE = "agate=threshold=0.0025119:ratio=2:range=0.398107:attack=1:release=100:knee=1:link=maximum"
        private const val COMPRESS = "acompressor=threshold=0.028184:ratio=8:attack=38:release=60:knee=2:" +
            "makeup=2.511886:link=maximum:detection=rms"
        // -10 dBFS ceiling. Disable auto makeup and compensate the 2 ms lookahead, including at EOF.
        private const val LIMIT = "alimiter=limit=0.316228:level=0:attack=2:release=15:latency=1"
        internal const val FILTER = "$LABEL:lavfi=[$MIX,$GATE,$COMPRESS,$LIMIT]"

        // Windows and macOS bundle mpv. Linux uses the system build, which can omit FFmpeg filters.
        private val supportedAtStartup by lazy { !Platform.linux || Mpv.supportsAudioFilter(FILTER) }
    }
}
