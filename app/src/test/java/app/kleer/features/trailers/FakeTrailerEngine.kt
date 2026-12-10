package app.kleer.features.trailers

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import app.kleer.ui.CinemaText

/** A trailer player with no WebView: records what the page asks and lets a test send the player's events. */
internal class FakeTrailerPlayer : TrailerPlayer {
    val calls = mutableListOf<String>()
    var released = false
    var events: (PlayerEvent) -> Unit = {}
    override fun load(youTubeId: String) { calls += "load $youTubeId" }
    override fun play() { calls += "play" }
    override fun pause() { calls += "pause" }
    override fun seekTo(positionMs: Long) { calls += "seek $positionMs" }
    override fun release() { released = true; calls += "release" }
}

internal class FakeTrailerEngine : TrailerEngine {
    val players = mutableListOf<FakeTrailerPlayer>()
    val last: FakeTrailerPlayer get() = players.last()
    @Composable override fun rememberPlayer(events: (PlayerEvent) -> Unit): TrailerPlayer? {
        val player = remember { FakeTrailerPlayer().also { players += it } }
        player.events = events
        return player
    }
    @Composable override fun Surface(player: TrailerPlayer, modifier: Modifier) {
        Box(modifier.background(Color(0xFF202830))) { CinemaText("Stand-in for YouTube's player", Modifier.align(Alignment.Center)) }
    }
}
