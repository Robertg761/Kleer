package app.kleer.playback

import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.session.MediaController as PlatformController
import android.view.View
import android.view.ViewGroup
import androidx.media3.common.BasePlayer
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.kleer.core.*
import app.kleer.playback.torrent.*
import java.io.File
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real Media3 1.5.1 objects and local test media; surface-free checks do not establish rendering parity. */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class Media3PlaybackControlsTest {
    @get:Rule val foreground = ActivityScenarioRule(PlaybackTestActivity::class.java)

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)
    private fun selection(url: String, resume: Long = 0) = SelectedStream("movie", "fixture",
        StreamDescriptor("fixture", buildJsonObject { put("url", url) }), resume)

    @Test fun initialSpeedPrecedesPrepareAndViewReplacementRetainsFitAndPauseIntent() {
        val server = MockWebServer().apply { start(); enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)) }
        val sourceUrl = server.url("/pending.mp4").toString()
        lateinit var engine: Media3Engine
        var initialized = false
        try {
            main {
                val first = PlayerView(instrumentation.targetContext)
                var raw: ExoPlayer? = null
                engine = Media3Engine(instrumentation.targetContext) { created ->
                    raw = created
                    if (created != null) {
                        assertEquals(Player.STATE_IDLE, created.playbackState)
                        assertEquals(1.1f, created.playbackParameters.speed, 0f)
                        assertNotNull("Session wrapper exists before registration", engine.sessionPlayer)
                    }
                }
                initialized = true
                engine.bindSessionControls({}, {})
                engine.updateSeekStep(20_000)
                engine.attachVideo(first)
                engine.prepare(PlaybackRequest(selection(sourceUrl, 90_000), emptyList(),
                    playWhenReady = false, options = PlaybackOptions(1.1f, VideoFit.CROP))) {}
                assertNotNull(first.player)
                assertEquals(AspectRatioFrameLayout.RESIZE_MODE_ZOOM, first.resizeMode)
                assertFalse(raw!!.playWhenReady)
                assertFalse(engine.progressReady)
                assertEquals(90_000L, engine.positionMs)
                val second = PlayerView(instrumentation.targetContext)
                engine.attachVideo(second)
                assertNull(first.player)
                assertSame(raw, second.player)
                assertEquals(AspectRatioFrameLayout.RESIZE_MODE_ZOOM, second.resizeMode)
                engine.applyOptions(PlaybackOptions(1.5f, VideoFit.STRETCH))
                assertEquals(AspectRatioFrameLayout.RESIZE_MODE_FILL, second.resizeMode)
                assertEquals(1.5f, raw!!.playbackParameters.speed, 0f)
                assertFalse(raw!!.playWhenReady)
                engine.detachVideo(first) // A stale view detach cannot disconnect the replacement.
                assertSame(raw, second.player)
                engine.release()
                assertNull(second.player)
            }
        } finally {
            if (initialized) main { engine.release() }
            server.shutdown()
        }
    }

    @Test fun modernAndLegacyRelativeCommandsFollowLiveStepAndReportOneActualSeekEach() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start()
            val raw = fixture.raw
            val wrapper = fixture.wrapper
            val session = fixture.session
            // The initial paused position can already have been reported to the core as a seek.
            val initialSeeks = fixture.reports().count { it.seek }
            val backEvents = AtomicInteger()
            val forwardEvents = AtomicInteger()
            val aggregatedEvents = AtomicInteger()
            fixture.main {
                fixture.remote.addListener(object : Player.Listener {
                    override fun onSeekBackIncrementChanged(seekBackIncrementMs: Long) { backEvents.incrementAndGet() }
                    override fun onSeekForwardIncrementChanged(seekForwardIncrementMs: Long) { forwardEvents.incrementAndGet() }
                    override fun onEvents(player: Player, events: Player.Events) {
                        if (events.contains(Player.EVENT_SEEK_BACK_INCREMENT_CHANGED) || events.contains(Player.EVENT_SEEK_FORWARD_INCREMENT_CHANGED)) aggregatedEvents.incrementAndGet()
                    }
                })
                assertEquals(10_000L, fixture.remote.seekBackIncrement)
                assertEquals(10_000L, fixture.remote.seekForwardIncrement)
            }
            fixture.commandAt(40_000) { fixture.remote.seekForward() }
            fixture.main { fixture.owner.updatePreferences(fixture.owner.state.value.preferences.copy(seekStepMs = 20_000)) }
            fixture.await { fixture.remote.seekBackIncrement == 20_000L && fixture.remote.seekForwardIncrement == 20_000L }
            fixture.await { backEvents.get() >= 1 && forwardEvents.get() >= 1 && aggregatedEvents.get() >= 1 }
            fixture.commandAt(60_000) { fixture.remote.seekForward() }
            fixture.main { fixture.owner.updatePreferences(fixture.owner.state.value.preferences.copy(seekStepMs = 5_000)) }
            fixture.await { fixture.remote.seekBackIncrement == 5_000L && fixture.remote.seekForwardIncrement == 5_000L }
            fixture.await { backEvents.get() >= 2 && forwardEvents.get() >= 2 && aggregatedEvents.get() >= 2 }
            fixture.commandAt(55_000) { fixture.remote.seekBack() }
            fixture.commandAt(20_000) { fixture.remote.seekTo(20_000) }
            val legacy = fixture.mainValue { PlatformController(instrumentation.targetContext, fixture.session.platformToken) }
            fixture.commandAt(25_000) { legacy.transportControls.fastForward() }
            fixture.commandAt(20_000) { legacy.transportControls.rewind() }
            fixture.commandAt(45_000) { legacy.transportControls.seekTo(45_000) }
            fixture.main {
                assertSame(raw, fixture.raw)
                assertSame(wrapper, fixture.engine.sessionPlayer)
                assertSame(session, fixture.session)
                assertFalse(raw.playWhenReady)
                assertEquals(1, fixture.created.get())
                assertEquals(initialSeeks + 7, fixture.reports().count { it.seek })
                assertFalse(fixture.reports().any { it.ended })
            }
        } finally { fixture.close() }
    }

    @Test fun optionsChosenBeforeTorrentMetadataReachEventualRealPlayerWithoutUnpausing() = runBlocking {
        val bytes = instrumentation.context.assets.open("torrent-fixtures/test-pattern.mp4").use { it.readBytes() }
        val root = File(instrumentation.targetContext.cacheDir, "options-metadata-${System.nanoTime()}").apply { mkdirs() }
        val storage = TorrentStorage(root) { Long.MAX_VALUE }
        val backend = ControlledPieces(bytes)
        val hash = "0123456789012345678901234567890123456789"
        val torrent = TorrentSession(TorrentSource.magnet("magnet:?xt=urn:btih:$hash", 0), storage, backend)
        lateinit var engine: Media3Engine
        var initialized = false
        var raw: ExoPlayer? = null
        var opened = 0
        try {
            torrent.start()
            main {
                engine = Media3Engine(instrumentation.targetContext, { next ->
                    raw = next
                    if (next != null) {
                        assertEquals(Player.STATE_IDLE, next.playbackState)
                        assertEquals(1.5f, next.playbackParameters.speed, 0f)
                    }
                }, { _, _ -> opened++; torrent })
                initialized = true
                engine.bindSessionControls({}, {})
                engine.updateSeekStep(20_000)
                val view = PlayerView(instrumentation.targetContext)
                engine.attachVideo(view)
                val selected = SelectedStream("movie", "metadata", StreamDescriptor("fixture", buildJsonObject {
                    put("infoHash", hash); put("fileIdx", 0)
                }), 90_000)
                engine.prepare(PlaybackRequest(selected, emptyList(), playWhenReady = false, options = PlaybackOptions(1.1f))) {}
                assertNull(raw)
                assertFalse(engine.progressReady)
                engine.applyOptions(PlaybackOptions(1.5f, VideoFit.CROP))
                engine.updateSeekStep(5_000)
                assertEquals(90_000L, engine.positionMs)
                assertEquals(AspectRatioFrameLayout.RESIZE_MODE_ZOOM, view.resizeMode)
                assertNull(raw)
            }
            backend.metadata(hash)
            withTimeout(15_000) {
                var ready = false
                while (!ready) { main { ready = engine.progressReady }; if (!ready) delay(25) }
            }
            main {
                assertEquals(1, opened)
                assertFalse(raw!!.playWhenReady)
                assertEquals(90_000L, raw!!.currentPosition)
                assertEquals(1.5f, raw!!.playbackParameters.speed, 0f)
                assertEquals(5_000L, engine.sessionPlayer!!.seekForwardIncrement)
                assertTrue(backend.pauses > 0)
            }
        } finally {
            if (initialized) main { engine.release() }
            torrent.close()
            assertTrue(root.deleteRecursively())
        }
    }

    @Test fun externalCustomSpeedAndPitchFeedbackSurviveSpeedOnlyAndFitUpdates() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start()
            val before = fixture.mainValue { fixture.reports().size }
            fixture.main { fixture.remote.playbackParameters = PlaybackParameters(1.1f, 1.2f) }
            fixture.await { fixture.owner.state.value.preferences.options.speed == 1.1f && fixture.owner.state.value.effectiveSpeed == 1.1f }
            fixture.main {
                assertEquals(1.2f, fixture.raw.playbackParameters.pitch, 0f)
                fixture.owner.updatePreferences(fixture.owner.state.value.preferences.copy(options = PlaybackOptions(1.5f, VideoFit.CROP)))
                assertEquals(1.2f, fixture.raw.playbackParameters.pitch, 0f)
            }
            fixture.await { fixture.owner.state.value.effectiveSpeed == 1.5f }
            fixture.main { fixture.remote.setPlaybackSpeed(1.1f) }
            fixture.await { fixture.owner.state.value.preferences.options.speed == 1.1f }
            fixture.main {
                fixture.owner.updatePreferences(fixture.owner.state.value.preferences.copy(options = fixture.owner.state.value.preferences.options.copy(videoFit = VideoFit.STRETCH)))
                assertEquals(1.1f, fixture.raw.playbackParameters.speed, 0f)
                assertEquals(1.2f, fixture.raw.playbackParameters.pitch, 0f)
                assertFalse(fixture.raw.playWhenReady)
                assertEquals(before, fixture.reports().size)
            }
        } finally { fixture.close() }
    }

    @Test fun sessionBoundaryRejectsNonfiniteSpeedBeforeItReachesRawPlayer() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start()
            fixture.main {
                val before = fixture.raw.playbackParameters
                for (invalid in listOf(Float.POSITIVE_INFINITY, Float.NaN, 0f, -1f)) {
                    try { fixture.wrapper.setPlaybackSpeed(invalid) } catch (_: IllegalArgumentException) { /* Explicit rejection is permitted. */ }
                    assertEquals(before, fixture.raw.playbackParameters)
                    assertEquals(1f, fixture.owner.state.value.preferences.options.speed, 0f)
                }
            }
        } finally { fixture.close() }
    }

    @Test fun offClearsRenderedSubtitlesAndRemoteSeeksRespectTheSkipBackChoice() = runBlocking {
        val fixture = Fixture()
        val blank = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
        val frame = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
        try {
            fixture.start()
            val owner = fixture.owner
            val overlay = fixture.mainValue {
                val view = PlayerView(instrumentation.targetContext)
                owner.attachVideo(view)
                val embedded = checkNotNull(view.subtitleView)
                val parent = embedded.parent as ViewGroup
                (0 until parent.childCount).map { parent.getChildAt(it) }.filterIsInstance<SubtitleView>().single { it !== embedded }
            }
            fun visible(): Boolean {
                overlay.measure(View.MeasureSpec.makeMeasureSpec(frame.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(frame.height, View.MeasureSpec.EXACTLY))
                overlay.layout(0, 0, frame.width, frame.height)
                frame.eraseColor(0)
                overlay.draw(Canvas(frame))
                return !frame.sameAs(blank)
            }
            fixture.main {
                // Both files are English. Only the chosen one has a gap at the uncorrected rewind position.
                fixture.engine.addSubtitles(listOf(ExternalSubtitle("other", "en", fixture.subtitleUrl),
                    ExternalSubtitle("late", "en", fixture.rewindSubtitleUrl)))
                owner.selectSubtitle("external:late")
            }
            fixture.await { !owner.state.value.subtitleLoading && visible() }
            fixture.main {
                // The Subtitles switch in Settings changes the preference directly.
                owner.setSubtitleDelay(1_000)
                val prefs = owner.state.value.preferences
                owner.updatePreferences(prefs.copy(options = prefs.options.copy(subtitlesEnabled = false)))
            }
            fixture.commandAt(20_000) { fixture.remote.seekBack() }
            fixture.main {
                assertFalse(visible())
                assertFalse(owner.state.value.subtitles.any { it.selected })
                assertNull(owner.state.value.subtitlesForAMomentUntilMs)
            }
            fixture.commandAt(30_000) { fixture.remote.seekForward() }
            fixture.main {
                assertFalse(visible())
                owner.updatePreferences(owner.state.value.preferences.copy(subtitlesOnSkipBack = true))
            }
            fixture.commandAt(20_000) { fixture.remote.seekBack() }
            fixture.await { visible() }
            fixture.main {
                assertFalse(owner.state.value.preferences.options.subtitlesEnabled)
                assertEquals(32_000L, owner.state.value.subtitlesForAMomentUntilMs)
                owner.setSubtitleDelay(0)
                assertFalse("The chosen file has a gap at 20 seconds", visible())
                owner.setSubtitleDelay(1_000)
                assertTrue("The line at 19 seconds should be visible again", visible())
            }
            fixture.commandAt(40_000) { fixture.remote.seekTo(40_000) }
            fixture.main {
                assertFalse(visible())
                assertNull(owner.state.value.subtitlesForAMomentUntilMs)
                val prefs = owner.state.value.preferences
                owner.updatePreferences(prefs.copy(options = prefs.options.copy(subtitlesEnabled = true)))
            }
            fixture.await { visible() }
        } finally { fixture.close(); frame.recycle(); blank.recycle() }
    }

    @Test fun subtitleReloadAndSessionReattachmentKeepOptionsWrapperAndPausedPosition() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start()
            val initial = fixture.mainValue { fixture.engine.sessionPlayer }
            fixture.main {
                fixture.owner.updatePreferences(PlaybackPreferences(PlaybackOptions(1.1f, VideoFit.CROP), seekStepMs = 20_000))
                fixture.engine.addSubtitles(listOf(ExternalSubtitle("late", "en", fixture.subtitleUrl)))
                fixture.engine.selectSubtitle("external:late")
            }
            fixture.await { fixture.engine.progressReady }
            fixture.main {
                assertFalse(fixture.raw.playWhenReady)
                assertEquals(30_000L, fixture.raw.currentPosition)
                assertEquals(1.1f, fixture.raw.playbackParameters.speed, 0f)
                assertSame(initial, fixture.engine.sessionPlayer)
                assertEquals(1, fixture.created.get())
                fixture.remote.release()
                fixture.session.release()
                assertEquals(Player.STATE_READY, fixture.raw.playbackState)
            }
            fixture.connect()
            fixture.await { fixture.remote.seekBackIncrement == 20_000L }
            fixture.commandAt(50_000) { fixture.remote.seekForward() }
            fixture.main { assertSame(initial, fixture.engine.sessionPlayer); assertEquals(1, fixture.created.get()) }
        } finally { fixture.close() }
    }

    @Test fun oldSessionWrapperCannotSeekNewSourceAndOldFeedbackCannotRestoreCapabilities() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start()
            val old = fixture.wrapper
            val previousGeneration = fixture.mainValue { fixture.owner.state.value.sourceGeneration }
            fixture.main { fixture.owner.play(selection(fixture.mediaUrl, 90_000)); fixture.owner.pause() }
            fixture.await { fixture.created.get() == 2 && fixture.engine.progressReady }
            fixture.main {
                assertTrue(fixture.owner.state.value.sourceGeneration > previousGeneration)
                val reports = fixture.reports().size
                old.seekTo(5_000); old.seekForward(); old.seekBack()
                assertEquals(90_000L, fixture.raw.currentPosition)
                assertEquals(reports, fixture.reports().size)
                assertEquals(Seekability.SEEKABLE, fixture.owner.state.value.seekability)
            }
        } finally { fixture.close() }
    }

    @Test fun unsupportedNavigationUnsetPositionAndWrongCurrentItemCannotSeekOrWriteHistory() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start() // Normal source preparation and explicit resume still use the raw player.
            fixture.main {
                for (command in listOf(Player.COMMAND_SEEK_TO_DEFAULT_POSITION, Player.COMMAND_SEEK_TO_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)) {
                    assertFalse("Unsupported single-item navigation command $command", fixture.wrapper.isCommandAvailable(command))
                }
                val before = fixture.reports().size
                fixture.wrapper.seekToDefaultPosition()
                fixture.wrapper.seekToDefaultPosition(0)
                fixture.wrapper.seekToNextMediaItem()
                fixture.wrapper.seekToPreviousMediaItem()
                fixture.wrapper.seekTo(1, 5_000)
                fixture.wrapper.seekTo(C.TIME_UNSET)
                // BasePlayer exposes the final dispatch method; exercise the handleSeek index guard,
                // rather than relying solely on a filtered COMMAND_SEEK_TO_MEDIA_ITEM entry point.
                (fixture.wrapper as BasePlayer).seekTo(1, 5_000, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, false)
                assertEquals(30_000L, fixture.raw.currentPosition)
                assertEquals(30_000L, fixture.owner.state.value.positionMs)
                assertEquals(before, fixture.reports().size)
                assertFalse(fixture.raw.playWhenReady)
            }
            fixture.commandAt(40_000) { fixture.remote.seekTo(40_000) }
        } finally { fixture.close() }
    }

    @Test fun modernRemoteInfinityIsIgnoredAndSubsequentValidSpeedStillWorks() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start()
            val before = fixture.mainValue { fixture.raw.playbackParameters }
            val observed = mutableListOf<PlaybackParameters>()
            fixture.main {
                fixture.raw.addListener(object : Player.Listener {
                    override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) { observed += playbackParameters }
                })
                // Use actual session dispatch: a boundary exception here escapes the app handler.
                fixture.remote.setPlaybackSpeed(Float.POSITIVE_INFINITY)
            }
            delay(300)
            fixture.main {
                assertEquals(before, fixture.raw.playbackParameters)
                assertEquals(1f, fixture.owner.state.value.preferences.options.speed, 0f)
                assertEquals(1f, fixture.owner.state.value.effectiveSpeed, 0f)
                assertTrue(observed.isEmpty())
                fixture.remote.setPlaybackSpeed(1.1f)
            }
            fixture.await { fixture.raw.playbackParameters.speed == 1.1f && fixture.owner.state.value.effectiveSpeed == 1.1f }
            fixture.main {
                assertEquals(1.1f, fixture.owner.state.value.preferences.options.speed, 0f)
                assertEquals(before.pitch, fixture.raw.playbackParameters.pitch, 0f)
                assertTrue(observed.isNotEmpty())
                assertTrue(observed.all { it.speed.isFinite() && it.pitch.isFinite() })
                assertFalse(fixture.raw.playWhenReady)
            }
        } finally { fixture.close() }
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    fun legacyRemoteInfinityIsIgnoredAndSubsequentValidSpeedStillWorks() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.start()
            val legacy = fixture.mainValue { PlatformController(instrumentation.targetContext, fixture.session.platformToken) }
            val before = fixture.mainValue { fixture.raw.playbackParameters }
            val observed = mutableListOf<PlaybackParameters>()
            fixture.main {
                fixture.raw.addListener(object : Player.Listener {
                    override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) { observed += playbackParameters }
                })
                legacy.transportControls.setPlaybackSpeed(Float.POSITIVE_INFINITY)
            }
            delay(300)
            fixture.main {
                assertEquals(before, fixture.raw.playbackParameters)
                assertEquals(1f, fixture.owner.state.value.preferences.options.speed, 0f)
                assertEquals(1f, fixture.owner.state.value.effectiveSpeed, 0f)
                assertTrue(observed.isEmpty())
                legacy.transportControls.setPlaybackSpeed(1.1f)
            }
            fixture.await { fixture.raw.playbackParameters.speed == 1.1f && fixture.owner.state.value.effectiveSpeed == 1.1f }
            fixture.main {
                assertEquals(1.1f, fixture.owner.state.value.preferences.options.speed, 0f)
                assertEquals(before.pitch, fixture.raw.playbackParameters.pitch, 0f)
                assertTrue(observed.isNotEmpty())
                assertTrue(observed.all { it.speed.isFinite() && it.pitch.isFinite() })
                assertFalse(fixture.raw.playWhenReady)
            }
        } finally { fixture.close() }
    }

    private inner class Fixture {
        val server = MockWebServer()
        val mediaUrl: String
        val subtitleUrl: String
        val rewindSubtitleUrl: String
        val created = AtomicInteger()
        private val commands = Collections.synchronizedList(mutableListOf<CoreCommand>())
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var owner: PlaybackController
        lateinit var engine: Media3Engine
        lateinit var raw: ExoPlayer
        lateinit var wrapper: Player
        lateinit var remote: MediaController
        lateinit var session: MediaSession
        private var ownerInitialized = false
        private var remoteInitialized = false
        private var sessionInitialized = false

        init {
            val bytes = instrumentation.context.assets.open("torrent-fixtures/test-pattern.mp4").use { it.readBytes() }
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path == "/rewind.vtt") return MockResponse().setHeader("Content-Type", "text/vtt")
                        .setBody("WEBVTT\n\n00:00:18.500 --> 00:00:19.500\nRewind\n\n00:00:28.000 --> 00:00:41.000\nLater\n")
                    if (request.path == "/late.vtt") return MockResponse().setHeader("Content-Type", "text/vtt").setBody("WEBVTT\n\n00:00:00.000 --> 00:02:05.000\nFixture\n")
                    val range = request.getHeader("Range")?.let { Regex("bytes=(\\d+)-(\\d*)").matchEntire(it) }
                    val start = range?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    val end = range?.groupValues?.get(2)?.toIntOrNull()?.coerceAtMost(bytes.lastIndex) ?: bytes.lastIndex
                    if (start !in bytes.indices || end < start) return MockResponse().setResponseCode(416)
                    return MockResponse().setResponseCode(if (range == null) 200 else 206)
                        .setHeader("Content-Type", "video/mp4").setHeader("Accept-Ranges", "bytes")
                        .apply { if (range != null) setHeader("Content-Range", "bytes $start-$end/${bytes.size}") }
                        .setBody(Buffer().write(bytes, start, end - start + 1))
                }
            }
            server.start()
            // MockWebServer.url may resolve its host; compute it on the instrumentation thread.
            mediaUrl = server.url("/media.mp4").toString()
            subtitleUrl = server.url("/late.vtt").toString()
            rewindSubtitleUrl = server.url("/rewind.vtt").toString()
        }

        suspend fun start() {
            main {
                owner = PlaybackController(scope, {
                    Media3Engine(instrumentation.targetContext) { next ->
                        if (next != null) { raw = next; wrapper = checkNotNull(engine.sessionPlayer); created.incrementAndGet() }
                    }.also { engine = it }
                }, { commands += it; CoreCommandResult.Success })
                ownerInitialized = true
                owner.play(selection(mediaUrl, 30_000)); owner.pause()
            }
            await { created.get() > 0 && engine.progressReady && owner.state.value.seekability == Seekability.SEEKABLE }
            connect()
            await { remote.currentPosition == 30_000L }
        }

        fun connect() {
            val connected = CompletableFuture<MediaController>()
            main {
                session = MediaSession.Builder(instrumentation.targetContext, wrapper).setId("controls-${System.nanoTime()}").build()
                sessionInitialized = true
                val pending = MediaController.Builder(instrumentation.targetContext, session.token).buildAsync()
                pending.addListener({ try { connected.complete(pending.get()) } catch (error: Exception) { connected.completeExceptionally(error) } }, Runnable::run)
            }
            remote = connected.get(10, TimeUnit.SECONDS)
            remoteInitialized = true
        }

        suspend fun commandAt(target: Long, command: () -> Unit) {
            val before = mainValue { reports().count { it.seek } }
            main(command)
            await { raw.currentPosition == target && owner.state.value.positionMs == target && reports().count { it.seek } == before + 1 }
            // Let deferred raw discontinuity/session feedback arrive, then check the report count again.
            delay(100)
            main { assertEquals(before + 1, reports().count { it.seek }); assertEquals(target, reports().last { it.seek }.positionMs) }
        }

        fun reports() = synchronized(commands) { commands.filterIsInstance<CoreCommand.ReportPlayback>() }
        fun main(action: () -> Unit) = this@Media3PlaybackControlsTest.main(action)
        fun <T> mainValue(read: () -> T): T {
            var value: T? = null
            main { value = read() }
            @Suppress("UNCHECKED_CAST") return value as T
        }
        suspend fun await(condition: () -> Boolean) = withTimeout(15_000) { while (!mainValue(condition)) delay(25) }
        fun close() {
            try {
                main {
                    if (remoteInitialized) remote.release()
                    if (sessionInitialized) session.release()
                    if (ownerInitialized) owner.stop()
                    scope.cancel()
                }
            } finally { server.shutdown() }
        }
    }

    /** Controlled metadata/verified-byte boundary; player and source are real, native networking is not under test. */
    private class ControlledPieces(private val bytes: ByteArray) : TorrentBackend {
        private lateinit var events: TorrentBackend.Events
        var pauses = 0
        private val pieceLength = 16_384
        override fun start(source: TorrentSource, directory: File, events: TorrentBackend.Events) { this.events = events }
        fun metadata(hash: String) = events.metadata(TorrentLayout(pieceLength, bytes.size.toLong(),
            listOf(TorrentFile(0, "fixture.mp4", 0, bytes.size.toLong()))), hash)
        override fun select(selection: TorrentSelection) {}
        override fun prioritize(ranges: Map<Long, IntRange>) {}
        override fun request(ticket: Long, index: Int, destination: ByteArray?) {
            val start = index * pieceLength
            events.piece(ticket, index, bytes.copyOfRange(start, minOf(start + pieceLength, bytes.size)))
        }
        override fun cancelRequest(ticket: Long) {}
        override fun pause() { pauses++ }
        override fun resume() {}
        override fun stop() {}
    }
}
