package app.kleer.playback.torrent
import org.junit.Assert.*
import org.junit.Test

class SwarmHintCacheTest {
 private fun hash(n: Int) = n.toString(16).padStart(40, '0')

 @Test fun evictsLeastRecentlyUsedBeyondMaxEntries() {
  val cache = SwarmHintCache<String>(maxEntries = 3)
  (1..4).forEach { cache.putMetadata(hash(it), "m$it") }
  assertNull(cache.metadata(hash(1)))
  assertEquals(listOf("m2", "m3", "m4"), (2..4).map { cache.metadata(hash(it)) })
  // Peers alone also take a slot: the oldest entry goes with its metadata.
  cache.putPeers(hash(5), listOf(Endpoint("1.2.3.4", 1)))
  assertNull(cache.metadata(hash(2)))
 }
 @Test fun getRefreshesRecency() {
  val cache = SwarmHintCache<String>(maxEntries = 2)
  cache.putMetadata(hash(1), "a"); cache.putMetadata(hash(2), "b")
  assertEquals("a", cache.metadata(hash(1)))
  cache.putMetadata(hash(3), "c")
  assertEquals("a", cache.metadata(hash(1)))
  assertNull(cache.metadata(hash(2)))
 }
 @Test fun rejectsNonHexOrWrongLengthKeys() {
  val cache = SwarmHintCache<String>()
  listOf("", "abc", hash(1) + "0", hash(1).dropLast(1), "g".repeat(40), "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567", " " + hash(1).drop(1)).forEach { key ->
   cache.putMetadata(key, "x"); cache.putPeers(key, listOf(Endpoint("1.2.3.4", 1)))
   assertNull(key, cache.metadata(key)); assertTrue(key, cache.peers(key).isEmpty())
  }
  cache.putMetadata(hash(1), "kept")
  listOf("a", "b", "c").forEach { cache.putMetadata(it.repeat(41), "x") } // Never evicts a real entry.
  assertEquals("kept", cache.metadata(hash(1)))
 }
 @Test fun keysAreCaseInsensitive() {
  val cache = SwarmHintCache<String>()
  val upper = "ABCDEF0123456789ABCDEF0123456789ABCDEF01"
  cache.putMetadata(upper, "m")
  assertEquals("m", cache.metadata(upper.lowercase()))
  cache.putPeers(upper.lowercase(), listOf(Endpoint("1.2.3.4", 1)))
  assertEquals(listOf(Endpoint("1.2.3.4", 1)), cache.peers(upper))
  // A different info-hash never sees another torrent's hints.
  assertNull(cache.metadata(upper.dropLast(1) + "2"))
  assertTrue(cache.peers(upper.dropLast(1) + "2").isEmpty())
 }
 @Test fun peersAreDedupedAndCapped() {
  val cache = SwarmHintCache<String>(maxPeers = 3)
  val a = Endpoint("1.1.1.1", 1); val b = Endpoint("2.2.2.2", 2); val c = Endpoint("::1", 3); val d = Endpoint("4.4.4.4", 4)
  cache.putPeers(hash(1), listOf(a, b, a, c, d))
  assertEquals(listOf(a, b, c), cache.peers(hash(1)))
  cache.putPeers(hash(1), emptyList()) // Paused or offline: the earlier peers stay useful.
  assertEquals(listOf(a, b, c), cache.peers(hash(1)))
  cache.putPeers(hash(1), listOf(d))
  assertEquals(listOf(d), cache.peers(hash(1)))
  cache.putMetadata(hash(1), "m")
  assertEquals(listOf(d), cache.peers(hash(1))) // Metadata and peers are kept independently.
 }
 @Test fun removeDropsEntry() {
  val cache = SwarmHintCache<String>()
  cache.putMetadata(hash(1), "m"); cache.putPeers(hash(1), listOf(Endpoint("1.2.3.4", 1)))
  cache.remove(hash(1).uppercase())
  assertNull(cache.metadata(hash(1)))
  assertTrue(cache.peers(hash(1)).isEmpty())
  cache.remove("not a hash")
 }
 @Test fun parseEndpointAcceptsPeerInfoFormats() {
  assertEquals(Endpoint("1.2.3.4", 6881), parseEndpoint("1.2.3.4:6881"))
  assertEquals(Endpoint("1.2.3.4", 6881), parseEndpoint("tcp://1.2.3.4:6881"))
  assertEquals(Endpoint("2001:db8::1", 6881), parseEndpoint("[2001:db8::1]:6881"))
  assertEquals(Endpoint("2001:db8::1", 65535), parseEndpoint("tcp://[2001:db8::1]:65535"))
  assertEquals(Endpoint("::ffff:1.2.3.4", 1), parseEndpoint("tcp://[::ffff:1.2.3.4]:1"))
 }
 @Test fun peerHintsKeepOnlyEstablishedOutgoingBitTorrentPeersPayloadFirst() {
  fun peer(ip: String, established: Boolean = true, outgoing: Boolean = true, bittorrent: Boolean = true, down: Int = 0, total: Long = 0) =
   PeerConnection(ip, established, outgoing, bittorrent, down, total)
  val hints = peerHints(listOf(
   peer("tcp://1.1.1.1:6881"),
   peer("tcp://2.2.2.2:443", bittorrent = false, down = 900_000), // A web or HTTP seed: an HTTPS server, not a peer.
   peer("tcp://3.3.3.3:51234", outgoing = false, down = 500_000), // Inbound: an ephemeral source port.
   peer("tcp://4.4.4.4:6881", established = false), // Still connecting or in its handshake.
   peer("tcp://[2001:db8::5]:6881", total = 10),
   peer("tcp://6.6.6.6:6881", down = 1),
   peer("garbage", down = 5)))
  assertEquals(listOf(Endpoint("6.6.6.6", 6881), Endpoint("2001:db8::5", 6881), Endpoint("1.1.1.1", 6881)), hints)
  assertTrue(peerHints(emptyList()).isEmpty())
 }
 @Test fun parseEndpointRejectsGarbage() {
  listOf("1.2.3.4", "1.2.3.4:", "1.2.3.4:0", "1.2.3.4:70000", "1.2.3.4:-1", "1.2.3.4:+80", "1.2.3.4:123456",
   "[2001:db8::1]", "[2001:db8::1]:0", "2001:db8::1:6881", "[]:6881", "[1.2.3.4]:6881", ":6881", "host.example:6881",
   "[fe80::1%wlan0]:6881", "udp://1.2.3.4:6881", "", "garbage", "1.2.3.4:6881\n").forEach { assertNull(it, parseEndpoint(it)) }
 }
}
