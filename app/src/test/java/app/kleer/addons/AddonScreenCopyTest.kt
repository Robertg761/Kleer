package app.kleer.addons

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.kleer.core.AddonInfo
import app.kleer.core.CoreCommandResult
import app.kleer.core.CoreSnapshot
import app.kleer.ui.KleerTheme
import app.kleer.ui.QrCode
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The Addons screen as a phone shows it: short visible button labels with the addon's name kept for TalkBack (#21),
 * row actions that carry words on touch (#19), one name for the setup link that can be shown to check a paste and
 * honest result banners (#22), and QR codes on a white plate (#29).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AddonScreenCopyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val provider = AddonInfo("opaque-key", "fixture", "Provider", listOf("movie"), emptyList(),
        supportsConfiguration = true, localLabel = "Living room")

    private fun render(controller: AddonController = AddonController { null }, addons: List<AddonInfo> = listOf(provider),
        television: Boolean = false) {
        compose.setContent {
            KleerAddonTheme(television) {
                AddonContent(CoreSnapshot(addons = addons), controller, television, { CoreCommandResult.Success }, { null })
            }
        }
    }

    @Test fun installedListOpensBeforeSetup() {
        render()
        compose.onNodeWithTag("addon-manifest-input").assertDoesNotExist()
        compose.onNodeWithText("Add addon").performClick()
        scrollTo(hasTestTag("addon-manifest-input")).assertExists()
    }

    private fun scrollTo(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(matcher)
        return compose.onNode(matcher)
    }

    /** Issue #61: a phone row keeps one "More" button; its actions are a sheet of worded rows with full spoken names. */
    @Test fun phoneRowActionsShowTheirWordsAndKeepFullSpokenNames() {
        render()
        shot("phone-installed-row")
        compose.onAllNodesWithText("Remove").assertCountEquals(0)
        scrollTo(hasContentDescription("More actions for Living room")).performClick()
        compose.waitForIdle()
        listOf("Edit label", "Configure", "Show QR", "Remove").forEach { label -> compose.onNodeWithText(label).assertExists() }
        // One addon: nothing to move it past.
        listOf("Move up", "Move down").forEach { label -> compose.onAllNodesWithText(label).assertCountEquals(0) }
        compose.onNode(hasContentDescription("Remove Living room")).assertExists()
        compose.onNode(hasContentDescription("Show configuration QR for Living room")).assertExists()
    }

    @Test fun televisionRowActionsStayCompactIcons() {
        render(television = true)
        scrollTo(hasContentDescription("Remove Living room")).assertExists()
        compose.onAllNodesWithText("Remove").assertCountEquals(0)
    }

    @Test fun previewButtonsUseShortLabelsAndSpeakTheAddonName() {
        val reviewed = AddonPreview("Fixture", "", listOf("stream"), listOf("movie"), true, false,
            configure = { "https://provider.test/private/configure" }) {}
        val controller = AddonController { reviewed }
        render(controller, addons = emptyList())
        compose.onNodeWithTag("addon-manifest-input").performTextReplacement("https://provider.test/private/manifest.json")
        compose.onNodeWithText("Preview addon").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Install")).fetchSemanticsNodes().isNotEmpty() }
        mapOf("Install" to "Install Fixture", "Configure in browser" to "Configure Fixture in browser",
            "Show QR" to "Show configuration QR for Fixture", "Cancel" to "Cancel preview of Fixture").forEach { (shown, spoken) ->
            scrollTo(hasContentDescription(spoken)).assertTextEquals(shown)
        }
        compose.onAllNodes(hasText("Fixture", substring = true).and(hasClickAction())).assertCountEquals(0)
        shot("phone-preview")
    }

    @Test fun setupLinkCanBeShownToCheckAPaste() {
        render(addons = emptyList())
        val field = compose.onNodeWithTag("addon-manifest-input")
        compose.onNodeWithText("Setup link").assertExists()
        compose.onNodeWithText("Nothing installed yet. Paste an addon's setup link above to add one.").assertExists()
        // Issue #66 (Robert's choice): shown while it is typed or pasted, so a paste can be checked; Hide masks it.
        field.performTextReplacement("https://provider.test/manifest.json")
        field.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Password))
        compose.onNodeWithContentDescription("Hide Setup link").performClick()
        field.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        compose.onNodeWithContentDescription("Show Setup link").performClick()
        field.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Password))
    }

    @Test fun aLinkThatIsNotASetupLinkSaysSo() {
        render(addons = emptyList())
        compose.onNodeWithTag("addon-manifest-input").performTextReplacement("not a link")
        compose.onNodeWithText("Preview addon").performClick()
        compose.onNodeWithText(InstallLinkParser.NOT_A_SETUP_LINK).assertIsDisplayed()
    }

    @Test fun aConfirmedInstallSaysInstalled() {
        val reviewed = AddonPreview("Fixture", "", listOf("stream"), listOf("movie"), false, false) {}
        val controller = AddonController { reviewed }
        render(controller, addons = emptyList())
        compose.onNodeWithTag("addon-manifest-input").performTextReplacement("https://provider.test/private/manifest.json")
        compose.onNodeWithText("Preview addon").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Install")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Install").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(AddonController.INSTALLED)).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(hasText("successfully", substring = true)).assertCountEquals(0)
    }

    @Test fun qrCodesSitOnAWhitePlate() {
        val black = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLACK) }
        compose.setContent { KleerTheme(false) { QrCode(black, "Code", Modifier.size(200.dp).testTag("qr")) } }
        val bounds = compose.onNodeWithTag("qr").fetchSemanticsNode().boundsInWindow
        val window = windowPixels()
        val middle = bounds.center.x.toInt()
        // Inside the plate's padding, above the code: the quiet zone.
        val edge = window.getPixel(middle, bounds.top.toInt() + 4)
        assertEquals("quiet zone is white", android.graphics.Color.WHITE, edge or 0xFF000000.toInt())
        val centre = window.getPixel(middle, bounds.center.y.toInt())
        assertEquals("the code itself is drawn", android.graphics.Color.BLACK, centre or 0xFF000000.toInt())
    }

    private fun windowPixels(): Bitmap {
        compose.waitForIdle()
        val window = compose.activity.window
        val bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
        var result = -1
        compose.runOnUiThread {
            android.view.PixelCopy.request(window, bitmap, { result = it }, android.os.Handler(android.os.Looper.getMainLooper()))
        }
        compose.waitUntil(5_000) { result != -1 }
        assertEquals(android.view.PixelCopy.SUCCESS, result)
        return bitmap
    }

    private fun shot(name: String) {
        val dir = System.getProperty("kleer.shots") ?: return
        val bitmap = windowPixels()
        File(dir, "addons").mkdirs()
        File(File(dir, "addons"), "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
