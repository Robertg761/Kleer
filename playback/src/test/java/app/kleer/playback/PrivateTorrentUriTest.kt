package app.kleer.playback
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
class PrivateTorrentUriTest {
 private val bound="kleer-torrent://playback/opaque-token"
 @Test fun onlyExactOpaqueUriReachesTorrent() {
  assertEquals(TorrentRoute.TORRENT,torrentRoute(bound,bound))
  for(value in listOf("$bound?x=1","$bound#x","kleer-torrent://playback/other","file:///private","magnet:?xt=secret"))
   assertThrows(IOException::class.java){torrentRoute(value,bound)}
 }
 @Test fun subtitleHttpNeverRoutesToTorrent() {
  for(value in listOf("https://subtitle.invalid/a.vtt","http://subtitle.invalid/a.srt","HTTPS://subtitle.invalid/a.vtt"))
   assertEquals(TorrentRoute.HTTP,torrentRoute(value,bound))
 }
}
