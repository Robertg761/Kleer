package app.kleer.playback
import app.kleer.playback.torrent.*
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
class TorrentFailureMappingTest {
 @Test fun nestedNativeFailureRetainsTypedRecoveryCategory() {
  for((native,expected) in listOf(TorrentSessionFailure.STORAGE to PlaybackFailure.TORRENT_STORAGE,
      TorrentSessionFailure.INVALID_FILE to PlaybackFailure.TORRENT_FILE,
      TorrentSessionFailure.NATIVE to PlaybackFailure.TORRENT_NATIVE,
      TorrentSessionFailure.RELEASE to PlaybackFailure.TORRENT_RELEASE))
   assertEquals(expected,torrentFailure(IOException("loader",TorrentSessionException(native))))
  assertNull(torrentFailure(IOException("ordinary HTTP failure")))
 }
}
