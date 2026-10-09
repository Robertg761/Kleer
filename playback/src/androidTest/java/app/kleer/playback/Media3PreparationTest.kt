package app.kleer.playback
import androidx.media3.ui.PlayerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.kleer.core.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
@RunWith(AndroidJUnit4::class)
class Media3PreparationTest {
 @Test fun attachedOutputAndResumeSurvivePreparationAndPendingSeek() {
  val instrumentation=InstrumentationRegistry.getInstrumentation()
  val server=MockWebServer();server.start();server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
  val sourceUrl=server.url("/pending.mp4").toString()
  lateinit var engine:Media3Engine
  var initialized=false
  try {
   instrumentation.runOnMainSync {
    engine=Media3Engine(instrumentation.targetContext); initialized=true
    val view=PlayerView(instrumentation.targetContext)
    engine.attachVideo(view)
    val stream=StreamDescriptor("fixture",buildJsonObject{put("url",sourceUrl)})
    val selected=SelectedStream("movie","fixture",stream,90_000)
    engine.prepare(PlaybackRequest(selected,emptyList(),playWhenReady=false)){}
    assertNotNull("Output attached before prepare must receive the later player",view.player)
    assertFalse(engine.progressReady);assertEquals(90_000L,engine.positionMs)
    assertFalse(view.player!!.playWhenReady)
    engine.seekTo(123_000);assertEquals(123_000L,engine.positionMs);assertEquals(0L,engine.durationMs)
    engine.release();assertNull(view.player)
   }
  } finally { if(initialized)instrumentation.runOnMainSync{engine.release()};server.shutdown() }
 }
}
