package app.kleer.playback
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackPreparationTest {
 private class Session { var cancelled=false; var closes=0 }
 @Test fun resolvingPreservesNinetySecondsAndPendingPauseSeek()=runTest {
  val source=CompletableDeferred<Session>();val session=Session();var result:Pair<Long,Boolean>?=null
  val prep=PlaybackPreparation<Session,Unit>(this,{it.cancelled=true},{it.closes++})
  prep.start(90_000,{source.await()},{},{},{_,_->result=prep.positionMs to prep.playWhenReady},{throw it})
  runCurrent();assertEquals(90_000,prep.positionMs)
  prep.pause();prep.seekTo(123_000);source.complete(session);runCurrent()
  assertEquals(123_000L to false,result)
  prep.release();runCurrent();assertTrue(session.cancelled);assertEquals(1,session.closes)
 }
 @Test fun cancelledLateAcquireCannotCreatePlayerOrLeakSession()=runTest {
  val gate=CompletableDeferred<Unit>();val session=Session();var created=0;var failed=0
  val prep=PlaybackPreparation<Session,Unit>(this,{it.cancelled=true},{it.closes++})
  prep.start(90_000,{withContext(NonCancellable){gate.await();session}},{},ready={_,_->created++},failure={failed++})
  runCurrent();prep.release();gate.complete(Unit);runCurrent()
  assertEquals(0,created);assertEquals(0,failed);assertTrue(session.cancelled);assertEquals(1,session.closes)
 }
 @Test fun oldCleanupAndMetadataCannotCancelReplacement()=runTest {
  val first=Session();val second=Session();val metadata=CompletableDeferred<Unit>();val closeGate=CompletableDeferred<Unit>()
  val results=mutableListOf<Session>()
  val prep=PlaybackPreparation<Session,Unit>(this,{it.cancelled=true},{if(it===first)closeGate.await();it.closes++})
  prep.start(90_000,{first},{metadata.await()},ready={s,_->results+=s},failure={throw it});runCurrent()
  prep.start(91_000,{second},{},ready={s,_->results+=s},failure={throw it});runCurrent()
  assertTrue(first.cancelled);assertFalse(second.cancelled);assertEquals(listOf(second),results)
  metadata.complete(Unit);closeGate.complete(Unit);runCurrent()
  assertEquals(listOf(second),results);assertFalse(second.cancelled);assertEquals(1,first.closes)
  prep.release();runCurrent();assertEquals(1,second.closes)
 }
 @Test fun resolveFailureKeepsResumeAndDisposesCapturedResource()=runTest {
  val source=Session();var failures=0
  val prep=PlaybackPreparation<Session,Unit>(this,{it.cancelled=true},{it.closes++})
  prep.start(90_000,{source},{throw IllegalStateException("native")},ready={_,_->fail("must not create")},failure={failures++})
  runCurrent();assertEquals(1,failures);assertEquals(90_000,prep.positionMs);assertTrue(source.cancelled);assertEquals(1,source.closes)
 }
 @Test fun initialPausedRequestIsRetainedThroughResolution()=runTest {
  val session=Session();var desired:Boolean?=null
  val prep=PlaybackPreparation<Session,Unit>(this,{it.cancelled=true},{it.closes++})
  prep.start(120_000,{session},{},ready={_,_->desired=prep.playWhenReady},failure={throw it},initialPlayWhenReady=false)
  runCurrent();assertEquals(false,desired);assertEquals(120_000L,prep.positionMs)
  prep.release();runCurrent()
 }
 @Test fun reentrantReleaseAtOpenPreventsDecoderCreationAndClosesOnce()=runTest {
  val session=Session();var created=0
  val prep=PlaybackPreparation<Session,Unit>(this,{it.cancelled=true},{it.closes++})
  prep.start(90_000,{session},{},opened={prep.release()},ready={_,_->created++},failure={throw it})
  runCurrent();assertEquals(0,created);assertTrue(session.cancelled);assertEquals(1,session.closes)
 }

}
