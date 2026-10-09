package app.kleer.playback.torrent
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TorrentSessionTest {
 private val layout = TorrentLayout(4,12,listOf(TorrentFile(0,"large.mp4",0,8),TorrentFile(1,"small.mp4",8,4)))
 internal class FakeBackend: TorrentBackend {
  lateinit var events: TorrentBackend.Events
  val requests = mutableListOf<Pair<Long,Int>>()
  var ranges = emptyMap<Long,IntRange>()
  var paused = false
  var stopFails = false
  var stopped = false
  var selected: TorrentSelection? = null
  var stopEntered: CountDownLatch? = null
  var stopGate: CountDownLatch? = null
  override fun start(source: TorrentSource,directory: File,events: TorrentBackend.Events) { this.events=events }
  override fun select(selection: TorrentSelection) { selected=selection }
  override fun prioritize(ranges: Map<Long,IntRange>) { this.ranges=ranges }
  override fun request(ticket: Long,index: Int) { requests += ticket to index }
  override fun cancelRequest(ticket: Long) {}
  override fun pause() { paused=true }
  override fun resume() { paused=false }
  override fun stop() { stopEntered?.countDown(); check(stopGate?.await(5,TimeUnit.SECONDS) != false); if(stopFails) error("private tracker secret"); stopped=true }
 }
 private class Fixture(index: Int? = null) {
  val root = Files.createTempDirectory("session-test").toFile()
  var free = Long.MAX_VALUE
  val storage = TorrentStorage(root) {free}
  val backend=FakeBackend()
  val session=TorrentSession(TorrentSource.magnet("magnet:?xt=urn:btih:opaque",index),storage,backend).also{it.start()}
  suspend fun cleanup() { backend.stopFails=false; session.close(); root.deleteRecursively() }
 }
 @Test fun metadataSelectsExplicitNonlargestFile() = runTest {
  val f=Fixture(1)
  try { f.backend.events.metadata(layout, "0123456789abcdef0123456789abcdef01234567"); assertEquals(1,f.session.awaitReady().file.index); assertEquals(1,f.backend.selected!!.file.index) }
  finally {f.cleanup()}
 }
 @Test fun invalidExplicitSelectionFailsWithoutDownloading() = runTest {
  val f=Fixture(9)
  try { f.backend.events.metadata(layout, "0123456789abcdef0123456789abcdef01234567"); assertEquals(TorrentSessionState.Failed(TorrentSessionFailure.INVALID_FILE),f.session.state.value); assertNull(f.backend.selected); assertTrue(f.backend.paused) }
  finally {f.cleanup()}
 }
 @Test fun cancelOneReaderDiscardsItsDelayedCallbackWhileNewReaderSucceeds() = runTest {
  val f=Fixture()
  try {
   f.backend.events.metadata(layout, "0123456789abcdef0123456789abcdef01234567")
   f.session.prioritize(10,0,1)
   val a=async { f.session.readVerifiedPiece(10,0) }; runCurrent()
   val first=f.backend.requests.single()
   f.session.cancelReader(10); runCurrent(); assertTrue(a.isCancelled)
   f.session.prioritize(11,0,1)
   val b=async { f.session.readVerifiedPiece(11,0) }; runCurrent()
   f.backend.events.piece(first.first,0,byteArrayOf(9,9,9,9)); runCurrent(); assertFalse(b.isCompleted)
   f.backend.events.piece(f.backend.requests.last().first,0,byteArrayOf(1,2,3,4))
   assertArrayEquals(byteArrayOf(1,2,3,4),b.await())
   assertEquals(setOf(11L),f.backend.ranges.keys)
  } finally {f.cleanup()}
 }
 @Test fun cancellationOfCoroutineUnregistersBlockedRead() = runTest {
  val f=Fixture()
  try {
   f.backend.events.metadata(layout, "0123456789abcdef0123456789abcdef01234567"); f.session.prioritize(1,0,1)
   val read=async{ f.session.readVerifiedPiece(1,0) }; runCurrent(); read.cancelAndJoin()
   f.session.cancel(); assertEquals(TorrentSessionState.Closed,f.session.state.value)
  } finally {f.cleanup()}
 }
 @Test fun cancelSettlesStartupAndPreventsCallbackRevival() = runTest {
  val f=Fixture()
  try {
   val startup=async{ f.session.awaitReady() }; runCurrent(); f.session.cancel(); runCurrent()
   assertTrue(startup.isCancelled); assertTrue(f.backend.paused)
   f.backend.events.metadata(layout, "0123456789abcdef0123456789abcdef01234567"); f.backend.events.stalled(false)
   assertEquals(TorrentSessionState.Closed,f.session.state.value)
  } finally {f.cleanup()}
 }
 @Test fun stalledPeersRecoverAndPausePreservesPausedState() = runTest {
  val f=Fixture()
  try {
   f.backend.events.metadata(layout, "0123456789abcdef0123456789abcdef01234567"); f.backend.events.stalled(true)
   assertEquals(TorrentSessionState.Stalled,f.session.state.value)
   f.backend.events.stalled(false); assertEquals(TorrentSessionState.Buffering,f.session.state.value)
   f.session.pause(); f.backend.events.stalled(false)
   assertEquals(TorrentSessionState.Paused,f.session.state.value); assertTrue(f.backend.paused)
   f.session.resume(); assertFalse(f.backend.paused)
  } finally {f.cleanup()}
 }
 @Test fun lowSpaceStopsNativeWorkAndFailsPendingReaders() = runTest {
  val f=Fixture()
  try {
   f.backend.events.metadata(layout, "0123456789abcdef0123456789abcdef01234567")
   f.free=TorrentStorage.MIN_FREE_BYTES
   f.backend.events.checkStorage()
   assertTrue(f.backend.paused)
   assertEquals(TorrentSessionState.Failed(TorrentSessionFailure.STORAGE),f.session.state.value)
  } finally {f.cleanup()}
 }
 @Test fun nativeReadErrorIsSanitizedAndTerminal() = runTest {
  val f=Fixture()
  try {
   f.backend.events.metadata(layout, "0123456789abcdef0123456789abcdef01234567"); f.backend.events.failure(TorrentSessionFailure.NATIVE)
   f.backend.events.stalled(false)
   assertEquals(TorrentSessionState.Failed(TorrentSessionFailure.NATIVE),f.session.state.value)
   assertTrue(f.backend.paused)
  } finally {f.cleanup()}
 }
 @Test fun failedNativeReleaseRetainsFilesAndCanRetry() = runTest {
  val f=Fixture()
  try {
   File(f.storage.directory,"payload").writeText("still owned")
   f.backend.stopFails=true
   try { f.session.close(); fail("must fail") } catch(e: TorrentSessionException) { assertEquals(TorrentSessionFailure.RELEASE,e.failure); assertNull(e.cause) }
   assertTrue(f.storage.directory.exists()); assertFalse(f.backend.stopped)
   TorrentStorage.cleanAbandoned(f.root); assertTrue(f.storage.directory.exists())
   f.backend.stopFails=false; f.session.close(); assertTrue(f.backend.stopped); assertFalse(f.storage.directory.exists())
  } finally {f.cleanup()}
 }
 @Test fun tinyPieceMetadataCannotAllocateAnUnboundedDeadlineWindow() = runTest {
  val f=Fixture()
  try {
   f.backend.events.metadata(TorrentLayout(1,100000,listOf(TorrentFile(0,"tiny.mp4",0,100000))), "0123456789abcdef0123456789abcdef01234567")
   assertThrows(TorrentSessionException::class.java) { f.session.prioritize(1,0,99999) }
   assertTrue(f.backend.ranges.isEmpty())
  } finally {f.cleanup()}
 }
 @Test fun replacingOneReaderWindowPreservesAnotherReader() = runTest {
  val f=Fixture()
  try {
   f.backend.events.metadata(layout, "0123456789abcdef0123456789abcdef01234567")
   f.session.prioritize(1,0,1); f.session.prioritize(2,0,0)
   f.session.prioritize(1,1,1)
   assertEquals(mapOf(1L to 1..1,2L to 0..0), f.backend.ranges)
   f.session.cancelReader(1)
   assertEquals(mapOf(2L to 0..0),f.backend.ranges)
  } finally {f.cleanup()}
 }
 @Test fun lowSpaceImmediatelySettlesAnUnavailablePieceWait() = runTest {
  val f=Fixture()
  try { supervisorScope {
   f.backend.events.metadata(layout, "0123456789abcdef0123456789abcdef01234567")
   f.session.prioritize(1,0,1)
   val waiting=async { f.session.readVerifiedPiece(1,0) }; runCurrent()
   f.free=0; f.backend.events.checkStorage(); runCurrent()
   assertTrue(waiting.isCompleted)
   try {waiting.await(); fail("storage failure required")} catch(e:TorrentSessionException) {assertEquals(TorrentSessionFailure.STORAGE,e.failure)}
   assertTrue(f.backend.paused)
  }} finally {f.cleanup()}
 }
 @Test fun cancelSettlesMultipleUnconfinedReadersWithoutReentrantMapMutation() = runTest {
  val f=Fixture()
  try {
   f.backend.events.metadata(layout, "0123456789abcdef0123456789abcdef01234567")
   f.session.prioritize(1,0,1); f.session.prioritize(2,0,1)
   val a=async(UnconfinedTestDispatcher(testScheduler)){f.session.readVerifiedPiece(1,0)}
   val b=async(UnconfinedTestDispatcher(testScheduler)){f.session.readVerifiedPiece(2,1)}
   f.session.cancel()
   assertTrue(a.isCancelled); assertTrue(b.isCancelled)
  } finally {f.cleanup()}
 }
}
