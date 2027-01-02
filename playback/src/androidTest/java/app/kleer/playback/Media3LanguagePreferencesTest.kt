package app.kleer.playback

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.kleer.core.SelectedStream
import app.kleer.core.StreamDescriptor
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real Media3 selection with local media; these tests do not establish caption rendering parity. */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class Media3LanguagePreferencesTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)

    @Test fun skipBackKeepsTheSameTrackAndRendersTheLineAtTheAdjustedPosition() = runBlocking {
        val fixture = Fixture("rewind-subtitles.mkv")
        try {
            val options = PlaybackOptions(preferredSubtitleLanguage = "en")
            fixture.start(options)
            fixture.await { fixture.engine.progressReady && fixture.lastTracks?.subtitles?.size == 2 }
            val engine = fixture.engine
            main {
                engine.selectSubtitle(fixture.lastTracks!!.subtitles.last().id)
                engine.seekTo(27_700)
            }
            fixture.expectLine("B27")
            main { engine.setSubtitleDelay(1_000) }
            fixture.expectLine("B26")
            main {
                engine.applyOptions(options.copy(subtitlesEnabled = false))
                engine.selectSubtitle(null)
            }
            fixture.await { fixture.raw.currentCues.cues.isEmpty() && !fixture.raw.currentTracks.isTypeSelected(C.TRACK_TYPE_TEXT) }
            main {
                engine.seekTo(22_700)
                assertTrue(engine.showSubtitlesForAMoment { fail("Embedded subtitle unavailable") })
            }
            fixture.expectLine("B21")
            // Moving timing in either direction must refresh the paused frame, without a video seek.
            main { engine.setSubtitleDelay(-1_000) }
            fixture.expectLine("B23")
            main { engine.setSubtitleDelay(0) }
            fixture.expectLine("B22")
            main {
                assertEquals(22_700L, engine.positionMs)
                engine.seekTo(14_700)
            }
            fixture.expectLine("B14")
            main { engine.endSubtitlesForAMoment() }
            fixture.await { fixture.raw.currentCues.cues.isEmpty() }
        } finally { fixture.close() }
    }

    @Test fun rewindCanRecoverALineFromBeforeTheSeekClusterEvenWhenTextWasOff() = runBlocking {
        val fixture = Fixture("rewind-subtitles.mkv")
        try {
            fixture.start(PlaybackOptions(preferredSubtitleLanguage = "en", subtitlesEnabled = false))
            fixture.await { fixture.engine.progressReady && fixture.lastTracks?.subtitles?.size == 2 }
            val engine = fixture.engine
            // Buffer the passage once with subtitles off, then skip back across a cluster boundary.
            main { engine.seekTo(14_700) }
            fixture.await { fixture.raw.playbackState == Player.STATE_READY && fixture.raw.bufferedPosition >= 28_000 }
            main { engine.seekTo(27_700) }
            fixture.await { fixture.raw.playbackState == Player.STATE_READY }
            main {
                assertTrue(fixture.raw.currentCues.cues.isEmpty())
                engine.setSubtitleDelay(1_000)
                engine.seekTo(20_700)
                assertTrue(engine.showSubtitlesForAMoment { fail("Embedded subtitle unavailable") })
            }
            fixture.expectLine("A19")
            main { engine.setSubtitleDelay(0) }
            fixture.expectLine("A20")
            main { engine.seekTo(16_050) }
            // This one already arrives in the stream. Do not replay a second copy from history.
            fixture.expectLine("A15")
        } finally { fixture.close() }
    }

    @Test fun offFollowsThePlayingAudioAcrossOverridesAndAutomaticSelection() = runBlocking {
        val fixture = Fixture("audio-languages.mkv")
        try {
            val off = PlaybackOptions(preferredAudioLanguage = "de", subtitlesEnabled = false)
            fixture.start(off)
            fixture.await { fixture.playingAudio("de") && fixture.lastTracks?.subtitles?.size == 2 }
            main {
                fixture.assertOnlyForcedGermanSelected()
                fixture.engine.selectAudio(fixture.audioId("en"))
            }
            fixture.await { fixture.playingAudio("en") }
            main {
                assertFalse("German forced or default subtitles under English audio",
                    fixture.lastTracks!!.subtitles.any { it.selected })
                assertEquals(listOf("de"), fixture.raw.trackSelectionParameters.preferredAudioLanguages)
                fixture.engine.selectAudioAutomatically()
            }
            fixture.await { fixture.playingAudio("de") }
            main {
                fixture.assertOnlyForcedGermanSelected()
                fixture.engine.applyOptions(off.copy(preferredAudioLanguage = "en"))
            }
            fixture.await { fixture.playingAudio("en") }
            main { assertFalse(fixture.lastTracks!!.subtitles.any { it.selected }) }
            // The UI's "Use system audio language" clears both the preference and the override.
            val system = preferredAudioLanguages(null, androidx.media3.common.util.Util.getSystemLanguageCodes().toList())
            val first = system.firstOrNull { code -> listOf("de", "en", "fr").any { samePlaybackLanguage(code, it) } }
            val expected = if (samePlaybackLanguage(first, "en")) "en" else "de" // default or commentary fallback
            main {
                fixture.engine.applyOptions(off.copy(preferredAudioLanguage = null))
                fixture.engine.selectAudioAutomatically()
            }
            fixture.await { fixture.playingAudio(expected) }
            main {
                assertEquals(system, fixture.raw.trackSelectionParameters.preferredAudioLanguages)
                if (expected == "de") fixture.assertOnlyForcedGermanSelected()
                else assertFalse(fixture.lastTracks!!.subtitles.any { it.selected })
            }
        } finally { fixture.close() }
    }

    @Test fun offFollowsTheMainAudioWhenThePreferredLanguageOnlyHasCommentary() = runBlocking {
        val fixture = Fixture("audio-languages.mkv")
        try {
            fixture.start(PlaybackOptions(preferredAudioLanguage = "fr", subtitlesEnabled = false))
            fixture.await { fixture.playingAudio("de") && fixture.lastTracks?.subtitles?.size == 2 }
            main { fixture.assertOnlyForcedGermanSelected() }
        } finally { fixture.close() }
    }

    @Test fun preferredLanguagesApplyBeforeRegistrationAndSelectInitiallyAvailableSubtitle() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(PlaybackOptions(preferredAudioLanguage = "fr", preferredSubtitleLanguage = "en"), initialSubtitle = true) { raw ->
                assertEquals(Player.STATE_IDLE, raw.playbackState)
                assertEquals(listOf("fr"), raw.trackSelectionParameters.preferredAudioLanguages)
                assertEquals(listOf("en"), raw.trackSelectionParameters.preferredTextLanguages)
            }
            fixture.await { fixture.selectedSubtitle()?.pendingSelection == false }
            main {
                assertEquals(listOf("external:fixture"), fixture.lastTracks!!.subtitles.map { it.id })
                assertEquals("en", fixture.lastTracks!!.subtitles.single { it.id == "external:fixture" }.language)
                // With no embedded English track, the remembered language selects the source subtitle,
                // which Kleer renders itself: Media3's own text output stays off to avoid double captions.
                assertTrue(C.TRACK_TYPE_TEXT in fixture.raw.trackSelectionParameters.disabledTrackTypes)
                assertFalse(fixture.raw.playWhenReady)
                assertEquals(30_000L, fixture.raw.currentPosition)
            }
        } finally { fixture.close() }
    }

    @Test fun speedFitAndAppearancePreserveManualOverridesAndLanguageChangesClearOnlyTheirType() {
        val fixture = Fixture()
        try {
            var options = PlaybackOptions(preferredAudioLanguage = "en", preferredSubtitleLanguage = "en")
            fixture.start(options)
            main {
                val audio = TrackGroup("manual-audio", Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).setLanguage("de").build())
                val text = TrackGroup("manual-text", Format.Builder().setSampleMimeType(MimeTypes.TEXT_VTT).setLanguage("de").build())
                fixture.raw.trackSelectionParameters = fixture.raw.trackSelectionParameters.buildUpon()
                    .addOverride(TrackSelectionOverride(audio, 0)).addOverride(TrackSelectionOverride(text, 0)).build()
                val manual = fixture.raw.trackSelectionParameters
                options = options.copy(speed = 1.5f, videoFit = VideoFit.CROP, subtitleSize = SubtitleSize.LARGE, subtitleStyle = SubtitleStyle.HIGH_CONTRAST)
                fixture.engine.applyOptions(options)
                assertEquals(manual, fixture.raw.trackSelectionParameters)

                options = options.copy(preferredAudioLanguage = "fr")
                fixture.engine.applyOptions(options)
                assertFalse(fixture.raw.trackSelectionParameters.overrides.containsKey(audio))
                assertTrue(fixture.raw.trackSelectionParameters.overrides.containsKey(text))
                assertEquals(listOf("fr"), fixture.raw.trackSelectionParameters.preferredAudioLanguages)

                fixture.raw.trackSelectionParameters = fixture.raw.trackSelectionParameters.buildUpon()
                    .addOverride(TrackSelectionOverride(audio, 0)).build()
                options = options.copy(preferredSubtitleLanguage = "fr", subtitlesEnabled = false)
                fixture.engine.applyOptions(options)
                assertTrue(fixture.raw.trackSelectionParameters.overrides.containsKey(audio))
                assertFalse(fixture.raw.trackSelectionParameters.overrides.containsKey(text))
                // Off keeps only forced-narrative tracks eligible (no languages, default flag ignored).
                assertFalse(C.TRACK_TYPE_TEXT in fixture.raw.trackSelectionParameters.disabledTrackTypes)
                assertTrue(fixture.raw.trackSelectionParameters.preferredTextLanguages.isEmpty())
                assertEquals(C.SELECTION_FLAG_DEFAULT, fixture.raw.trackSelectionParameters.ignoredTextSelectionFlags)

                fixture.engine.applyOptions(options.copy(preferredAudioLanguage = null, preferredSubtitleLanguage = null, subtitlesEnabled = true))
                // No chosen audio language asks for the device's own, ahead of the track a file marks as its default.
                val device = preferredAudioLanguages(null, androidx.media3.common.util.Util.getSystemLanguageCodes().toList())
                assertTrue(device.isNotEmpty())
                assertEquals(device, fixture.raw.trackSelectionParameters.preferredAudioLanguages)
                assertTrue(fixture.raw.trackSelectionParameters.preferredTextLanguages.isEmpty())
                assertFalse(C.TRACK_TYPE_TEXT in fixture.raw.trackSelectionParameters.disabledTrackTypes)
                assertEquals(0, fixture.raw.trackSelectionParameters.ignoredTextSelectionFlags)

                // Unknown-language manual tracks leave the remembered preference null. Automatic
                // must still clear the explicit choice even though no preference field changes.
                fixture.raw.trackSelectionParameters = fixture.raw.trackSelectionParameters.buildUpon()
                    .addOverride(TrackSelectionOverride(audio, 0)).addOverride(TrackSelectionOverride(text, 0)).build()
                fixture.engine.selectAudioAutomatically()
                assertFalse(fixture.raw.trackSelectionParameters.overrides.containsKey(audio))
                assertTrue(fixture.raw.trackSelectionParameters.overrides.containsKey(text))
                fixture.engine.selectSubtitleAutomatically()
                assertTrue(fixture.raw.trackSelectionParameters.overrides.isEmpty())
            }
        } finally { fixture.close() }
    }

    @Test fun lateMatchingSubtitleIsExposedWithoutReloadingOrOverridingOff() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(PlaybackOptions(preferredSubtitleLanguage = "en", subtitlesEnabled = false))
            fixture.await { fixture.engine.progressReady }
            main {
                val item = fixture.raw.currentMediaItem
                val parameters = fixture.raw.trackSelectionParameters
                fixture.engine.addSubtitles(listOf(fixture.subtitle))
                assertSame(item, fixture.raw.currentMediaItem)
                assertEquals(parameters, fixture.raw.trackSelectionParameters)
                assertEquals(C.SELECTION_FLAG_DEFAULT, parameters.ignoredTextSelectionFlags)
                assertEquals(30_000L, fixture.raw.currentPosition)
                assertFalse(fixture.raw.playWhenReady)
                assertTrue(fixture.engine.progressReady)
                assertFalse(fixture.lastTracks!!.subtitles.single { it.id == "external:fixture" }.selected)
            }
        } finally { fixture.close() }
    }

    @Test fun explicitLateSelectionSurvivesImmediateSpeedAndAppearanceChange() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(PlaybackOptions(preferredSubtitleLanguage = "fr"))
            fixture.await { fixture.engine.progressReady }
            main {
                fixture.engine.addSubtitles(listOf(fixture.subtitle))
                fixture.engine.selectSubtitle("external:fixture")
                fixture.engine.applyOptions(PlaybackOptions(preferredSubtitleLanguage = "fr", speed = 1.25f,
                    subtitleSize = SubtitleSize.LARGE, subtitleStyle = SubtitleStyle.OUTLINED))
            }
            fixture.await { fixture.engine.progressReady && fixture.selectedSubtitle()?.pendingSelection == false }
            main {
                assertEquals(listOf("external:fixture"), fixture.lastTracks!!.subtitles.map { it.id })
                // Kleer renders the choice itself: no media reload, and Media3 text stays disabled.
                assertTrue(C.TRACK_TYPE_TEXT in fixture.raw.trackSelectionParameters.disabledTrackTypes)
                assertEquals(30_000L, fixture.raw.currentPosition)
                assertEquals(1.25f, fixture.raw.playbackParameters.speed, 0f)
                assertFalse(fixture.raw.playWhenReady)
            }
        } finally { fixture.close() }
    }

    @Test fun failedExternalSubtitleWarnsWithoutStoppingPlayback() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(PlaybackOptions())
            fixture.await { fixture.engine.progressReady }
            main {
                fixture.engine.addSubtitles(listOf(ExternalSubtitle("missing", "en", fixture.missingSubtitleUrl)))
                fixture.engine.selectSubtitle("external:missing")
            }
            fixture.await { fixture.lastWarnings.any { it.kind == PlaybackWarningKind.SUBTITLE_UNAVAILABLE } }
            main {
                assertTrue(fixture.engine.progressReady)
                assertEquals(30_000L, fixture.raw.currentPosition)
                assertNull(fixture.raw.playerError)
            }
        } finally { fixture.close() }
    }

    @Test fun turningSubtitlesOffInSettingsCancelsAPendingDownloadBeforeSeeking() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(PlaybackOptions())
            fixture.await { fixture.engine.progressReady }
            main {
                fixture.engine.addSubtitles(listOf(fixture.subtitle))
                fixture.engine.selectSubtitle("external:fixture")
                assertTrue(fixture.lastTracks!!.subtitles.single().pendingSelection)
                fixture.engine.applyOptions(PlaybackOptions(subtitlesEnabled = false))
                fixture.engine.seekTo(40_000)
                assertNull(fixture.selectedSubtitle())
                assertFalse(fixture.lastTracks!!.subtitles.single().pendingSelection)
            }
        } finally { fixture.close() }
    }

    @Test fun unavailableSkipBackSubtitleEndsTheTemporaryStatus() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(PlaybackOptions(preferredSubtitleLanguage = "en", subtitlesEnabled = false))
            fixture.await { fixture.engine.progressReady }
            var ended = false
            main {
                fixture.engine.addSubtitles(listOf(ExternalSubtitle("fixture", "en", fixture.missingSubtitleUrl)))
                assertTrue(fixture.engine.showSubtitlesForAMoment { ended = true })
            }
            fixture.await { fixture.selectedSubtitle() == null }
            main { assertTrue(ended) }
        } finally { fixture.close() }
    }

    @Test fun automaticSubtitlesCancelPendingExplicitLateChoice() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start(PlaybackOptions(preferredSubtitleLanguage = "fr"))
            fixture.await { fixture.engine.progressReady }
            main {
                fixture.engine.addSubtitles(listOf(fixture.subtitle))
                fixture.engine.selectSubtitle("external:fixture")
                fixture.engine.selectSubtitleAutomatically()
            }
            fixture.await { fixture.engine.progressReady }
            main {
                assertNull(fixture.selectedSubtitle())
                assertTrue(fixture.raw.trackSelectionParameters.overrides.isEmpty())
                assertFalse(fixture.raw.playWhenReady)
            }
        } finally { fixture.close() }
    }

    @Test fun captionPresetsRenderAtDifferentSizesSurviveViewReplacementAndRestoreSystem() = main {
        val engine = Media3Engine(instrumentation.targetContext)
        val images = mutableListOf<Bitmap>()
        try {
            fun render(view: PlayerView): Bitmap {
                val subtitles = checkNotNull(view.subtitleView)
                subtitles.setCues(listOf(Cue.Builder().setText("Subtitle sample").build()))
                subtitles.measure(View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY))
                subtitles.layout(0, 0, 640, 360)
                return Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888).also { bitmap ->
                    images += bitmap
                    subtitles.draw(Canvas(bitmap).apply { drawColor(Color.rgb(48, 64, 80)) })
                }
            }
            fun textHeight(bitmap: Bitmap): Int {
                val background = Color.rgb(48, 64, 80)
                var top = bitmap.height
                var bottom = -1
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                pixels.forEachIndexed { index, color ->
                    if (color != background) { val y = index / bitmap.width; top = minOf(top, y); bottom = maxOf(bottom, y) }
                }
                return (bottom - top + 1).coerceAtLeast(0)
            }
            val first = PlayerView(instrumentation.targetContext)
            engine.attachVideo(first)
            val system = render(first)
            engine.applyOptions(PlaybackOptions(subtitleSize = SubtitleSize.SMALL, subtitleStyle = SubtitleStyle.OUTLINED))
            val small = render(first)
            engine.applyOptions(PlaybackOptions(subtitleSize = SubtitleSize.LARGE, subtitleStyle = SubtitleStyle.OUTLINED))
            val large = render(first)
            assertTrue(textHeight(small) > 0)
            assertTrue(textHeight(large) > textHeight(small))
            engine.applyOptions(PlaybackOptions(subtitleSize = SubtitleSize.LARGE, subtitleStyle = SubtitleStyle.HIGH_CONTRAST))
            val contrast = render(first)
            assertFalse(large.sameAs(contrast))
            val replacement = PlayerView(instrumentation.targetContext)
            engine.attachVideo(replacement)
            assertTrue(contrast.sameAs(render(replacement)))
            engine.applyOptions(PlaybackOptions())
            assertTrue(system.sameAs(render(replacement)))
        } finally {
            engine.release()
            images.forEach(Bitmap::recycle)
        }
    }

    private inner class Fixture(asset: String = "torrent-fixtures/test-pattern.mp4") {
        private val server = MockWebServer()
        private val mediaUrl: String
        val subtitle: ExternalSubtitle
        lateinit var engine: Media3Engine
        lateinit var raw: ExoPlayer
        var lastTracks: EngineEvent.Tracks? = null
        var lastWarnings: List<PlaybackWarning> = emptyList()
        val missingSubtitleUrl: String
        private var initialized = false

        init {
            val bytes = instrumentation.context.assets.open(asset).use { it.readBytes() }
            val mime = if (asset.endsWith(".mkv")) "video/x-matroska" else "video/mp4"
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path == "/fixture.vtt") return MockResponse().setHeader("Content-Type", "text/vtt")
                        .setBody("WEBVTT\n\n00:00:00.000 --> 00:02:05.000\nFixture\n")
                    if (request.path == "/missing-subtitle") return MockResponse().setResponseCode(404)
                    val range = request.getHeader("Range")?.let { Regex("bytes=(\\d+)-(\\d*)").matchEntire(it) }
                    val start = range?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    val end = range?.groupValues?.get(2)?.toIntOrNull()?.coerceAtMost(bytes.lastIndex) ?: bytes.lastIndex
                    if (start !in bytes.indices || end < start) return MockResponse().setResponseCode(416)
                    return MockResponse().setResponseCode(if (range == null) 200 else 206)
                        .setHeader("Content-Type", mime).setHeader("Accept-Ranges", "bytes")
                        .apply { if (range != null) setHeader("Content-Range", "bytes $start-$end/${bytes.size}") }
                        .setBody(Buffer().write(bytes, start, end - start + 1))
                }
            }
            server.start()
            mediaUrl = server.url("/${asset.substringAfterLast('/')}").toString()
            subtitle = ExternalSubtitle("fixture", "en", server.url("/fixture.vtt").toString())
            missingSubtitleUrl = server.url("/missing-subtitle").toString()
        }

        fun start(options: PlaybackOptions, initialSubtitle: Boolean = false, registered: (ExoPlayer) -> Unit = {}) = main {
            engine = Media3Engine(instrumentation.targetContext) { player ->
                if (player != null) { raw = player; registered(player) }
            }
            initialized = true
            val selected = SelectedStream("movie", "fixture", StreamDescriptor("fixture", buildJsonObject { put("url", mediaUrl) }), 30_000)
            engine.prepare(PlaybackRequest(selected, if (initialSubtitle) listOf(subtitle) else emptyList(),
                playWhenReady = false, options = options)) { event ->
                if (event is EngineEvent.Tracks) lastTracks = event
                if (event is EngineEvent.Warnings) lastWarnings = event.warnings
            }
        }

        fun selectedSubtitle() = lastTracks?.subtitles?.firstOrNull { it.id == "external:fixture" && it.selected }
        suspend fun expectLine(text: String) = await { raw.currentCues.cues.singleOrNull()?.text?.toString() == text }
        fun playingAudio(language: String) = lastTracks?.audio?.singleOrNull { it.selected }?.language == language
        fun audioId(language: String) = lastTracks!!.audio.single { it.language == language }.id
        fun assertOnlyForcedGermanSelected() {
            val selected = raw.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { group ->
                (0 until group.length).filter(group::isTrackSelected).map(group::getTrackFormat)
            }
            assertEquals(1, selected.size)
            assertEquals("de", normalizePlaybackLanguage(selected.single().language))
            assertTrue(selected.single().selectionFlags and C.SELECTION_FLAG_FORCED != 0)
        }
        suspend fun await(condition: () -> Boolean) {
            try {
                withTimeout(15_000) {
                    var ready = false
                    while (!ready) { main { ready = condition() }; if (!ready) delay(25) }
                }
            } catch (timeout: TimeoutCancellationException) {
                var diagnostic = "Player not initialized"
                main {
                    if (::raw.isInitialized) {
                        // Fixture IDs only; never expose a source URL or an exception message.
                        fun id(value: String?): String = when {
                            value == null -> "null"
                            Regex("(?:[0-9]+:)*(?:[0-9]+|fixture|external:fixture|kleer-subtitle-[0-9a-f-]{36}:[0-9]+:[0-9]+)").matches(value) -> value.take(100)
                            else -> "<other:${value.length}>"
                        }
                        diagnostic = buildString {
                            append("state=${raw.playbackState}, errorCode=${raw.playerError?.errorCode}, ready=${engine.progressReady}")
                            append(", tracks=")
                            raw.currentTracks.groups.take(12).forEachIndexed { groupIndex, group ->
                                append("[group=$groupIndex,id=${id(group.mediaTrackGroup.id)},type=${group.type}:")
                                for (index in 0 until minOf(group.length, 12)) {
                                    append("{id=${id(group.getTrackFormat(index).id)},selected=${group.isTrackSelected(index)},supported=${group.isTrackSupported(index)}}")
                                }
                                append(']')
                            }
                            append(", exported=")
                            lastTracks?.subtitles?.take(24)?.forEach { append("{id=${id(it.id)},selected=${it.selected}}") }
                        }.take(4_096)
                    }
                }
                throw AssertionError("Timed out waiting for Media3 fixture: $diagnostic", timeout)
            }
        }
        fun close() {
            try { if (initialized) main { engine.release() } } finally { server.shutdown() }
        }
    }
}
