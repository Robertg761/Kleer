package app.kleer.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import app.kleer.features.SimklCard
import app.kleer.features.SimklPrivacyLine
import app.kleer.features.SimklStatus
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Simkl card in Settings, drawn on a TV and on a phone, in each of its states. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SimklSettingsCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var status by mutableStateOf<SimklStatus>(SimklStatus.NoClientId)
    private var pasting by mutableStateOf(false)
    private val pressed = ArrayList<String>()

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun show(television: Boolean, previous: FocusRequester? = null) {
        lateinit var input: InputModeManager
        compose.setContent {
            input = LocalInputModeManager.current
            KleerTheme(television) {
                CompositionLocalProvider(LocalTelevision provides television) {
                    Column(Modifier.fillMaxSize().padding(24.dp)) {
                        if (previous != null) CinemaListRow("Previous setting", Modifier.focusRequester(previous), onClick = {})
                        SimklCard(status, pasting, onPaste = { pasting = !pasting; pressed += "paste" }, onSaveClientId = { pressed += "save:$it" },
                            onConnect = { pressed += "connect" }, onCancel = { pressed += "cancel" }, onDisconnect = { pressed += "disconnect" })
                    }
                }
            }
        }
        if (television) compose.runOnIdle { input.requestInputMode(InputMode.Keyboard) }
        compose.waitForIdle()
    }
    private fun showing(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun walkThroughStates(prefix: String) {
        // No client id: one quiet row, nothing else.
        assertTrue(showing("Simkl: needs a client ID"))
        assertTrue(!showing("Connect Simkl") && !showing(SimklPrivacyLine))
        compose.onNodeWithText("Simkl: needs a client ID").performClick()
        compose.waitForIdle()
        assertTrue(showing("Simkl client ID")); assertTrue(showing("Save"))
        shot("$prefix-simkl-no-client-id")
        pasting = false
        // Not connected.
        status = SimklStatus.NotConnected; compose.waitForIdle()
        assertTrue(showing("Connect Simkl")); assertTrue(showing(SimklPrivacyLine))
        compose.onNodeWithText("Connect Simkl").performClick()
        // Connecting: the code, the address and the QR code.
        status = SimklStatus.ShowingCode("BDWP-HQPK", "https://simkl.com/pin", "https://simkl.com/pin?user_code=BDWP-HQPK", Long.MAX_VALUE)
        compose.waitForIdle()
        assertTrue(showing("BDWP-HQPK")); assertTrue(showing("simkl.com/pin"))
        assertEquals(1, compose.onAllNodesWithContentDescription("Simkl sign-in QR code").fetchSemanticsNodes().size)
        shot("$prefix-simkl-connect")
        compose.onNodeWithText("Cancel").performClick()
        // Connected.
        status = SimklStatus.Connected("jane_doe"); compose.waitForIdle()
        assertTrue(showing("Connected as jane_doe"))
        compose.onNodeWithText("Disconnect").performClick()
        shot("$prefix-simkl-connected")
        // Simkl stopped accepting the token.
        status = SimklStatus.SignedOut; compose.waitForIdle()
        assertTrue(showing("Connect again"))
        assertEquals(listOf("paste", "connect", "cancel", "disconnect"), pressed)
    }

    @Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
    @Test fun onTelevision() { show(true); walkThroughStates("tv") }

    @Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
    @Test fun readingTheSimklStatusKeepsTheRemoteInPlace() {
        val previous = FocusRequester()
        status = SimklStatus.NotConnected
        show(true, previous)
        compose.runOnIdle { previous.requestFocus() }
        status = SimklStatus.NoClientId
        compose.onNodeWithText("Previous setting").assertIsFocused()
        status = SimklStatus.NotConnected
        compose.onNodeWithText("Connect Simkl").performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithText("Connect Simkl").assertIsFocused()
        status = SimklStatus.NoClientId
        compose.onNodeWithText("Simkl: needs a client ID").assertIsFocused()
        status = SimklStatus.NotConnected
        compose.onNodeWithText("Connect Simkl").assertIsFocused()
        status = SimklStatus.Starting
        compose.onNodeWithText("Asking Simkl for a code…").assertIsFocused()
        status = SimklStatus.ShowingCode("BDWP-HQPK", "https://simkl.com/pin", "https://simkl.com/pin", Long.MAX_VALUE)
        compose.onNodeWithText("Cancel").assertIsFocused()
        status = SimklStatus.NotConnected
        compose.onNodeWithText("Connect Simkl").assertIsFocused()
    }

    @Config(sdk = [34], qualifiers = "w411dp-h891dp-port-xxhdpi")
    @Test fun onPhone() { show(false); walkThroughStates("phone") }

    private fun shot(name: String) {
        val dir = System.getProperty("kleer.shots") ?: return
        compose.waitForIdle()
        val window = compose.activity.window
        val bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
        var result = -1
        compose.runOnUiThread { android.view.PixelCopy.request(window, bitmap, { result = it }, android.os.Handler(android.os.Looper.getMainLooper())) }
        val deadline = System.currentTimeMillis() + 5_000
        while (result == -1 && System.currentTimeMillis() < deadline) { compose.mainClock.advanceTimeBy(50); Thread.sleep(10) }
        if (result != 0) return
        File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
