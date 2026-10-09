package app.kleer.playback
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.coroutines.CoroutineContext
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackSourceObserverTest {
 // Force nested launches inline, as required to expose publication before callbacks.
 private val immediate = object : CoroutineDispatcher() {
  override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
 }
 @Test fun initialFailureAndReentrantReleaseLeaveNoCollectorOrDecoder()=runTest {
  val parent=SupervisorJob();val scope=CoroutineScope(parent+immediate)
  val state=MutableStateFlow("failed");val observer=PlaybackSourceObserver(scope)
  var created=0;var cancelled=0;var closed=0;var resolving=0
  val pending=CompletableDeferred<Unit>()
  val preparation=PlaybackPreparation<Any,Unit>(scope,{cancelled++},{closed++})
  try {
   preparation.start(90_000,{Any()},{resolving++;pending.await()},opened={
    observer.observe(state){
     if(it=="failed"){observer.close();preparation.release()}
    }
   },ready={_,_->created++},failure={throw it})
   assertEquals(0,state.subscriptionCount.value)
   assertEquals(0,resolving);assertEquals(0,created)
   assertEquals(1,cancelled);assertEquals(1,closed)
   assertFalse(parent.children.any{it.isActive})
  } finally {parent.cancel()}
 }
 @Test fun immediateOpenedReleaseDoesNotLeaveUnpublishedPreparationWaiting()=runTest {
  val parent=SupervisorJob();val scope=CoroutineScope(parent+immediate)
  val pending=CompletableDeferred<Unit>();var resolving=0;var closed=0
  val preparation=PlaybackPreparation<Any,Unit>(scope,{},{closed++})
  try {
   preparation.start(90_000,{Any()},{resolving++;pending.await()},opened={preparation.release()},ready={_,_->fail("stale decoder")},failure={throw it})
   assertEquals(0,resolving);assertEquals(1,closed);assertFalse(parent.children.any{it.isActive})
  } finally {parent.cancel()}
 }
}
