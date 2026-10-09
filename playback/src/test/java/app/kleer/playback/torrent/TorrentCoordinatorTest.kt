package app.kleer.playback.torrent

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TorrentCoordinatorTest {
 private val source = TorrentSource.magnet("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567")
 @Test fun replacementWaitsForReleaseAndFailedReleaseBlocksNewSession() = runTest {
  val root=Files.createTempDirectory("coordinator").toFile()
  val backends=mutableListOf<TorrentSessionTest.FakeBackend>()
  val stores=mutableListOf<TorrentStorage>()
  val coordinator=TorrentSessionCoordinator(UnconfinedTestDispatcher(testScheduler)) { cache,input ->
   val backend=TorrentSessionTest.FakeBackend().also {backends+=it}
   val storage=TorrentStorage(cache) {Long.MAX_VALUE}.also{stores+=it}
   TorrentSession(input,storage,backend)
  }
  try {
   val first=coordinator.open(root,source)
   backends[0].stopFails=true
   try {coordinator.open(root,source); fail("release must fail")} catch(e:TorrentSessionException) {assertEquals(TorrentSessionFailure.RELEASE,e.failure)}
   assertEquals(1,backends.size); assertTrue(stores[0].directory.exists())
   assertEquals(TorrentSessionState.Closed,first.state.value)
   backends[0].stopFails=false
   val second=coordinator.open(root,source)
   assertTrue(backends[0].stopped); assertFalse(stores[0].directory.exists())
   first.cancel(); assertEquals(TorrentSessionState.FindingPeers,second.state.value)
  } finally {backends.forEach{it.stopFails=false}; coordinator.closeCurrent(); root.deleteRecursively()}
 }
 @Test fun cancellationAtDispatcherReturnReleasesInstalledSession() = runTest {
  val root=Files.createTempDirectory("handoff").toFile()
  val backend=TorrentSessionTest.FakeBackend()
  val storage=TorrentStorage(root) {Long.MAX_VALUE}
  val entered=CountDownLatch(1)
  val ioDone=CountDownLatch(1)
  // Run IO off scheduler; latch fires after withContext's block returns and schedules caller resumption.
  val dispatcher=object: CoroutineDispatcher() {
   override fun dispatch(context:CoroutineContext,block:Runnable) {
    Thread {entered.countDown(); try {block.run()} finally {ioDone.countDown()} }.start()
   }
  }
  val coordinator=TorrentSessionCoordinator(dispatcher){_,input->TorrentSession(input,storage,backend)}
  try {
   val opening=async {coordinator.open(root,source)}
   runCurrent(); assertTrue(entered.await(5,TimeUnit.SECONDS)); assertTrue(ioDone.await(5,TimeUnit.SECONDS))
   opening.cancel() // IO succeeded, caller continuation still queued in test scheduler.
   opening.join()
   assertTrue(backend.stopped); assertFalse(storage.directory.exists())
  } finally {coordinator.closeCurrent(); root.deleteRecursively()}
 }
 @Test fun replacementCannotStartUntilNativeDestructorCompletes() = runTest {
  val root=Files.createTempDirectory("release-order").toFile()
  val backends=mutableListOf<TorrentSessionTest.FakeBackend>()
  val entered=CountDownLatch(1); val gate=CountDownLatch(1)
  val coordinator=TorrentSessionCoordinator(UnconfinedTestDispatcher(testScheduler)) { cache,input ->
   val backend=TorrentSessionTest.FakeBackend().also { backends+=it }
   TorrentSession(input,TorrentStorage(cache){Long.MAX_VALUE},backend)
  }
  try {
   coordinator.open(root,source)
   backends[0].stopEntered=entered; backends[0].stopGate=gate
   val replacement=async { coordinator.open(root,source) }; runCurrent()
   assertTrue(entered.await(5,TimeUnit.SECONDS))
   assertEquals(1,backends.size); assertFalse(replacement.isCompleted)
   gate.countDown(); replacement.await()
   assertEquals(2,backends.size); assertTrue(backends[0].stopped)
  } finally {gate.countDown(); coordinator.closeCurrent(); root.deleteRecursively()}
 }
}
