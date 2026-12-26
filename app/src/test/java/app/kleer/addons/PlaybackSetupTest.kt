package app.kleer.addons

import android.content.Intent
import android.graphics.Bitmap
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.kleer.core.AddonInfo
import app.kleer.core.CoreCommandResult
import app.kleer.core.CoreSnapshot
import app.kleer.ui.KleerTheme
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.CompletableFuture
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The real setup UI and one-use HTTP handoff. All services and credentials are test doubles. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlaybackSetupTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val token = "TESTONLYabcdefghijklmnopqrstuvwxyz"
    private val url = "https://example.test/private/manifest.json"
    private val catalog = AddonInfo("catalog", "catalog", "Catalog", listOf("movie"), emptyList())
    private var exits = 0
    private var signIns = 0
    private var connections = 0
    private var installs = 0
    private var rejectInstall = false
    private var previews = 0
    private var incomingConsumed = false
    private var copied: String? = null
    private var reads = 0
    private val clipboard = object : ClipboardManager {
        override fun getText(): AnnotatedString? {
            reads++
            return copied?.let { AnnotatedString(it) }
        }
        override fun setText(annotatedString: AnnotatedString) = error("Setup cannot overwrite the clipboard")
    }
    private val flow = CometSetupFlow(
        verifier = { if (it == token) RealDebridAccount.Valid("test") else RealDebridAccount.Rejected },
        installed = { listOf(catalog) }, install = { connections++; true }, remove = {}, enable = { true })

    private fun render(entry: AddonEntry = AddonEntry.Welcome, tv: Boolean = false, desktop: Boolean = false,
        incoming: String? = null, resources: List<String> = listOf("stream")) {
        PhoneHandoffServer.addressForTests = "127.0.0.1"
        val controller = AddonController { request ->
            previews++
            if (request.transportUrl == url) AddonPreview("Test addon", "", resources, listOf("movie"), false, false) {
                if (rejectInstall) error("Fixture unavailable")
                installs++
            }
            else null
        }
        compose.setContent {
            KleerTheme(tv) {
                CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                    AddonWorkspace(CoreSnapshot(addons = listOf(catalog)), controller, tv, { CoreCommandResult.Success },
                        { null }, flow, entry, desktop, incoming, { incomingConsumed = true }, { exits++ }, { signIns++ })
                }
            }
        }
    }

    @After fun clearHandoff() {
        PhoneHandoffServer.addressForTests = null
        PhoneHandoffServer.urlForTests = null
    }

    private fun click(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()
    private fun awaitText(text: String) = compose.waitUntil(10_000) {
        compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun guestCanBrowseOrSignInWithoutStartingAListener() {
        render()
        shot("phone-welcome")
        compose.onNodeWithText("Welcome to Kleer").assertIsDisplayed()
        click("Sign in to Kleer")
        click("Browse first")
        assertEquals(1, signIns)
        assertEquals(1, exits)
        assertNull(PhoneHandoffServer.urlForTests)
        assertEquals(0, connections + previews)
    }

    @Test fun phoneCanGetATokenRetryAndConnectWithoutRevealingIt() {
        render()
        click("Connect Real-Debrid")
        shot("phone-token")
        click("Get my token")
        val browser = shadowOf(compose.activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, browser.action)
        assertEquals(CometSetup.TOKEN_PAGE, browser.dataString)
        val field = compose.onNodeWithTag("comet-token-input")
        field.performTextReplacement(token.reversed())
        field.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        click("Connect")
        awaitText("didn't accept")
        assertEquals(0, connections)
        field.performTextReplacement(token)
        field.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        assertTrue(compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        field.performImeAction()
        awaitText("Start browsing")
        assertEquals(1, connections)
        field.assertDoesNotExist()
        assertFalse(compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        click("Start browsing")
        assertEquals(1, exits)
    }

    @Test fun pasteReadsOnlyOnRequestAndStillWaitsForConfirmation() {
        render()
        click("Connect Real-Debrid")
        assertEquals(0, reads)
        click("Paste token")
        compose.onNodeWithText("Copy your API token from Real-Debrid first.").assertExists()
        copied = " $token "
        click("Paste token")
        compose.onNodeWithTag("comet-token-input").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        compose.onNodeWithText("Connect").assertIsEnabled()
        assertEquals(2, reads)
        assertEquals(0, connections)
        click("Back")
        click("Use a setup link")
        copied = url
        assertEquals(2, reads)
        click("Paste link")
        compose.onNodeWithTag("addon-manifest-input").assertTextContains(url)
        assertEquals(3, reads)
        assertEquals(0, previews + installs)
    }

    @Test fun aLinkIsReviewedBeforeInstallAndCanReturnToTheTitle() {
        render(entry = AddonEntry.Title)
        click("Use a setup link")
        compose.onNodeWithTag("addon-manifest-input").performTextReplacement(url)
        compose.onNodeWithText("Preview addon").performClick()
        awaitText("READY TO REVIEW")
        assertEquals(0, installs)
        compose.onNodeWithText("Install").performScrollTo().performClick()
        awaitText("Check sources again")
        assertEquals(1, installs)
        click("Check sources again")
        assertEquals(1, exits)
    }

    @Test fun reviewKeepsTheDraftPrivateAndShowsAnInstallFailureInPlace() {
        render(entry = AddonEntry.Settings)
        click("Use a setup link")
        val field = compose.onNodeWithTag("addon-manifest-input")
        field.performTextReplacement(url)
        compose.onNodeWithText("Preview addon").performClick()
        awaitText("READY TO REVIEW")
        field.assertDoesNotExist()
        rejectInstall = true
        compose.onNodeWithText("Install").performScrollTo().performClick()
        awaitText("Could not install")
        compose.onNodeWithText("Cancel").performScrollTo().performClick()
        field.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        compose.onNodeWithContentDescription("Show Setup link").performClick()
        field.assertTextContains(url)
        assertEquals(0, installs)
    }

    @Test fun aCatalogOnlyAddonIsIdentifiedBeforeInstallation() {
        render(entry = AddonEntry.Settings, resources = listOf("catalog"))
        click("Use a setup link")
        compose.onNodeWithTag("addon-manifest-input").performTextReplacement(url)
        compose.onNodeWithText("Preview addon").performClick()
        awaitText("doesn’t provide playback sources")
        assertEquals(0, installs)
    }

    @Test fun anIncomingLinkSkipsWelcomeEvenOnANewDevice() {
        render(incoming = url)
        awaitText("READY TO REVIEW")
        assertTrue(incomingConsumed)
        assertEquals(1, previews)
        assertEquals(0, installs)
        compose.onNodeWithText("Welcome to Kleer").assertDoesNotExist()
    }

    @Config(qualifiers = "w960dp-h540dp-land-television-xhdpi")
    @Test fun desktopOffersDirectPasteEvenWithTheTvLayout() {
        render(tv = true, desktop = true)
        compose.onNodeWithText("Connect Real-Debrid").assertIsDisplayed()
        compose.onNodeWithText("Use a setup link").assertIsDisplayed()
        compose.onNodeWithText("Set up on this TV").assertDoesNotExist()
        click("Connect Real-Debrid")
        compose.onNodeWithText("Get my token").assertIsDisplayed()
        val field = compose.onNodeWithTag("comet-token-input")
        field.performClick().performTextInput(token)
        compose.onNodeWithText("Connect").assertIsEnabled()
        compose.onNodeWithText("OK to type").assertDoesNotExist()
        assertNull(PhoneHandoffServer.urlForTests)
    }

    @Config(qualifiers = "w960dp-h540dp-land-television-xhdpi")
    @Test fun tvShowsThePhoneOptionAndStillWorksWithoutAPhone() {
        render(tv = true)
        shot("tv-welcome")
        compose.onNodeWithText("Set up with your phone").assertIsDisplayed()
        compose.onNodeWithText("Browse first").assertIsDisplayed()
        click("Set up on this TV")
        shot("tv-manual")
        click("Connect Real-Debrid")
        compose.onNodeWithTag("comet-token-input").assertIsDisplayed()
        compose.onNodeWithText("Get my token").assertDoesNotExist()
        assertNull(PhoneHandoffServer.urlForTests)
    }

    @Config(qualifiers = "w960dp-h540dp-land-television-xhdpi")
    @Test fun tvQrLinkUsesTheNormalPreviewAndNeedsConsent() {
        render(entry = AddonEntry.Title, tv = true)
        val page = startPhone()
        val retry = post(page, "link", "not a private setup link")
        assertTrue(retry.contains("id=addon checked"))
        assertFalse(retry.contains("not a private setup link"))
        assertTrue(post(page, "link", url).contains("Review the addon in Kleer"))
        awaitText("READY TO REVIEW")
        assertEquals(0, installs + connections)
        assertEquals(1, previews)
        compose.onNodeWithText("Install").performScrollTo().performClick()
        awaitText("Check sources again")
        assertEquals(1, installs)
    }

    @Config(qualifiers = "w960dp-h540dp-land-television-xhdpi")
    @Test fun tvQrTokenConnectsAndStopsTheOneTimePage() {
        render(tv = true)
        val page = startPhone()
        val response = post(page, "token", token)
        assertFalse(response.contains(token))
        assertTrue(response.contains("All set"))
        awaitText("Start browsing")
        assertEquals(1, connections)
        assertEquals(0, previews + installs)
        assertThrows(java.io.IOException::class.java) { URL(page).openStream().close() }
    }

    @Test fun managerCanOpenAndLeaveBothSetupMethodsWithoutLosingTheInstalledList() {
        render(entry = AddonEntry.Manager)
        compose.onNodeWithText("Add addon").performClick()
        click("Connect Real-Debrid")
        compose.onNodeWithTag("comet-token-input").performTextReplacement(token)
        click("Back")
        click("Use a setup link")
        compose.onNodeWithTag("addon-manifest-input").performTextReplacement(url)
        compose.onNodeWithText("Back").performClick()
        click("Back")
        compose.onNodeWithText("Add addon").assertExists()
        compose.onNodeWithText("Catalog").assertExists()
        assertEquals(0, exits + connections + previews + installs)
    }

    @Test fun closingTheCodeClosesTheLocalPageAndDoesNotChangeSetup() {
        render()
        click("Use another device")
        awaitText("Waiting for the other device")
        val page = requireNotNull(PhoneHandoffServer.urlForTests)
        compose.onNodeWithText("Close").performClick()
        compose.waitForIdle()
        assertThrows(java.io.IOException::class.java) { URL(page).openStream().close() }
        compose.onNodeWithText("Welcome to Kleer").assertExists()
        assertEquals(0, connections + installs + previews)
    }

    private fun startPhone(): String {
        click("Set up with your phone")
        awaitText("Waiting for your phone")
        compose.onNodeWithContentDescription("Setup QR code").assertIsDisplayed()
        compose.onNodeWithText("[private address]").assertDoesNotExist()
        return requireNotNull(PhoneHandoffServer.urlForTests)
    }

    private fun post(page: String, field: String, input: String): String {
        val future = CompletableFuture.supplyAsync {
            val http = URL(page).openConnection() as HttpURLConnection
            http.connectTimeout = 3_000
            http.readTimeout = 5_000
            http.doOutput = true
            http.outputStream.bufferedWriter().use { it.write("$field=${URLEncoder.encode(input, "UTF-8")}") }
            http.inputStream.bufferedReader().use { it.readText() }
        }
        // Deliver the handoff to the UI while the fake phone waits for its HTTP response.
        compose.waitUntil(10_000) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            future.isDone
        }
        return future.get()
    }

    private fun shot(name: String) {
        val dir = System.getProperty("kleer.shots") ?: return
        compose.waitForIdle()
        val window = compose.activity.window
        val bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
        var result = -1
        compose.runOnUiThread {
            android.view.PixelCopy.request(window, bitmap, { result = it }, android.os.Handler(android.os.Looper.getMainLooper()))
        }
        compose.waitUntil(5_000) { result != -1 }
        assertEquals(android.view.PixelCopy.SUCCESS, result)
        File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
