package app.kleer.addons

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import app.kleer.ui.CinemaButton
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class AddonTvInputTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun televisionInputWaitsForExplicitFocusThenMasksAndPreservesOpaqueManifest() {
        var value by mutableStateOf("")
        compose.setContent { KleerAddonTheme(true) { AddonManifestInput(value, { value = it }, true) } }
        val field = compose.onNodeWithTag("addon-manifest-input")
        field.assertIsNotFocused()
        field.performSemanticsAction(SemanticsActions.RequestFocus)
        field.assertIsFocused()
        // Focus alone never edits: OK on the remote activates the field and opens the keyboard.
        field.performKeyInput { pressKey(Key.DirectionCenter) }
        val manifest = "https://example.test/comet/s/synthetic/config%2Fvalue%3D/manifest.json"
        field.performTextInput(manifest)
        compose.runOnIdle { assertEquals(manifest, value) }
        compose.onNodeWithContentDescription("Hide Setup link").performClick()
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.Password, Unit))
    }

    @Test fun televisionFieldReleasesFocusOnDirectionKeysUntilActivated() {
        var value by mutableStateOf("")
        compose.setContent { KleerAddonTheme(true) { Column {
            val inputMode = LocalInputModeManager.current
            LaunchedEffect(Unit) { inputMode.requestInputMode(InputMode.Keyboard) }
            AddonManifestInput(value, { value = it }, true)
            CinemaButton("Next", {}, Modifier.testTag("next"))
        } } }
        val field = compose.onNodeWithTag("addon-manifest-input")
        field.performSemanticsAction(SemanticsActions.RequestFocus)
        field.assertIsFocused()
        field.performKeyInput { pressKey(Key.DirectionDown) }
        compose.onNodeWithTag("next").assertIsFocused()
    }
}
