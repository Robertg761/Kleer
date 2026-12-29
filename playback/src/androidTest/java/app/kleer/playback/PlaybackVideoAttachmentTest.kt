package app.kleer.playback

import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.kleer.core.CoreCommand
import app.kleer.core.CoreCommandResult
import app.kleer.core.SelectedStream
import app.kleer.core.StreamDescriptor
import kotlinx.coroutines.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Checks attachment ownership with real Media3 views, independently of rendering/decoder support. */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackVideoAttachmentTest {
    @get:Rule val foreground = ActivityScenarioRule(PlaybackTestActivity::class.java)

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)

    @Test fun viewMountedDuringStartupAttachesWhenTheEngineArrives() = withFixture { fixture ->
        val gate = CompletableDeferred<CoreCommandResult>()
        fixture.startGate = gate
        main {
            fixture.controller.play(fixture.selection)
            fixture.controller.attachVideo(fixture.first)
            assertNull(fixture.first.player)
        }
        gate.complete(CoreCommandResult.Success)
        fixture.awaitPlayerCount(1)
        main { assertSame("A mounted view must survive suspended core startup", fixture.raw.last(), fixture.first.player) }
    }

    @Test fun sourceReplacementKeepsTheMountedViewWithoutAnotherUiUpdate() = withFixture { fixture ->
        main { fixture.controller.play(fixture.selection) }
        fixture.awaitPlayerCount(1)
        main {
            fixture.controller.attachVideo(fixture.first)
            assertSame(fixture.raw.last(), fixture.first.player)
            fixture.controller.play(fixture.selection)
        }
        fixture.awaitPlayerCount(2)
        main { assertSame("Source replacement must rebind the already mounted view", fixture.raw.last(), fixture.first.player) }
    }

    @Test fun detachedAndReplacedViewsAreNeverReattachedByLateStartup() = withFixture { fixture ->
        val gate = CompletableDeferred<CoreCommandResult>()
        fixture.startGate = gate
        main {
            fixture.controller.play(fixture.selection)
            fixture.controller.attachVideo(fixture.first)
            fixture.controller.attachVideo(fixture.second)
            fixture.controller.detachVideo(fixture.first)
        }
        gate.complete(CoreCommandResult.Success)
        fixture.awaitPlayerCount(1)
        main {
            assertNull(fixture.first.player)
            assertSame(fixture.raw.last(), fixture.second.player)
            fixture.controller.detachVideo(fixture.second)
            fixture.controller.play(fixture.selection)
        }
        fixture.awaitPlayerCount(2)
        main {
            assertNull(fixture.first.player)
            assertNull(fixture.second.player)
        }
    }

    @Test fun detachingThePendingViewCancelsItsAttachment() = withFixture { fixture ->
        val gate = CompletableDeferred<CoreCommandResult>()
        fixture.startGate = gate
        main {
            fixture.controller.attachVideo(fixture.first)
            fixture.controller.play(fixture.selection)
            fixture.controller.detachVideo(fixture.first)
        }
        gate.complete(CoreCommandResult.Success)
        fixture.awaitPlayerCount(1)
        main { assertNull(fixture.first.player) }
    }

    @Test fun staleDetachCannotDisconnectOrForgetTheCurrentView() = withFixture { fixture ->
        main { fixture.controller.play(fixture.selection) }
        fixture.awaitPlayerCount(1)
        main {
            fixture.controller.attachVideo(fixture.first)
            fixture.controller.attachVideo(fixture.second)
            fixture.controller.detachVideo(fixture.first)
            assertNull(fixture.first.player)
            assertSame(fixture.raw.last(), fixture.second.player)
            fixture.controller.play(fixture.selection)
        }
        fixture.awaitPlayerCount(2)
        main {
            assertNull(fixture.first.player)
            assertSame("A stale detach must not clear the mounted view's attachment intent",
                fixture.raw.last(), fixture.second.player)
        }
    }

    private fun withFixture(test: suspend (Fixture) -> Unit) = runBlocking {
        val fixture = Fixture()
        try { fixture.initialize(); test(fixture) } finally { fixture.close() }
    }

    private inner class Fixture {
        private val server = MockWebServer().apply {
            start()
            repeat(3) { enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)) }
        }
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val selection = SelectedStream("movie", "attachment", StreamDescriptor("attachment",
            buildJsonObject { put("url", server.url("/pending.mp4").toString()) }), 0)
        var startGate: CompletableDeferred<CoreCommandResult>? = null
        val raw = mutableListOf<ExoPlayer>()
        lateinit var controller: PlaybackController
        lateinit var first: PlayerView
        lateinit var second: PlayerView
        fun initialize() = main {
            first = PlayerView(instrumentation.targetContext)
            second = PlayerView(instrumentation.targetContext)
            controller = PlaybackController(scope, {
                Media3Engine(instrumentation.targetContext) { player -> if (player != null) raw += player }
            }, { command ->
                if (command is CoreCommand.StartPlayback) startGate?.await() ?: CoreCommandResult.Success
                else CoreCommandResult.Success
            })
        }
        suspend fun awaitPlayerCount(count: Int) = withTimeout(5_000) {
            var ready = false
            while (!ready) {
                main { ready = raw.size >= count }
                if (!ready) delay(10)
            }
        }
        fun close() {
            main {
                if (::controller.isInitialized) controller.stop()
                scope.cancel()
            }
            server.shutdown()
        }
    }
}
