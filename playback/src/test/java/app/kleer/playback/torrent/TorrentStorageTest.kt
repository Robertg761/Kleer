package app.kleer.playback.torrent
import java.nio.file.Files
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class TorrentStorageTest {
 @Test fun freeSpaceIncludesBoundedPendingWrites() {
  val root = Files.createTempDirectory("torrent-storage").toFile()
  try {
   var free = TorrentStorage.MIN_FREE_BYTES + TorrentStorage.PENDING_WRITE_BYTES
   val storage = TorrentStorage(root) { free }
   storage.checkSpace()
   free--
   assertThrows(TorrentSessionException::class.java) { storage.checkSpace() }
   storage.releaseAfterNativeStopped()
  } finally { root.deleteRecursively() }
 }
 @Test fun spareSpaceIsWhatLiesAboveTheFloor() {
  val root = Files.createTempDirectory("torrent-storage").toFile()
  try {
   var free = TorrentStorage.MIN_FREE_BYTES + TorrentStorage.PENDING_WRITE_BYTES + 5
   val storage = TorrentStorage(root) { free }
   assertEquals(5L, storage.checkSpace())
   free -= 5; assertEquals(0L, storage.checkSpace())
   free = Long.MAX_VALUE; assertEquals(Long.MAX_VALUE - TorrentStorage.MIN_FREE_BYTES - TorrentStorage.PENDING_WRITE_BYTES, storage.checkSpace())
   storage.releaseAfterNativeStopped()
  } finally { root.deleteRecursively() }
 }
 @Test fun nativeOwnedFilesCannotBeCleanedAsAbandoned() {
  val root = Files.createTempDirectory("torrent-storage").toFile()
  try {
   val storage = TorrentStorage(root) { Long.MAX_VALUE }
   val data = File(storage.directory, "piece").apply { writeText("owned") }
   TorrentStorage.cleanAbandoned(root)
   assertTrue(data.exists())
   storage.releaseAfterNativeStopped()
   assertFalse(storage.directory.exists())
  } finally { root.deleteRecursively() }
 }
 @Test fun cleanupDoesNotFollowSymlinks() {
  val root = Files.createTempDirectory("torrent-storage").toFile()
  val outside = Files.createTempDirectory("outside").toFile()
  try {
   val data = File(outside,"keep").apply { writeText("outside") }
   val storage = TorrentStorage(root) { Long.MAX_VALUE }
   Files.createSymbolicLink(File(storage.directory,"link").toPath(), outside.toPath())
   storage.releaseAfterNativeStopped()
   assertTrue(data.exists())
  } finally { root.deleteRecursively(); outside.deleteRecursively() }
 }
}
