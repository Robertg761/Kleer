package app.kleer.playback.torrent
import app.kleer.core.StreamDescriptor
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
class TorrentSourceTest {
 @Test fun preservesOpaqueDescriptorValues() {
  val descriptor = StreamDescriptor("private addon",Json.parseToJsonElement("""{"infoHash":"ABCdef123","fileIdx":2,"sources":["tracker:https://private.invalid/a?secret=1","dht:opaque"]}""").jsonObject)
  val source = TorrentSource.fromDescriptor(descriptor) as TorrentSource.InfoHash
  assertEquals("ABCdef123",source.infoHash); assertEquals(2,source.fileIndex)
  assertEquals(listOf("tracker:https://private.invalid/a?secret=1","dht:opaque"),source.sources)
  assertFalse(source.toString().contains("private.invalid")); assertFalse(source.toString().contains("ABCdef"))
 }
 @Test fun malformedExplicitIndexIsNotSilentlyIgnored() {
  for (idx in listOf("-1","1.5","\"x\"","2147483648")) {
   val descriptor = StreamDescriptor("secret",Json.parseToJsonElement("""{"infoHash":"opaque","fileIdx":$idx}""").jsonObject)
   val error = assertThrows(TorrentSessionException::class.java) { TorrentSource.fromDescriptor(descriptor) }
   assertEquals(TorrentSessionFailure.INVALID_SOURCE,error.failure)
   assertFalse(error.toString().contains("opaque")); assertNull(error.cause)
  }
 }
 @Test fun importedMetadataIsDefensivelyOwned() {
  val bytes = byteArrayOf(1,2,3)
  val source = TorrentSource.localTorrent(bytes,1) as TorrentSource.LocalTorrent
  bytes[0]=9
  assertArrayEquals(byteArrayOf(1,2,3),source.bytes())
  source.bytes()[0]=8
  assertArrayEquals(byteArrayOf(1,2,3),source.bytes())
 }
 @Test fun typedAnnounceFallbackPreservesTrackerValues() {
  val stream = StreamDescriptor("secret",Json.parseToJsonElement("""{"infoHash":"opaque","announce":["https://private.invalid/a?key=secret","udp://private.invalid:42"]}""").jsonObject)
  val source = TorrentSource.fromDescriptor(stream) as TorrentSource.InfoHash
  assertEquals(listOf("https://private.invalid/a?key=secret","udp://private.invalid:42"),source.sources)
 }
 @Test fun magnetUrlTakesPrecedenceOverCompositeHash() {
  val stream=StreamDescriptor("secret",Json.parseToJsonElement("""{"url":"magnet:?xt=urn:btih:chosen","infoHash":"other"}""").jsonObject)
  assertEquals("magnet:?xt=urn:btih:chosen",(TorrentSource.fromDescriptor(stream) as TorrentSource.Magnet).uri)
 }
 @Test fun directUrlCompositeIsNotReinterpretedAsTorrent() {
  val stream=StreamDescriptor("secret",Json.parseToJsonElement("""{"url":"https://media.invalid/file.mp4","infoHash":"other"}""").jsonObject)
  assertThrows(TorrentSessionException::class.java) { TorrentSource.fromDescriptor(stream) }
 }
 @Test fun invalidOptionalUrlsPreserveOpaqueTorrentFallback() {
  for (url in listOf("", "relative/movie.mp4", "https://", "http://[invalid")) {
   val payload = buildJsonObject {
    put("url",url); put("infoHash","0123456789012345678901234567890123456789"); put("fileIdx",2)
    putJsonArray("sources") { add("tracker:https://private.invalid/a?key=secret") }
   }
   val source = TorrentSource.fromDescriptor(StreamDescriptor("addon",payload)) as TorrentSource.InfoHash
   assertEquals("0123456789012345678901234567890123456789",source.infoHash)
   assertEquals(2,source.fileIndex)
   assertEquals(listOf("tracker:https://private.invalid/a?key=secret"),source.sources)
  }
 }
 @Test fun unsupportedAbsoluteUrlStillPrecedesTorrentFallback() {
  for (url in listOf("ftp://example.test/movie.mp4", "custom:opaque", " ftp://example.test/movie.mp4 ", "\u0001custom:opaque\u001f", "f\ttp://example.test/movie.mp4", "h\tttp://example.test/movie.mp4")) {
   val payload = buildJsonObject { put("url",url); put("infoHash","0123456789012345678901234567890123456789") }
   assertThrows(TorrentSessionException::class.java) { TorrentSource.fromDescriptor(StreamDescriptor("addon",payload)) }
  }
 }
}
