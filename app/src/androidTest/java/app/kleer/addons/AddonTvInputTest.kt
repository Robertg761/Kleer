package app.kleer.addons

import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class AddonTvInputTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun televisionInputWaitsForExplicitFocusThenMasksAndPreservesOpaqueManifest() {
        var value by mutableStateOf("")
        compose.setContent { KleerAddonTheme(true) { AddonManifestInput(value, { value = it }, true) } }
        val field = compose.onNodeWithTag("addon-manifest-input")
        field.assertIsNotFocused()
        field.performSemanticsAction(SemanticsActions.RequestFocus)
        field.assertIsFocused()
        val manifest = "https://example.test/comet/s/synthetic/config%2Fvalue%3D/manifest.json"
        field.performTextInput(manifest)
        compose.runOnIdle { assertEquals(manifest, value) }
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.Password, Unit))
    }
}
