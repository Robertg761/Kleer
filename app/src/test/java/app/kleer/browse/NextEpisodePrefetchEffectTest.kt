package app.kleer.browse

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.kleer.core.*
import app.kleer.playback.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Review finding 4: leaving the player pane (Stop, choosing a source, refreshing sources) forgets the next episode's
 * source found ahead. The pane's effect clears it when it leaves the composition. No drawing: Robolectric's legacy
 * graphics are enough, so this runs on every host.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NextEpisodePrefetchEffectTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private class Engine : PlaybackEngine {
        override var positionMs = 0L
        override val durationMs = 2_700_000L
        override fun prepare(request: PlaybackRequest, listener: (EngineEvent) -> Unit) { }
        override fun play() { }
        override fun pause() { }
        override fun seekTo(positionMs: Long) { this.positionMs = positionMs }
        override fun selectAudio(trackId: String) { }
        override fun selectSubtitle(trackId: String?) { }
        override fun addSubtitles(tracks: List<ExternalSubtitle>) { }
        override fun release() { }
    }

    @Test fun leavingThePlayerPaneForgetsTheChoice() {
        val e1 = "show:1:1"
        val e2 = "show:1:2"
        val media = MediaItem("show", "series", "Show", payload = buildJsonObject { put("id", "show") },
            videos = listOf(1, 2).map { VideoInfo("show:1:$it", "Episode $it", 1, it, "2020-01-0${it}T00:00:00.000Z") })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val source = MutableStateFlow(CoreSnapshot(details = media, selectedMetaId = "show", selectedVideoId = e1,
                streams = listOf(StreamGroup("a", e1, "series", emptyList(), false))))
            val quick = QuickPlayController(source, { CoreCommandResult.Success }, scope, timeoutMs = 100,
                instantGraceMs = 66, prefetchWork = Dispatchers.Unconfined, prefetchSettleMs = 150)
            val player = PlaybackController(scope, { Engine() }, { CoreCommandResult.Success })
            var shown by mutableStateOf(true)
            var tick by mutableStateOf(0)
            compose.setContent {
                if (shown) {
                    tick // recomposed while the pane stays
                    NextEpisodePrefetchEffect(quick.nextEpisode, player, media, e1, enabled = true)
                }
            }
            compose.waitForIdle()
            compose.runOnIdle { quick.nextEpisode.prepare("series", "show", e2, null) }
            assertTrue(quick.nextEpisode.holds("show", e2))
            compose.runOnIdle { tick++ }
            compose.waitForIdle()
            assertTrue("still in the player: kept", quick.nextEpisode.holds("show", e2))
            compose.runOnIdle { shown = false }
            compose.waitForIdle()
            assertFalse("the player pane left: forgotten", quick.nextEpisode.holds("show", e2))
        } finally { scope.cancel() }
    }
}
