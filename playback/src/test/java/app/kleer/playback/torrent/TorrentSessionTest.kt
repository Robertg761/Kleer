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
  var lastDestination: ByteArray? = null
  var ranges = emptyMap<Long,IntRange>()
  var paused = false
  var stopFails = false
  var stopped = false
  var selected: TorrentSelection? = null
  var background = emptySet<Int>()
  val backgroundHistory = mutableListOf<Set<Int>>()
  val backgroundRequests = mutableListOf<Pair<Long,Int>>()
  val cancelled = mutableListOf<Long>()
  var stopEntered: CountDownLatch? = null
  var stopGate: CountDownLatch? = null
  var networkChanges = 0
  val readAheadHistory = mutableListOf<IntRange?>()
  val readAhead get() = readAheadHistory.lastOrNull()
  override fun readAhead(range: IntRange?) { readAheadHistory += range }
  override fun start(source: TorrentSource,directory: File,events: TorrentBackend.Events) { this.events=events }
  override fun select(selection: TorrentSelection) { selected=selection }
  override fun prioritize(ranges: Map<Long,IntRange>) { this.ranges=ranges }
  override fun request(ticket: Long,index: Int,destination: ByteArray?) {
   lastDestination = destination
   requests += ticket to index
  }
  override fun prioritizeBackground(pieces: Set<Int>) { background=pieces; backgroundHistory += pieces }
  override fun requestBackground(ticket: Long,index: Int) { backgroundRequests += ticket to index }
  override fun cancelRequest(ticket: Long) { cancelled += ticket }
  override fun pause() { paused=true }
  override fun resume() { paused=false }
  override fun networkChanged() { networkChanges++ }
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
 @Test fun sessionPassesTheCacheBufferOnlyToTheRequestThatOwnsIt() = runTest {
  val f = Fixture()
  try {
   f.backend.events.metadata(layout, "0123456789abcdef0123456789abcdef01234567")
   f.session.prioritize(10, 0, 1)
   val evicted = ByteArray(4)
   val first = async { f.session.readVerifiedPiece(10, 0, evicted) }
   runCurrent()
   assertSame(evicted, f.backend.lastDestination)
   f.backend.events.piece(f.backend.requests.single().first, 0, evicted)
   assertSame(evicted, first.await())
   val next = async { f.session.readVerifiedPiece(10, 1) }
   runCurrent()
   assertNull(f.backend.lastDestination)
   f.backend.events.piece(f.backend.requests.last().first, 1, ByteArray(4))
   assertNotSame(evicted, next.await())
  } finally { f.cleanup() }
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
 // Pieces of 4 bytes: the video is bytes 0-9, its subtitle bytes 10-15 (pieces 2 and 3).
 private val subtitled = TorrentLayout(4,16,listOf(TorrentFile(0,"Movie/movie.mp4",0,10),TorrentFile(1,"Movie/movie.en.srt",10,6)))
 private val hash = "0123456789abcdef0123456789abcdef01234567"
 private fun piece(index: Int) = ByteArray(minOf(4,16-index*4)) { (index*4+it).toByte() }
 @Test fun backgroundReadReturnsTheFileSliceWithoutChangingPlaybackState() = runTest {
  val f=Fixture(0)
  try {
   f.backend.events.metadata(subtitled, hash)
   f.session.prioritize(1,0,0)
   val playing=async { f.session.readVerifiedPiece(1,0) }; runCurrent()
   f.backend.events.piece(f.backend.requests.single().first,0,piece(0)); playing.await()
   assertEquals(TorrentSessionState.Ready,f.session.state.value)
   val read=async { f.session.readBackground(subtitled.files[1],0,6) }; runCurrent()
   assertEquals(setOf(2,3),f.backend.background)
   assertEquals(1,f.backend.requests.size) // Nothing went through the playback request path.
   assertEquals(2,f.backend.backgroundRequests.single().second)
   assertEquals(TorrentSessionState.Ready,f.session.state.value)
   f.backend.events.stalled(false)
   assertEquals("only background waiters: still Ready",TorrentSessionState.Ready,f.session.state.value)
   f.backend.events.piece(f.backend.backgroundRequests.last().first,2,piece(2)); runCurrent()
   assertEquals(3,f.backend.backgroundRequests.last().second)
   f.backend.events.piece(f.backend.backgroundRequests.last().first,3,piece(3))
   assertArrayEquals(byteArrayOf(10,11,12,13,14,15),read.await())
   assertEquals(emptySet<Int>(),f.backend.background)
   assertEquals(TorrentSessionState.Ready,f.session.state.value)
  } finally {f.cleanup()}
 }
 @Test fun backgroundReadOfTheSelectedVideoServesTheHash() = runTest {
  val f=Fixture(0)
  try {
   f.backend.events.metadata(subtitled, hash)
   assertEquals(TorrentSessionState.Buffering,f.session.state.value)
   val read=async { f.session.readBackground(subtitled.files[0],6,4) }; runCurrent()
   assertEquals(setOf(1,2),f.backend.background)
   f.backend.events.piece(f.backend.backgroundRequests.last().first,1,piece(1)); runCurrent()
   assertEquals("a background piece is not playback becoming ready",TorrentSessionState.Buffering,f.session.state.value)
   f.backend.events.piece(f.backend.backgroundRequests.last().first,2,piece(2))
   assertArrayEquals(byteArrayOf(6,7,8,9),read.await())
  } finally {f.cleanup()}
 }
 @Test fun backgroundReadValidatesFileRangeSpanAndConcurrency() = runTest {
  val f=Fixture(0)
  try {
   val early=runCatching { f.session.readBackground(subtitled.files[1],0,6) }.exceptionOrNull() as TorrentReadException
   assertEquals(TorrentReadFailure.INVALID_FILE,early.failure)
   val withOthers=TorrentLayout(4,24,subtitled.files+listOf(TorrentFile(2,"Movie/other.mp4",16,4),TorrentFile(3,"Movie/notes.txt",20,4)))
   f.backend.events.metadata(withOthers, hash)
   for (file in listOf(withOthers.files[2],withOthers.files[3],TorrentFile(9,"Movie/movie.en.srt",10,6))) {
    assertEquals(TorrentReadFailure.INVALID_FILE,(runCatching { f.session.readBackground(file,0,4) }.exceptionOrNull() as TorrentReadException).failure)
   }
   for ((start,length) in listOf(0L to 7,-1L to 2,6L to 1,0L to 0,0L to 8*1024*1024+1)) {
    assertEquals(TorrentReadFailure.INVALID_RANGE,(runCatching { f.session.readBackground(withOthers.files[1],start,length) }.exceptionOrNull() as TorrentReadException).failure)
   }
   val one=async { f.session.readBackground(withOthers.files[1],0,6) }
   val two=async { f.session.readBackground(withOthers.files[0],0,4) }; runCurrent()
   val third=runCatching { f.session.readBackground(withOthers.files[0],4,4) }.exceptionOrNull() as TorrentSessionException
   assertEquals(TorrentSessionFailure.LIMIT,third.failure)
   assertTrue("a refused read does not fail the session",f.session.state.value !is TorrentSessionState.Failed)
   one.cancelAndJoin(); two.cancelAndJoin()
  } finally {f.cleanup()}
 }
 @Test fun backgroundSpanIsCappedForTinyPieces() = runTest {
  val f=Fixture(0)
  try {
   val tiny=TorrentLayout(1,3000,listOf(TorrentFile(0,"movie.mp4",0,1000),TorrentFile(1,"movie.srt",1000,2000)))
   f.backend.events.metadata(tiny, hash)
   val refused=runCatching { f.session.readBackground(tiny.files[1],0,2000) }.exceptionOrNull() as TorrentReadException
   assertEquals(TorrentReadFailure.INVALID_RANGE,refused.failure)
   assertTrue(f.backend.backgroundHistory.isEmpty())
  } finally {f.cleanup()}
 }
 @Test fun cancellingTheCallerReleasesItsPiecesAndRequest() = runTest {
  val f=Fixture(0)
  try {
   f.backend.events.metadata(subtitled, hash)
   val read=async { f.session.readBackground(subtitled.files[1],0,6) }; runCurrent()
   val ticket=f.backend.backgroundRequests.single().first
   read.cancelAndJoin()
   assertTrue(ticket in f.backend.cancelled)
   assertEquals(listOf(setOf(2,3),emptySet<Int>()),f.backend.backgroundHistory)
   f.backend.events.piece(ticket,2,piece(2)) // A late native read is discarded.
   assertNotEquals(TorrentSessionState.Failed(TorrentSessionFailure.NATIVE),f.session.state.value)
  } finally {f.cleanup()}
 }
 @Test fun sessionCancelAndFailureSettlePendingBackgroundReads() = runTest {
  val f=Fixture(0)
  try { supervisorScope {
   f.backend.events.metadata(subtitled, hash)
   val read=async { f.session.readBackground(subtitled.files[1],0,6) }; runCurrent()
   f.session.cancel(); runCurrent()
   assertTrue(read.isCancelled)
   val g=Fixture(0)
   try {
    g.backend.events.metadata(subtitled, hash)
    val failing=async { g.session.readBackground(subtitled.files[1],0,6) }; runCurrent()
    g.backend.events.failure(TorrentSessionFailure.NATIVE); runCurrent()
    val error=runCatching { failing.await() }.exceptionOrNull() as TorrentSessionException
    assertEquals(TorrentSessionFailure.NATIVE,error.failure)
   } finally {g.cleanup()}
  }} finally {f.cleanup()}
 }
 @Test fun networkChangeReachesBackendWhileActiveOrPausedButNotAfterCancelOrFailure() = runTest {
  val f=Fixture()
  try {
   f.session.networkChanged(); assertEquals(1,f.backend.networkChanges) // Still finding peers: re-announce matters most.
   f.backend.events.metadata(layout, "0123456789abcdef0123456789abcdef01234567")
   f.session.networkChanged(); assertEquals(2,f.backend.networkChanges)
   f.session.pause(); f.session.networkChanged(); assertEquals(3,f.backend.networkChanges)
   assertEquals(TorrentSessionState.Paused,f.session.state.value) // Best-effort: never a state change.
   f.session.cancel(); f.session.networkChanged(); assertEquals(3,f.backend.networkChanges)
   val g=Fixture()
   try {
    g.backend.events.failure(TorrentSessionFailure.NATIVE); g.session.networkChanged()
    assertEquals(0,g.backend.networkChanges)
   } finally {g.cleanup()}
  } finally {f.cleanup()}
 }
 // 1000 pieces of 1 MiB; a reader's window is its piece plus 8 MiB (PieceReader).
 private val mib = 1 shl 20
 private val movie = TorrentLayout(mib,1000L*mib,listOf(TorrentFile(0,"movie.mkv",0,1000L*mib)))
 @Test fun readAheadOnlyAfterRateAndLinearAdvance() = runTest {
  val f=Fixture()
  try {
   f.backend.events.metadata(movie, hash)
   f.session.prioritize(1,0,8); f.session.prioritize(1,4,12)
   assertTrue("no rate, no read-ahead",f.backend.readAheadHistory.isEmpty())
   f.session.setPlaybackRate(mib.toLong()) // 120 s of 1 MiB/s: 120 pieces
   assertTrue("applied with the next window move",f.backend.readAheadHistory.isEmpty())
   f.session.prioritize(1,5,13)
   assertEquals(14..133,f.backend.readAhead)
   f.session.prioritize(1,6,14)
   assertEquals(15..134,f.backend.readAhead)
   assertEquals("read-ahead never widens a window",mapOf(1L to 6..14),f.backend.ranges)
   f.session.prioritize(1,6,14); assertEquals("unchanged plans are not re-sent",2,f.backend.readAheadHistory.size)
   f.session.setPlaybackRate(0); f.session.prioritize(1,7,15)
   assertNull(f.backend.readAhead)
  } finally {f.cleanup()}
 }
 @Test fun seekToNewReaderClearsReadAhead() = runTest {
  val f=Fixture()
  try {
   f.backend.events.metadata(movie, hash); f.session.setPlaybackRate(mib.toLong())
   f.session.prioritize(1,0,8); f.session.prioritize(1,4,12)
   assertEquals(13..132,f.backend.readAhead)
   // A new reader is the newest, so it is primary at once: a fresh open never inherits read-ahead.
   f.session.prioritize(2,500,508)
   assertNull(f.backend.readAhead)
   // Media3 seeking: the old reader stops, then the new one advances.
   f.session.cancelReader(1); f.session.prioritize(2,503,511)
   assertEquals(listOf(13..132,null),f.backend.readAheadHistory)
   f.session.prioritize(2,504,512)
   assertEquals(513..632,f.backend.readAhead)
  } finally {f.cleanup()}
 }
 @Test fun cancelReaderClearsReadAhead() = runTest {
  val f=Fixture()
  try {
   f.backend.events.metadata(movie, hash); f.session.setPlaybackRate(mib.toLong())
   f.session.prioritize(1,0,8); f.session.prioritize(1,4,12)
   f.session.cancelReader(1)
   assertNull(f.backend.readAhead); assertTrue(f.backend.ranges.isEmpty())
   // A reader that stays (an older one, still linear) gets read-ahead back when the newer one stops.
   f.session.prioritize(3,0,8); f.session.prioritize(3,4,12); f.session.prioritize(4,900,908)
   assertNull(f.backend.readAhead)
   f.session.cancelReader(4)
   assertEquals(13..132,f.backend.readAhead)
  } finally {f.cleanup()}
 }
 // A tick between two backend calls must never see the stopped reader's range beside the windows left.
 @Test fun cancelReaderSendsTheRangeBeforeTheWindows() = runTest {
  val root=Files.createTempDirectory("session-test").toFile()
  val fake=FakeBackend()
  val calls=mutableListOf<String>()
  var windows=emptyMap<Long,IntRange>()
  var sent: IntRange?=null
  val stale=mutableListOf<String>() // Recorded, not thrown: cancelReader ignores backend failures.
  fun check() { sent?.let { r -> if (windows.values.none { it.last+1==r.first }) stale += "$windows with $r" } }
  val backend=object: TorrentBackend by fake {
   override fun prioritize(ranges: Map<Long,IntRange>) { windows=ranges; calls += "windows $ranges"; check() }
   override fun readAhead(range: IntRange?) { sent=range; calls += "range $range"; check() }
  }
  val session=TorrentSession(TorrentSource.magnet("magnet:?xt=urn:btih:opaque",null),TorrentStorage(root){Long.MAX_VALUE},backend).also{it.start()}
  try {
   fake.events.metadata(movie, hash); session.setPlaybackRate(mib.toLong())
   session.prioritize(1,0,8); session.prioritize(1,4,12)
   session.prioritize(3,500,508) // Newest, so primary: no range until it advances.
   session.cancelReader(3) // Reader 1 is primary again.
   assertEquals(13..132,sent)
   calls.clear()
   session.cancelReader(1)
   assertEquals(listOf("range null","windows {}"),calls)
   assertNull(sent); assertTrue(windows.isEmpty())
   assertEquals(emptyList<String>(),stale)
  } finally { session.close(); root.deleteRecursively() }
 }
 @Test fun terminalSessionForwardsNothing() = runTest {
  val f=Fixture()
  try {
   f.backend.events.metadata(movie, hash); f.session.setPlaybackRate(mib.toLong())
   f.session.prioritize(1,0,8); f.session.prioritize(1,4,12)
   f.session.cancel()
   f.session.setPlaybackRate(2L*mib); f.session.cancelReader(1)
   assertEquals(listOf<IntRange?>(13..132),f.backend.readAheadHistory)
   val g=Fixture()
   try {
    g.backend.events.metadata(movie, hash); g.session.setPlaybackRate(mib.toLong())
    g.session.prioritize(1,0,8); g.session.prioritize(1,4,12)
    g.backend.events.failure(TorrentSessionFailure.NATIVE)
    g.session.cancelReader(1)
    assertThrows(TorrentSessionException::class.java) { g.session.prioritize(1,5,13) }
    assertEquals(listOf<IntRange?>(13..132),g.backend.readAheadHistory)
   } finally {g.cleanup()}
  } finally {f.cleanup()}
 }
 // Read-ahead is never part of a window, so the window and deadline limits are exactly as before.
 @Test fun readAheadNeverTriggersLimitFailure() = runTest {
  val f=Fixture()
  try {
   val small=TorrentLayout(mib,100L*mib,listOf(TorrentFile(0,"movie.mkv",0,100L*mib)))
   f.backend.events.metadata(small, hash); f.session.setPlaybackRate(64L*mib) // The largest extent, clipped to the file.
   for (first in 0..99) {
    f.session.prioritize(1,first,minOf(first+8,99))
    assertEquals(mapOf(1L to first..minOf(first+8,99)),f.backend.ranges)
    assertEquals("piece $first",if (first in 4..90) (first+9)..99 else null,f.backend.readAhead)
   }
   assertFalse(f.session.state.value is TorrentSessionState.Failed)
  } finally {f.cleanup()}
 }
 @Test fun lowStorageShrinksReadAheadToNothing() = runTest {
  val f=Fixture()
  try {
   val floor=TorrentStorage.MIN_FREE_BYTES+TorrentStorage.PENDING_WRITE_BYTES
   f.free=floor+20L*mib // Half of the 20 MiB above the floor: ten pieces.
   f.backend.events.metadata(movie, hash); f.session.setPlaybackRate(mib.toLong())
   f.session.prioritize(1,0,8); f.session.prioritize(1,4,12)
   assertEquals(13..22,f.backend.readAhead)
   f.free=floor+mib; f.session.prioritize(1,5,13)
   assertNull(f.backend.readAhead)
   f.free=Long.MAX_VALUE; f.session.prioritize(1,6,14)
   assertEquals(15..134,f.backend.readAhead)
   assertFalse(f.session.state.value is TorrentSessionState.Failed)
  } finally {f.cleanup()}
 }
 @Test fun refusedReadAheadIsRetriedAndNeverTerminal() = runTest {
  val root=Files.createTempDirectory("session-test").toFile()
  val fake=FakeBackend()
  var refuse=true
  val sent=mutableListOf<IntRange?>()
  val backend=object: TorrentBackend by fake { override fun readAhead(range: IntRange?) { if (refuse) error("native"); sent += range } }
  val session=TorrentSession(TorrentSource.magnet("magnet:?xt=urn:btih:opaque",null),TorrentStorage(root){Long.MAX_VALUE},backend).also{it.start()}
  try {
   fake.events.metadata(movie, hash); session.setPlaybackRate(mib.toLong())
   session.prioritize(1,0,8); session.prioritize(1,4,12)
   assertEquals(TorrentSessionState.Buffering,session.state.value)
   refuse=false; session.prioritize(1,5,13)
   assertEquals(listOf<IntRange?>(14..133),sent)
  } finally { session.close(); root.deleteRecursively() }
 }
 @Test fun backendNetworkChangeFailureIsNeverTerminal() = runTest {
  val root=Files.createTempDirectory("session-test").toFile()
  val backend=object: TorrentBackend by FakeBackend() { override fun networkChanged() = error("native") }
  val session=TorrentSession(TorrentSource.magnet("magnet:?xt=urn:btih:opaque",null),TorrentStorage(root){Long.MAX_VALUE},backend).also{it.start()}
  try { session.networkChanged(); assertEquals(TorrentSessionState.FindingPeers,session.state.value) }
  finally { session.close(); root.deleteRecursively() }
 }
}
