package app.kleer.playback

import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.kleer.core.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Start fixtures with adb reverse tcp:8765 tcp:8765. Requires an actual Android decoder. */
@RunWith(AndroidJUnit4::class)
class DirectPlaybackTest {
    @get:Rule val foreground = ActivityScenarioRule(PlaybackTestActivity::class.java)

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun selection(resume: Long = 0, path: String = "/playback/direct") = SelectedStream("movie", "tt1254207",
        StreamDescriptor("fixture", Json.parseToJsonElement("""{"url":"http://127.0.0.1:8765$path","behaviorHints":{"proxyHeaders":{"request":{"X-Fixture-Token":"fixture-request-secret"}}}}""").jsonObject), resume)
    @Test fun redirectDecodeSeekSubtitlePauseReplacementAndReopen() {
        lateinit var engine: Media3Engine
        var subtitleId: String? = null
        fun start(resume: Long): CountDownLatch {
            val ready = CountDownLatch(1)
            instrumentation.runOnMainSync {
                engine = Media3Engine(instrumentation.targetContext)
                engine.prepare(PlaybackRequest(selection(resume), listOf(ExternalSubtitle("fixture-en", "en", "http://127.0.0.1:8765/subtitles/en.vtt")))) {
                    if (it is EngineEvent.Tracks) subtitleId = it.subtitles.firstOrNull()?.id
                    if (it == EngineEvent.Playing) ready.countDown()
                }
            }
            return ready
        }
        try {
            assertTrue("Redirect source did not play", start(0).await(30, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                engine.seekTo(30_000)
                assertNotNull("External subtitle was not exposed", subtitleId)
                engine.selectSubtitle(subtitleId); engine.selectSubtitle(null); engine.pause(); engine.release()
            }
            assertTrue("Replacement did not play", start(90_000).await(30, TimeUnit.SECONDS))
            instrumentation.runOnMainSync { assertTrue(engine.positionMs >= 90_000); engine.pause(); engine.release() }
            assertTrue("Reopened source did not play", start(90_000).await(30, TimeUnit.SECONDS))
            instrumentation.runOnMainSync { assertTrue(engine.positionMs >= 90_000) }
        } finally { instrumentation.runOnMainSync { engine.release() } }
    }
    @Test fun expiredLinkReturnsTypedRecoverableFailure() {
        val failed = CountDownLatch(1)
        var failure: PlaybackFailure? = null
        lateinit var engine: Media3Engine
        instrumentation.runOnMainSync {
            engine = Media3Engine(instrumentation.targetContext)
            engine.prepare(PlaybackRequest(selection(path = "/playback/expired"), emptyList())) {
                if (it is EngineEvent.Failed) { failure = it.failure; failed.countDown() }
            }
        }
        try { assertTrue(failed.await(30, TimeUnit.SECONDS)); assertEquals(PlaybackFailure.EXPIRED, failure) }
        finally { instrumentation.runOnMainSync { engine.release() } }
    }
    @Test fun selectingLateAddonSubtitlePreservesPausedPosition() {
        val playing = CountDownLatch(1)
        val subtitleReady = CountDownLatch(1)
        val selecting = java.util.concurrent.atomic.AtomicBoolean(false)
        lateinit var engine: Media3Engine
        var position = 0L
        instrumentation.runOnMainSync {
            engine = Media3Engine(instrumentation.targetContext)
            engine.prepare(PlaybackRequest(selection(90_000), emptyList())) {
                if (it == EngineEvent.Playing) playing.countDown()
                // Kleer renders addon subtitles itself: selection finishes loading without reloading media.
                if (it is EngineEvent.SubtitleStatus && !it.loading && selecting.get()) subtitleReady.countDown()
            }
        }
        try {
            assertTrue(playing.await(30, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                engine.pause()
                position = engine.positionMs
                engine.addSubtitles(listOf(ExternalSubtitle("late", "en", "http://127.0.0.1:8765/subtitles/en.vtt")))
                assertEquals(position, engine.positionMs)
                selecting.set(true)
                engine.selectSubtitle("external:late")
            }
            assertTrue(subtitleReady.await(30, TimeUnit.SECONDS))
            instrumentation.runOnMainSync { assertTrue(kotlin.math.abs(engine.positionMs - position) < 500) }
        } finally { instrumentation.runOnMainSync { engine.release() } }
    }

}
