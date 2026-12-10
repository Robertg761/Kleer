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

    private class StandInTransfers : Transfers {
        override fun enqueue(request: TransferRequest) = -1L
        override fun query(ids: Collection<Long>) = mapOf(7L to TransferStatus(DownloadState.Downloading, 600_000_000, 1_500_000_000),
            8L to TransferStatus(DownloadState.Queued, 0, -1))
        override fun remove(id: Long) {}
        override fun files() = setOf("kept-tt1.mkv")
        override fun deleteFile(name: String) {}
        override fun renameFile(from: String, to: String) = true
        override fun freeBytes() = 0L
        override fun fileOf(name: String) = File("/downloads/$name")
    }

    @Before fun install() { FeatureRegistry.installForTests(null); FeatureStarter.resetForTests() }
    @After fun tearDown() {
        core?.close(); TvShellDriver.forgetSharedPlayer(); FeatureStarter.resetForTests()
        PhoneDownloads.store = null; PhoneDownloads.transfers = null; DownloadPlayer.current = DownloadPlayer { _, _, _ -> false }
    }

    private fun settle(ms: Long) {
        var left = ms
        while (left > 0) { compose.mainClock.advanceTimeBy(minOf(50, left)); left -= 50; Thread.sleep(5); ShadowLooper.idleMainLooper() }
    }
    private fun tap(text: String) {
        compose.onAllNodes(hasText(text) or hasContentDescription(text)).onFirst().performSemanticsAction(SemanticsActions.OnClick); settle(1_500)
    }
    private fun showing(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    @Test fun theDownloadsPageListsEachStateAndPlaysAFinishedFile() {
        val standIn = TvShellDriver.standInCore().also { core = it }
        compose.mainClock.autoAdvance = false
        compose.setContent { KleerTheme(false) { PhoneShell(standIn, null, {}) } }
        settle(2_000)
        // After the shell's own start, so the stand-in transfers are the ones in use.
        var saved: String? = null
        val store = DownloadStore({ saved }, { saved = it })
        listOf(
            DownloadRecord("tt4", "movie", "tt4", "tt4", "Failed Film", null, null, "tt4.mkv", -1, DownloadState.Failed, reason = "The source's link expired"),
            DownloadRecord("tt3/e1", "series", "tt3", "e1", "A Series", "S1 E1 · Pilot", null, "tt3.mkv", 8, DownloadState.Queued),
            DownloadRecord("tt2", "movie", "tt2", "tt2", "Running Film", null, null, "tt2.mkv", 7, DownloadState.Downloading),
            DownloadRecord("tt1", "movie", "tt1", "tt1", "Finished Film", null, null, "kept-tt1.mkv", -1, DownloadState.Done, 2_100_000_000, 2_100_000_000),
        ).forEach(store::put)
        PhoneDownloads.transfers = StandInTransfers(); PhoneDownloads.store = store
        tap("Library")
        assertTrue("the Downloads button shows on a phone", showing("Downloads"))
        tap("Downloads")
        settle(1_500)
        assertTrue(showing("Ready offline · 2.1 GB"))
        assertTrue(showing("Downloading · 40% · 1.5 GB"))
        assertTrue(showing("A Series · S1 E1 · Pilot"))
        assertTrue(showing("Failed · The source's link expired"))
        assertTrue(showing("used on this phone"))
        shot()
        var played: String? = null
        DownloadPlayer.current = DownloadPlayer { _, record, file -> played = record.key + "@" + file.name; true }
        tap("Finished Film")
        assertEquals("tt1@kept-tt1.mkv", played)
    }

    private fun shot() {
        val dir = System.getProperty("kleer.shots") ?: return
        settle(300)
        val window = compose.activity.window
        val bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
        var result = -1
        compose.runOnUiThread { android.view.PixelCopy.request(window, bitmap, { result = it }, android.os.Handler(android.os.Looper.getMainLooper())) }
        val deadline = System.currentTimeMillis() + 5_000
        while (result == -1 && System.currentTimeMillis() < deadline) settle(50)
        File(dir).mkdirs()
        File(dir, "phone-downloads.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
