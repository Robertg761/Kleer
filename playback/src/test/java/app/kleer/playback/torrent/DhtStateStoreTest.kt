package app.kleer.playback.torrent
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class DhtStateStoreTest {
 private fun withRoot(test: (File) -> Unit) {
  val root = Files.createTempDirectory("dht-state").toFile()
  try { test(root) } finally { root.deleteRecursively() }
 }
 private fun store(root: File, maxBytes: Int = 64) = DhtStateStore(File(root, "torrent-network/dht-state"), maxBytes)

 @Test fun roundTripsBytes() = withRoot { root ->
  val store = store(root)
  store.save(byteArrayOf(1, 2, 3))
  assertArrayEquals(byteArrayOf(1, 2, 3), store.load())
  store.save(byteArrayOf(4, 5))
  assertArrayEquals(byteArrayOf(4, 5), store(root).load()) // Another instance (the next session) reads it.
 }
 @Test fun missingFileLoadsNull() = withRoot { root ->
  assertNull(store(root).load())
  File(root, "torrent-network/dht-state").mkdirs() // A directory where the file belongs.
  assertNull(store(root).load())
 }
 @Test fun emptyOrOversizeFileLoadsNull() = withRoot { root ->
  val file = File(root, "torrent-network/dht-state").apply { parentFile.mkdirs() }
  file.writeBytes(ByteArray(0))
  assertNull(store(root).load())
  file.writeBytes(ByteArray(65))
  assertNull(store(root).load())
  file.writeBytes(ByteArray(64) { 7 })
  assertArrayEquals(ByteArray(64) { 7 }, store(root).load())
 }
 @Test fun oversizeOrEmptySaveKeepsPreviousState() = withRoot { root ->
  val store = store(root)
  store.save(byteArrayOf(9))
  store.save(ByteArray(65))
  store.save(ByteArray(0))
  assertArrayEquals(byteArrayOf(9), store.load())
 }
 @Test fun symlinkedFileIsNeverReadOrWrittenThrough() = withRoot { root ->
  val outside = Files.createTempDirectory("outside").toFile()
  try {
   val secret = File(outside, "secret").apply { writeBytes(byteArrayOf(42)) }
   val file = File(root, "torrent-network/dht-state").apply { parentFile.mkdirs() }
   Files.createSymbolicLink(file.toPath(), secret.toPath())
   assertNull(store(root).load())
   store(root).save(byteArrayOf(1, 2))
   assertArrayEquals(byteArrayOf(42), secret.readBytes())
   assertFalse(Files.isSymbolicLink(file.toPath())) // The link itself was replaced.
   assertArrayEquals(byteArrayOf(1, 2), store(root).load())
   // A linked directory is refused for both directions.
   val linkedRoot = Files.createTempDirectory("linked").toFile()
   try {
    Files.createSymbolicLink(File(linkedRoot, "torrent-network").toPath(), outside.toPath())
    File(outside, "dht-state").writeBytes(byteArrayOf(5))
    assertNull(store(linkedRoot).load())
    store(linkedRoot).save(byteArrayOf(6))
    assertArrayEquals(byteArrayOf(5), File(outside, "dht-state").readBytes())
   } finally { linkedRoot.deleteRecursively() }
  } finally { outside.deleteRecursively() }
 }
 @Test fun symlinkedTemporaryFileIsNotFollowed() = withRoot { root ->
  val outside = Files.createTempDirectory("outside").toFile()
  try {
   val secret = File(outside, "secret").apply { writeBytes(byteArrayOf(42)) }
   File(root, "torrent-network").mkdirs()
   Files.createSymbolicLink(File(root, "torrent-network/dht-state.tmp").toPath(), secret.toPath())
   store(root).save(byteArrayOf(1))
   assertArrayEquals(byteArrayOf(42), secret.readBytes())
   assertFalse(File(root, "torrent-network/dht-state.tmp").exists()) // The planted link was removed.
   store(root).save(byteArrayOf(2))
   assertArrayEquals(byteArrayOf(2), store(root).load())
  } finally { outside.deleteRecursively() }
 }
 @Test fun successfulSaveLeavesNoTmp() = withRoot { root ->
  store(root).save(byteArrayOf(1, 2, 3))
  assertEquals(listOf("dht-state"), File(root, "torrent-network").list()!!.toList())
 }
 @Test fun unwritableDirectoryDoesNotThrow() = withRoot { root ->
  // A regular file where the directory belongs: creating the directory fails.
  File(root, "torrent-network").writeText("not a directory")
  store(root).save(byteArrayOf(1))
  assertNull(store(root).load())
  // No parent at all (a bare relative name) is refused rather than written to the working directory.
  DhtStateStore(File("dht-state")).save(byteArrayOf(1))
  assertFalse(File("dht-state").exists())
 }
}
