package app.kleer.ui

import android.graphics.Bitmap
import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import app.kleer.features.FeatureRegistry
import app.kleer.features.FeatureStarter
import app.kleer.features.RealDebridApi
import app.kleer.features.RealDebridKeys
import app.kleer.features.RealDebridLibrary
import app.kleer.features.RealDebridPlayer
import app.kleer.features.RealDebridTransport
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** "Your Real-Debrid files" with a remote, against a stand-in Real-Debrid. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvRealDebridTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val tv = TvShellDriver(compose)
    private val key = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789abcdefghijklmnop" // made up
    private val calls = mutableListOf<String>()
    private val played = mutableListOf<String>()
    private var status = 200

    private val standIn = RealDebridTransport { method, url, token, form ->
        assertEquals(key, token)
        calls += "$method ${url.removePrefix(RealDebridApi.BASE)}"
        if (status != 200) return@RealDebridTransport status to """{"error":"bad_token","error_code":8}"""
        200 to when {
            url.contains("torrents/info/AAA") -> """{"id":"AAA","filename":"Show.S01.1080p","files":[
                {"id":1,"path":"/Show.S01E10.1080p.mkv","bytes":1500000000,"selected":1},
                {"id":2,"path":"/Show.S01E02.1080p.mkv","bytes":1400000000,"selected":1}],
                "links":["https://real-debrid.com/d/ten","https://real-debrid.com/d/two"]}"""
            url.contains("torrents") -> """[{"id":"AAA","filename":"Show.S01.1080p.WEB-DL","bytes":2900000000,"status":"downloaded","added":"2026-12-01T10:00:00.000Z"}]"""
            url.contains("unrestrict/link") -> """{"id":"X","filename":"Show.S01E${if (form["link"]!!.endsWith("two")) "02" else "10"}.1080p.mkv","filesize":1,"link":"${form["link"]}","host":"real-debrid.com","download":"https://dl.example.org/${form["link"]!!.substringAfterLast('/')}.mkv","streamable":1}"""
            else -> "[]"
        }
    }

    @Before fun install() {
        FeatureRegistry.installForTests(null); FeatureStarter.resetForTests()
        RealDebridLibrary.shared = RealDebridLibrary({ RealDebridApi(it, standIn) }, Dispatchers.Unconfined)
        RealDebridPlayer.current = RealDebridPlayer { _, source -> played += source.uri }
    }
    @After fun tearDown() {
        tv.close(); FeatureStarter.resetForTests(); RealDebridKeys.forTests = null; RealDebridKeys.known = false
        RealDebridLibrary.shared = RealDebridLibrary(); RealDebridPlayer.current = RealDebridPlayer.Direct
    }

    private fun toLibraryChips() {
        tv.start(TvShellDriver.standInCore())
        tv.press(KEYCODE_DPAD_LEFT, 800)
        repeat(2) { tv.press(KEYCODE_DPAD_DOWN, 500) }
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        tv.awaitFocus("All", 200)
    }

    @Test fun withoutAKeyThereIsNoSection() {
        RealDebridKeys.forTests = { null }
        toLibraryChips()
        tv.settle(1_000)
        assertTrue(compose.onAllNodesWithText("Real-Debrid").fetchSemanticsNodes().isEmpty())
        assertTrue(calls.isEmpty())
        // Phone downloads never show on a TV.
        assertTrue(compose.onAllNodesWithText("Downloads").fetchSemanticsNodes().isEmpty())
    }

    @Test fun listOpenAPackPlayAFileAndBackReturnsToTheSameRow() {
        RealDebridKeys.forTests = { key }
        toLibraryChips()
        var presses = 0
        while (tv.focused() != "Real-Debrid" && presses++ < 10) tv.press(KEYCODE_DPAD_RIGHT, 400)
        assertEquals("Real-Debrid", tv.focused())
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Show Season 1", substring = true).fetchSemanticsNodes().isNotEmpty() }
        presses = 0
        while (!tv.focused().contains("Show Season 1") && presses++ < 5) tv.press(KEYCODE_DPAD_DOWN, 400)
        assertTrue(tv.focused(), tv.focused().contains("Show Season 1"))
        shot("real-debrid-list")
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Show S01E02", substring = true).fetchSemanticsNodes().isNotEmpty() }
        presses = 0
        while (!tv.focused().contains("S01E02") && presses++ < 5) tv.press(KEYCODE_DPAD_DOWN, 400)
        assertTrue(tv.focused(), tv.focused().contains("Show S01E02"))  // natural order: E02 before E10
        shot("real-debrid-pack")
        // Nothing was unrestricted ahead of time.
        assertTrue(calls.none { it.contains("unrestrict") })
        tv.press(KEYCODE_DPAD_CENTER, 1_500)
        assertEquals(listOf("https://dl.example.org/two.mkv"), played)
        tv.press(KEYCODE_BACK, 2_000)
        tv.awaitFocusWhere { it.contains("Show Season 1") }
        tv.press(KEYCODE_BACK, 2_000)
        tv.awaitFocus("Real-Debrid", 200)
    }

    @Test fun choosingAFilePlaysItInKleersPlayerAndBackReturnsToTheFile() {
        RealDebridKeys.forTests = { key }
        var player: app.kleer.playback.PlaybackController? = null
        RealDebridPlayer.current = RealDebridPlayer { env, source -> player = env.playback; RealDebridPlayer.Direct.play(env, source) }
        toLibraryChips()
        var presses = 0
        while (tv.focused() != "Real-Debrid" && presses++ < 10) tv.press(KEYCODE_DPAD_RIGHT, 400)
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Show Season 1", substring = true).fetchSemanticsNodes().isNotEmpty() }
        presses = 0
        while (!tv.focused().contains("Show Season 1") && presses++ < 5) tv.press(KEYCODE_DPAD_DOWN, 400)
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Show S01E02", substring = true).fetchSemanticsNodes().isNotEmpty() }
        presses = 0
        while (!tv.focused().contains("S01E02") && presses++ < 5) tv.press(KEYCODE_DPAD_DOWN, 400)
        tv.press(KEYCODE_DPAD_CENTER, 2_500)
        // The player shows over the page: the file list is gone, and the player holds the direct source.
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Show S01E10", substring = true).fetchSemanticsNodes().isEmpty() }
        assertEquals("Show S01E02", player?.directSource?.value?.title)
        tv.press(KEYCODE_BACK, 2_500)
        tv.awaitFocusWhere { it.contains("Show S01E02") }
        assertEquals(null, player?.directSource?.value)
    }

    /** Where the player left a file comes back on its row and as the place the next play starts from. */
    @Test fun aFileLeftPartWayResumesThereAndItsRowSaysSo() {
        RealDebridKeys.forTests = { key }
        var player: app.kleer.playback.PlaybackController? = null
        RealDebridPlayer.current = RealDebridPlayer { env, source -> player = env.playback; RealDebridPlayer.Direct.play(env, source) }
        toLibraryChips()
        var presses = 0
        while (tv.focused() != "Real-Debrid" && presses++ < 10) tv.press(KEYCODE_DPAD_RIGHT, 400)
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Show Season 1", substring = true).fetchSemanticsNodes().isNotEmpty() }
        presses = 0
        while (!tv.focused().contains("Show Season 1") && presses++ < 5) tv.press(KEYCODE_DPAD_DOWN, 400)
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Show S01E02", substring = true).fetchSemanticsNodes().isNotEmpty() }
        presses = 0
        while (!tv.focused().contains("S01E02") && presses++ < 5) tv.press(KEYCODE_DPAD_DOWN, 400)
        tv.press(KEYCODE_DPAD_CENTER, 2_500)
        val first = requireNotNull(player?.directSource?.value)
        assertEquals(0L, first.resumeMs)
        // The player tells the page where the file is (as it does on pause, seek and every few seconds).
        first.onProgress(app.kleer.playback.DirectProgress(first.stableId, 754_000, 2_400_000, ended = false))
        tv.press(KEYCODE_BACK, 2_500)
        tv.awaitFocusWhere { it.contains("Show S01E02") }
        assertTrue(tv.focused(), tv.focused().contains("Resumes at 12:34"))
        shot("real-debrid-resume")
        tv.press(KEYCODE_DPAD_CENTER, 2_500)
        val again = requireNotNull(player?.directSource?.value)
        assertEquals(754_000L, again.resumeMs)
        assertEquals(first.stableId, again.stableId)
        // Played to the end: the row says Watched, and the next play starts at the beginning.
        again.onProgress(app.kleer.playback.DirectProgress(again.stableId, 2_390_000, 2_400_000, ended = true))
        tv.press(KEYCODE_BACK, 2_500)
        tv.awaitFocusWhere { it.contains("Show S01E02") }
        assertTrue(tv.focused(), tv.focused().contains("Watched"))
        tv.press(KEYCODE_DPAD_CENTER, 2_500)
        assertEquals(0L, player?.directSource?.value?.resumeMs)
        tv.press(KEYCODE_BACK, 2_500)
    }

    @Test fun aRejectedKeySaysSo() {
        RealDebridKeys.forTests = { key }
        status = 401
        toLibraryChips()
        var presses = 0
        while (tv.focused() != "Real-Debrid" && presses++ < 10) tv.press(KEYCODE_DPAD_RIGHT, 400)
        tv.press(KEYCODE_DPAD_CENTER, 2_000)
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Real-Debrid did not accept the key").fetchSemanticsNodes().isNotEmpty() }
        shot("real-debrid-bad-key")
    }

    private fun shot(name: String) {
        val dir = System.getProperty("kleer.shots") ?: return
        tv.settle(300)
        val window = compose.activity.window
        val bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
        var result = -1
        compose.runOnUiThread { android.view.PixelCopy.request(window, bitmap, { result = it }, android.os.Handler(android.os.Looper.getMainLooper())) }
        val deadline = System.currentTimeMillis() + 5_000
        while (result == -1 && System.currentTimeMillis() < deadline) tv.settle(50)
        File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
