package app.kleer.playback
import android.net.Uri
import androidx.media3.datasource.*
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.kleer.playback.torrent.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class PrivateTorrentDataSourceTest {
 @Test fun subtitleHttpUsesNetworkWithNoTorrentReadsAndWrongPrivateUriFails() {
  val server=MockWebServer(); server.start()
  var reads=0;var priorities=0
  val source=object:VerifiedPieceSource {
   override suspend fun readVerifiedPiece(readerId:Long,index:Int):ByteArray {reads++;return byteArrayOf(1,2,3,4)}
   override fun prioritize(readerId:Long,firstPiece:Int,lastPiece:Int){priorities++}
   override fun cancelReader(readerId:Long){}
  }
  val file=TorrentFile(0,"small.mp4",0,4); val layout=TorrentLayout(4,4,listOf(file))
  val privateUri=Uri.parse("kleer-torrent://playback/opaque-token")
  val factory=PrivateTorrentDataSource.Factory(privateUri,TorrentDataSource.Factory(layout,file,source),OkHttpDataSource.Factory(OkHttpClient()))
  val data=factory.createDataSource()
  try {
   server.enqueue(MockResponse().setBody("WEBVTT"))
   assertEquals(6L,data.open(DataSpec(Uri.parse(server.url("/subtitle.vtt").toString()))))
   val subtitle=ByteArray(6);assertEquals(6,data.read(subtitle,0,6));assertEquals("WEBVTT",String(subtitle));data.close()
   assertEquals(0,reads);assertEquals(0,priorities)
   assertThrows(IOException::class.java){data.open(DataSpec(Uri.parse("kleer-torrent://playback/another")))}
   assertEquals(0,reads);assertEquals(0,priorities)
   assertEquals(4L,data.open(DataSpec(privateUri)));val bytes=ByteArray(4);assertEquals(4,data.read(bytes,0,4));assertArrayEquals(byteArrayOf(1,2,3,4),bytes)
   assertEquals(1,reads)
  } finally {data.close();server.shutdown()}
 }
}
