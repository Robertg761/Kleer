package app.kleer.desktop.mpv

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Exercise the libmpv used by the app. All output goes to PCM files or the null device. */
class MpvLoudnessTest {
    @Test fun startupProbeDistinguishesWorkingAndMissingFilters() {
        assertTrue(Mpv.supportsAudioFilter(MpvLoudness.FILTER))
        assertFalse(Mpv.supportsAudioFilter("lavfi=[kleer_nonexistent_filter]"))
    }

    @Test fun dialogueSurvivesLoudScenesAndBothEndsOfTheFileAreLimited() {
        val off = render("stereo", 2, enabled = false)
        assertEquals(2 * FRAMES, off.size)
        val quiet = db(off, 2, 12_000)
        val loud = db(off, 2, 45_000)
        assertTrue(loud - quiet > 25)
        assertTrue(off.first() > 0.98 && off.last() > 0.98)

        for ((layout, channels) in listOf("mono" to 1, "stereo" to 2, "5.1" to 6, "7.1" to 8)) {
            val samples = render(layout, channels, enabled = true)
            val outputs = minOf(channels, 2)
            assertEquals(FRAMES * outputs, samples.size, layout)
            val speech = db(samples, outputs, 12_000)
            val action = db(samples, outputs, 45_000)
            val recovery = db(samples, outputs, 72_000)
            assertTrue(speech > quiet + 3, "$layout dialogue $speech")
            assertTrue(action < loud - 10 && action - speech in 0.0..6.0, "$layout dialogue $speech, action $action")
            assertEquals(speech, recovery, 0.5, "$layout recovery")
            assertTrue(samples.all { abs(it) <= 0.317 }, "$layout peak")
            assertTrue(samples.first() > 0.3 && samples.last() > 0.3, "$layout first and last samples")
        }
    }

    @Test fun togglingOnlyChangesKleersFilterAndPreservesTheChoiceAcrossPassthrough() {
        withPlayer { player ->
            player.option("ao", "null")
            player.option("af", "@viewer:volume=0.9")
            player.option("audio-spdif", "ac3")
            player.initialize(renderVideo = false)
            val original = player.get("af")
            val filter = MpvLoudness(player)
            filter.setEnabled(false)
            filter.setEnabled(true)
            assertEquals(original, player.get("af"))
            filter.audioFormatChanged("spdif-ac3")
            assertFalse(filter.acceptShortcut())
            assertEquals(original, player.get("af"))
            filter.audioFormatChanged("floatp")
            assertTrue(filter.acceptShortcut())
            val active = player.get("af").orEmpty()
            assertTrue(active.contains("@kleer-loudness:") && active.contains("@viewer:"))
            filter.setEnabled(true)
            assertEquals(active, player.get("af"))
            filter.audioFormatChanged("spdif-dts")
            assertEquals(original, player.get("af"))
            filter.audioFormatChanged("s16")
            assertEquals(active, player.get("af"))
            filter.setEnabled(false, announce = true)
            assertEquals(original, player.get("af"))
            val unavailable = MpvLoudness(player, supported = false)
            unavailable.setEnabled(true)
            unavailable.audioFormatChanged("s16")
            assertFalse(unavailable.acceptShortcut())
            assertEquals(original, player.get("af"))
        }
    }

    @Test fun playbackShortcutCanBeRepeatedWithoutRestartingOrChangingPlayerSettings() {
        withPlayer { player ->
            player.option("ao", "null")
            player.option("demuxer", "rawaudio")
            player.option("pause", "yes")
            player.option("volume", "42")
            player.option("speed", "1.25")
            player.option("sid", "no")
            player.initialize(renderVideo = false)
            val filter = MpvLoudness(player)
            val ready = CompletableFuture<Unit>()
            val messages = LinkedBlockingQueue<List<String>>()
            player.listen {
                when (it) {
                    Mpv.Event.PlaybackRestart -> ready.complete(Unit)
                    is Mpv.Event.ClientMessage -> messages.add(it.args)
                    else -> Unit
                }
            }
            assertTrue(player.command("loadfile", "memory://" + "0".repeat(32_768)))
            ready.get(5, TimeUnit.SECONDS)
            val before = listOf("time-pos", "pause", "volume", "speed", "aid", "sid").associateWith(player::get)
            for (on in listOf(true, false, true, false)) {
                assertTrue(player.command("keypress", "Ctrl+l"))
                assertEquals(listOf("kleer", "loudness"), messages.poll(5, TimeUnit.SECONDS))
                assertTrue(filter.acceptShortcut())
                filter.setEnabled(on, announce = true)
                assertEquals(on, player.get("af").orEmpty().contains("@kleer-loudness:"))
                assertEquals(before, before.keys.associateWith(player::get))
            }
        }
    }

    private fun withPlayer(block: (Mpv) -> Unit) {
        val player = Mpv.create()
        try {
            player.option("config", "no")
            player.option("load-scripts", "no")
            player.option("vo", "null")
            player.option("idle", "yes")
            block(player)
        } finally { player.destroy() }
    }

    private fun render(layout: String, channels: Int, enabled: Boolean): DoubleArray {
        val dir = createTempDirectory().toFile()
        try {
            val input = File(dir, "source.pcm")
            val output = File(dir, "output.pcm")
            val pcm = ByteBuffer.allocate(FRAMES * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
            // Centre-only dialogue, then a sustained bass effect across the fronts, then dialogue again.
            repeat(FRAMES) { frame ->
                val hit = frame == 0 || frame == FRAMES - 1
                val action = frame in 36_000 until 60_000
                val wave = when {
                    hit -> 0.99
                    action -> 0.9 * sin(2 * PI * 60 * frame / RATE)
                    else -> 0.04 * sin(2 * PI * 250 * frame / RATE)
                }
                repeat(channels) { channel ->
                    val audible = channels <= 2 || if (action) channel < 2 else channel == 2
                    pcm.putShort(if (audible) (wave * 32767).roundToInt().toShort() else 0)
                }
            }
            input.writeBytes(pcm.array())
            withPlayer { player ->
                player.option("demuxer", "rawaudio")
                player.option("demuxer-rawaudio-format", "s16")
                player.option("demuxer-rawaudio-rate", RATE.toString())
                player.option("demuxer-rawaudio-channels", layout)
                player.option("audio-channels", "auto")
                player.option("audio-format", "s16")
                player.option("ao", "pcm")
                player.option("ao-pcm-file", output.absolutePath)
                player.option("ao-pcm-waveheader", "no")
                player.option("gapless-audio", "no")
                player.initialize(renderVideo = false)
                val end = CompletableFuture<Int>()
                player.listen { if (it is Mpv.Event.EndFile) end.complete(it.reason) }
                MpvLoudness(player).setEnabled(enabled)
                assertTrue(player.command("loadfile", input.absolutePath))
                assertEquals(LibMpv.END_EOF, end.get(10, TimeUnit.SECONDS))
            }
            val result = ByteBuffer.wrap(output.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            return DoubleArray(result.remaining() / 2) { result.short / 32768.0 }
        } finally { dir.deleteRecursively() }
    }

    private fun db(samples: DoubleArray, channels: Int, start: Int): Double {
        val energy = (start until start + 12_000).sumOf { i -> samples[i * channels].let { it * it } }
        return 10 * log10(energy / 12_000)
    }

    private companion object {
        const val RATE = 48_000
        const val FRAMES = 2 * RATE
    }
}
