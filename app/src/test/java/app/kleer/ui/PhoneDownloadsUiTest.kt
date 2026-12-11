package app.kleer.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performSemanticsAction
import app.kleer.features.DownloadPlayer
import app.kleer.features.DownloadRecord
import app.kleer.features.DownloadState
import app.kleer.features.DownloadStore
import app.kleer.features.FeatureRegistry
import app.kleer.features.FeatureStarter
import app.kleer.features.PhoneDownloads
import app.kleer.features.TransferRequest
import app.kleer.features.TransferStatus
import app.kleer.features.Transfers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File

/** The Library's Downloads page on a phone: each state, and a finished download goes to the player entry point. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneDownloadsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var core: app.kleer.core.CoreFacade? = null

    private val folder = java.nio.file.Files.createTempDirectory("downloads").toFile()
    private inner class StandInTransfers(var connected: Boolean = true) : Transfers {
        override fun enqueue(request: TransferRequest) = -1L
        override fun query(ids: Collection<Long>) = mapOf(7L to TransferStatus(DownloadState.Downloading, 600_000_000, 1_500_000_000),
            8L to TransferStatus(DownloadState.Queued, 0, -1))
        override fun remove(id: Long) {}
        override fun files() = setOf("kept-tt1.mkv")
        override fun deleteFile(name: String) {}
        override fun renameFile(from: String, to: String) = true
        override fun freeBytes() = 0L
        override fun fileOf(name: String) = File(folder, name)
        override fun online() = connected
    }

    @Before fun install() { FeatureRegistry.installForTests(null); FeatureStarter.resetForTests() }
    @After fun tearDown() {
        core?.close(); TvShellDriver.forgetSharedPlayer(); FeatureStarter.resetForTests()
        PhoneDownloads.store = null; PhoneDownloads.transfers = null; DownloadPlayer.current = DownloadPlayer.Direct; folder.deleteRecursively()
    }

    private fun settle(ms: Long) {
        var left = ms
        while (left > 0) { compose.mainClock.advanceTimeBy(minOf(50, left)); left -= 50; Thread.sleep(5); ShadowLooper.idleMainLooper() }
    }
    private fun tap(text: String) {
        compose.onAllNodes(hasText(text) or hasContentDescription(text)).onFirst().performSemanticsAction(SemanticsActions.OnClick); settle(1_500)
    }
    private fun showing(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private lateinit var store: DownloadStore
    private val transfers = StandInTransfers()
    private var player: app.kleer.playback.PlaybackController? = null

    /** The phone shell with four downloads (one of each state), on the Downloads page. */
    private fun toDownloads() {
        File(folder, "kept-tt1.mkv").writeBytes(ByteArray(1024))
        val standIn = TvShellDriver.standInCore().also { core = it }
        compose.mainClock.autoAdvance = false
        compose.setContent { KleerTheme(false) { PhoneShell(standIn, null, {}) } }
        settle(2_000)
        // After the shell's own start, so the stand-in transfers are the ones in use.
        var saved: String? = null
        store = DownloadStore({ saved }, { saved = it })
        listOf(
            DownloadRecord("tt4", "movie", "tt4", "tt4", "Failed Film", null, null, "tt4.mkv", -1, DownloadState.Failed, reason = "The source's link expired"),
            DownloadRecord("tt3/e1", "series", "tt3", "e1", "A Series", "S1 E1 · Pilot", null, "tt3.mkv", 8, DownloadState.Queued),
            DownloadRecord("tt2", "movie", "tt2", "tt2", "Running Film", null, null, "tt2.mkv", 7, DownloadState.Downloading),
            DownloadRecord("tt1", "movie", "tt1", "tt1", "Finished Film", null, null, "kept-tt1.mkv", -1, DownloadState.Done, 2_100_000_000, 2_100_000_000),
        ).forEach(store::put)
        PhoneDownloads.transfers = transfers; PhoneDownloads.store = store
        tap("Library")
        assertTrue("the Downloads button shows on a phone", showing("Downloads"))
        tap("Downloads")
        settle(1_500)
    }

    @Test fun theDownloadsPageListsEachStateAndPlaysAFinishedFile() {
        toDownloads()
        assertTrue(showing("Ready offline · 2.1 GB"))
        assertTrue(showing("Downloading · 40% · 1.5 GB"))
        assertTrue(showing("A Series · S1 E1 · Pilot"))
        assertTrue(showing("Failed · The source's link expired"))
        assertTrue(showing("used on this phone"))
        shot("phone-downloads")
        var played: app.kleer.playback.DirectSource? = null
        DownloadPlayer.current = DownloadPlayer { _, source -> played = source }
        tap("Finished Film")
        // The file on this phone, as a local source: nothing is fetched to play it.
        assertEquals(android.net.Uri.fromFile(File(folder, "kept-tt1.mkv")).toString(), played?.uri)
        assertTrue(played!!.local)
        assertEquals("Finished Film", played!!.title)
        assertEquals(0L, played!!.resumeMs)
        // Final review: the viewing log counts it as the film it is.
        assertEquals(app.kleer.playback.NowPlaying("movie", "tt1", "tt1"), played!!.catalog)
    }

    /** The real path: the player opens over the page with the file, and Back returns to Downloads. */
    @Test fun aFinishedDownloadPlaysInKleersPlayerAndBackReturnsToDownloads() {
        DownloadPlayer.current = DownloadPlayer { env, source -> player = env.playback; DownloadPlayer.Direct.play(env, source) }
        toDownloads()
        transfers.connected = false  // offline: watching a finished download needs no connection
        tap("Finished Film")
        settle(1_500)
        val playing = requireNotNull(player?.directSource?.value)
        assertTrue(playing.local)
        assertTrue("the Downloads page is under the player", !showing("used on this phone"))
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        settle(2_000)
        assertTrue(showing("used on this phone"))
        assertEquals(null, player?.directSource?.value)
    }

    @Test fun aDownloadLeftPartWayResumesThereAndOneWatchedToTheEndSaysSo() {
        var played: app.kleer.playback.DirectSource? = null
        DownloadPlayer.current = DownloadPlayer { _, source -> played = source }
        toDownloads()
        tap("Finished Film")
        played!!.onProgress(app.kleer.playback.DirectProgress(played!!.stableId, 754_000, 6_000_000, ended = false))
        settle(1_500)
        assertTrue(showing("Ready offline · 2.1 GB · Resumes at 12:34"))
        shot("phone-downloads-resume")
        tap("Finished Film")
        assertEquals(754_000L, played!!.resumeMs)
        played!!.onProgress(app.kleer.playback.DirectProgress(played!!.stableId, 5_990_000, 6_000_000, ended = true))
        settle(1_500)
        assertTrue(showing("Ready offline · 2.1 GB · Watched"))
        tap("Finished Film")
        assertEquals(0L, played!!.resumeMs)
    }

    @Test fun aFileThatIsGoneIsNotPlayedAndCanBeDownloadedAgainOrRemoved() {
        var played: app.kleer.playback.DirectSource? = null
        DownloadPlayer.current = DownloadPlayer { _, source -> played = source }
        toDownloads()
        File(folder, "kept-tt1.mkv").delete()
        tap("Finished Film")
        assertEquals(null, played)
        assertTrue(showing("This download is no longer on the phone"))
        settle(1_500)
        assertTrue(showing("Failed · The file is no longer on the phone"))
        assertEquals(DownloadState.Failed, store.get("tt1")!!.state)
    }

    @Test fun retryWithoutAConnectionSaysSoAndChangesNothing() {
        toDownloads()
        transfers.connected = false
        tap("Failed Film")
        settle(1_000)
        assertTrue(showing("No connection"))
        assertEquals(DownloadState.Failed, store.get("tt4")!!.state)
    }

    @Test fun removingAFinishedDownloadDeletesItsFile() {
        toDownloads()
        val removed = mutableListOf<String>()
        PhoneDownloads.transfers = object : Transfers by transfers {
            override fun deleteFile(name: String) { removed += name; File(folder, name).delete() }
        }
        // Newest first: the finished film (added last) is the top row, so its button is the first "Remove download".
        compose.onAllNodes(hasText("Remove download"))[0].performSemanticsAction(SemanticsActions.OnClick)
        settle(1_500)
        assertEquals(listOf("kept-tt1.mkv"), removed)
        assertEquals(null, store.get("tt1"))
        assertTrue(!File(folder, "kept-tt1.mkv").exists())
    }

    private fun shot(name: String) {
        val dir = System.getProperty("kleer.shots") ?: return
        settle(300)
        val window = compose.activity.window
        val bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
        var result = -1
        compose.runOnUiThread { android.view.PixelCopy.request(window, bitmap, { result = it }, android.os.Handler(android.os.Looper.getMainLooper())) }
        val deadline = System.currentTimeMillis() + 5_000
        while (result == -1 && System.currentTimeMillis() < deadline) settle(50)
        File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
