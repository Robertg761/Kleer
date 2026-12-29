package app.kleer.addons

import androidx.activity.ComponentActivity
import android.content.Context
import android.view.KeyEvent
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import app.kleer.core.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class AddonManagementTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val provider = AddonInfo("opaque-key", "fixture", "Provider", listOf("movie"), emptyList(),
        supportsConfiguration = true, localLabel = "Living room")

    @Test fun removalRequiresNamedConfirmationAndCancelKeepsProvider() {
        val commands = mutableListOf<CoreCommand>()
        render(listOf(provider)) { commands += it; CoreCommandResult.Success }
        openActions("Living room")
        compose.onNode(named("Remove Living room")).assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(commands.isEmpty()) }
        compose.onNodeWithText("Remove Living room?").assertIsDisplayed()
        compose.onNode(named("Keep Living room")).performScrollTo().performClick()
        compose.runOnIdle { assertTrue(commands.isEmpty()) }
        openActions("Living room")
        compose.onNode(named("Remove Living room")).assertIsDisplayed().performClick()
        compose.onNode(named("Confirm removal of Living room")).performScrollTo().performClick()
        compose.runOnIdle { assertEquals("opaque-key", (commands.single() as CoreCommand.RemoveAddon).addonKey) }
    }

    @Test fun failedLabelSaveKeepsDraftForRetryAndBlankResetsLabel() {
        val commands = mutableListOf<CoreCommand.SetAddonLabel>()
        var fail = true
        render(listOf(provider)) {
            commands += it as CoreCommand.SetAddonLabel
            if (fail) CoreCommandResult.Failure(CoreError(CoreOperation.ADDONS, "label", CoreErrorCategory.STORAGE))
            else CoreCommandResult.Success
        }
        openActions("Living room")
        compose.onNode(named("Edit label for Living room")).assertIsDisplayed().performClick()
        compose.onNodeWithTag("addon-label-input").performTextReplacement("Bedroom")
        compose.onNode(named("Save label for Living room")).performScrollTo().performClick()
        compose.onNodeWithTag("addon-label-input").assertTextContains("Bedroom")
        compose.runOnIdle { fail = false }
        compose.onNode(named("Save label for Living room")).performScrollTo().performClick()
        compose.onNodeWithTag("addon-label-input").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("Bedroom", "Bedroom"), commands.map { it.label }) }
        openActions("Living room")
        compose.onNode(named("Edit label for Living room")).assertIsDisplayed().performClick()
        compose.onNodeWithTag("addon-label-input").performTextClearance()
        compose.onNode(named("Save label for Living room")).performScrollTo().performClick()
        compose.runOnIdle { assertEquals("", commands.last().label) }
    }

    @Test fun visibleAndSystemBackCancelPreviewBeforeLeaving() = runBlocking {
        var leaves = 0
        val reviewed = AddonPreview("Fixture", "", listOf("stream"), listOf("movie"), false, false) {}
        val controller = AddonController { reviewed }
        controller.updateInput("https://provider.test/private/manifest.json")
        controller.previewInput()
        compose.setContent { KleerAddonTheme(false) {
            AddonContent(CoreSnapshot(), controller, false, { CoreCommandResult.Success }, { null }, onBack = { leaves++ })
        } }
        compose.onNodeWithText("Back").performClick()
        compose.runOnIdle { assertNull(controller.state.value.preview); assertEquals(0, leaves) }
        controller.previewInput()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { assertNull(controller.state.value.preview); assertEquals(0, leaves) }
        compose.onNodeWithText("Back").performClick()
        compose.runOnIdle { assertEquals(1, leaves); assertTrue(controller.state.value.input.isBlank()) }
    }

    @Test fun configuredRowsHaveDistinctActionNames() {
        render(listOf(provider, provider.copy(key = "other-key", localLabel = "Bedroom"))) { CoreCommandResult.Success }
        scrollToAction("Disable Living room").assertExists()
        scrollToAction("Disable Bedroom").assertExists()
        openActions("Bedroom")
        compose.onNode(named("Configure Bedroom in browser")).assertIsDisplayed()
        compose.onNode(named("Show configuration QR for Bedroom")).assertIsDisplayed()
    }

    @Test fun backCancelsPendingConfigurationWithoutLeavingSetup() {
        var leaves = 0
        val url = CompletableDeferred<String?>()
        val controller = AddonController { null }
        compose.setContent { KleerAddonTheme(false) {
            AddonContent(CoreSnapshot(addons = listOf(provider)), controller, false,
                { CoreCommandResult.Success }, { url.await() }, onBack = { leaves++ })
        } }
        openActions("Living room")
        compose.onNode(named("Show configuration QR for Living room")).assertIsDisplayed().performClick()
        scrollToAction("Back").performClick()
        compose.runOnIdle { assertEquals(0, leaves); url.complete("https://provider.test/private/configure") }
        compose.onNodeWithText("Close QR").assertDoesNotExist()
        compose.onNodeWithText("Back").performClick()
        compose.runOnIdle { assertEquals(1, leaves) }
    }

    @Test fun televisionRemovalFocusesKeepAndRemoteBackCancelsWithoutRemoving() {
        val commands = mutableListOf<CoreCommand>()
        var leaves = 0
        render(listOf(provider), television = true, onBack = { leaves++ }) {
            commands += it; CoreCommandResult.Success
        }
        activateRemote(scrollToAction("Remove Living room"))
        compose.onNode(named("Keep Living room")).assertIsDisplayed().assertIsFocused()
        compose.runOnIdle { assertTrue(commands.isEmpty()) }
        awaitConfirmationKeyboardDismissal()
        compose.onNode(named("Keep Living room")).assertIsFocused()
        remoteBack()
        compose.onNodeWithText("Remove Living room?").assertDoesNotExist()
        scrollToAction("Remove Living room").assertExists()
        compose.runOnIdle { assertTrue(commands.isEmpty()); assertEquals(0, leaves) }
    }

    @Test fun editorBackDiscardsUnsavedLabelAndStaysInAddonSetup() {
        val commands = mutableListOf<CoreCommand>()
        var leaves = 0
        render(listOf(provider), onBack = { leaves++ }) { commands += it; CoreCommandResult.Success }
        openActions("Living room")
        compose.onNode(named("Edit label for Living room")).assertIsDisplayed().performClick()
        compose.onNodeWithTag("addon-label-input").performClick()
        compose.onNodeWithTag("addon-label-input").performTextReplacement("Unsaved bedroom")
        // Android dismisses the input method before delivering Back to the dialog.
        remoteBack()
        compose.onNodeWithTag("addon-label-input").assertTextContains("Unsaved bedroom")
        compose.runOnIdle { assertTrue(commands.isEmpty()); assertEquals(0, leaves) }
        remoteBack()
        compose.onNodeWithTag("addon-label-input").assertDoesNotExist()
        compose.runOnIdle { assertTrue(commands.isEmpty()); assertEquals(0, leaves) }
        openActions("Living room")
        compose.onNode(named("Edit label for Living room")).assertIsDisplayed().performClick()
        compose.onNodeWithTag("addon-label-input").assertTextContains("Living room")
    }

    @Test fun backClosesQrBeforePreviewThenLeavesWithoutInstalling() = runBlocking {
        var leaves = 0
        var installs = 0
        val reviewed = AddonPreview("Fixture", "", listOf("stream"), listOf("movie"), true, false,
            configure = { "https://provider.test/private/configure" }) { installs++ }
        val controller = AddonController { reviewed }
        controller.updateInput("https://provider.test/private/manifest.json")
        controller.previewInput()
        compose.setContent { KleerAddonTheme(false) {
            AddonContent(CoreSnapshot(), controller, false, { CoreCommandResult.Success }, { null }, onBack = { leaves++ })
        } }
        scrollToAction("Show configuration QR for Fixture").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Close QR").fetchSemanticsNodes().isNotEmpty() }
        remoteBack()
        compose.onNodeWithText("Close QR").assertDoesNotExist()
        compose.runOnIdle { assertSame(reviewed, controller.state.value.preview); assertEquals(0, leaves) }
        scrollToAction("Back").performClick()
        compose.runOnIdle { assertNull(controller.state.value.preview); assertEquals(0, leaves); assertEquals(0, installs) }
        remoteBack()
        compose.runOnIdle { assertEquals(1, leaves); assertTrue(controller.state.value.input.isBlank()); assertEquals(0, installs) }
    }

    @Test fun visibleAndRemoteBackCancelPreviewLoadingWithoutLeavingOrInstalling() {
        var leaves = 0
        var installs = 0
        val delayed = CompletableDeferred<AddonPreview?>()
        val reviewed = AddonPreview("Fixture", "", emptyList(), emptyList(), false, false) { installs++ }
        val controller = AddonController { delayed.await() }
        val draft = "https://provider.test/private/manifest.json"
        controller.updateInput(draft)
        compose.setContent { KleerAddonTheme(false) {
            AddonContent(CoreSnapshot(), controller, false, { CoreCommandResult.Success }, { null }, onBack = { leaves++ })
        } }
        for (visibleBack in listOf(true, false)) {
            compose.runOnIdle { controller.submitPreview() }
            compose.waitUntil(5_000) { controller.state.value.loading }
            if (visibleBack) scrollToAction("Back").performClick() else remoteBack()
            compose.runOnIdle {
                assertFalse(controller.state.value.loading)
                assertNull(controller.state.value.preview)
                assertEquals(draft, controller.state.value.input)
                assertEquals(0, leaves)
                assertEquals(0, installs)
            }
        }
        compose.runOnIdle { delayed.complete(reviewed) }
        compose.runOnIdle { assertNull(controller.state.value.preview); assertEquals(0, installs) }
    }

    private fun remoteBack() {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitForIdle()
    }

    private fun awaitConfirmationKeyboardDismissal() {
        // A phone AVD can still be dismissing the TV manifest field's IME after focus moves.
        // Wait on the actual focused dialog window before testing its one-Back cancellation.
        val dialogView = (compose.onNode(isDialog()).fetchSemanticsNode().root as ViewRootForTest).view
        compose.runOnIdle {
            val inputMethod = dialogView.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            inputMethod.hideSoftInputFromWindow(dialogView.windowToken, 0)
        }
        compose.waitUntil(5_000) {
            var hiddenAndFocused = false
            compose.runOnIdle {
                val windows = listOf(dialogView.rootView, compose.activity.window.decorView)
                hiddenAndFocused = dialogView.hasWindowFocus() && windows.all { window ->
                    ViewCompat.getRootWindowInsets(window)?.isVisible(WindowInsetsCompat.Type.ime()) == false
                }
            }
            hiddenAndFocused
        }
    }

    private fun activateRemote(node: SemanticsNodeInteraction) {
        node.performSemanticsAction(SemanticsActions.RequestFocus)
        node.assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
    }

    /** Row actions are icon buttons named by contentDescription; setup actions are text buttons. */
    private fun named(label: String) = hasText(label) or hasContentDescription(label)

    /** Touch keeps the switch in the row and the rest in the addon’s own sheet. */
    private fun openActions(name: String) {
        scrollToAction("More actions for $name").performClick()
    }

    private fun scrollToAction(label: String): SemanticsNodeInteraction {
        // Lazy rows outside the viewport have no semantics node until the list composes them.
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(named(label))
        return compose.onNode(named(label)).assertIsDisplayed()
    }

    private fun render(addons: List<AddonInfo>, television: Boolean = false, onBack: () -> Unit = {},
        dispatch: suspend (CoreCommand) -> CoreCommandResult) {
        val controller = AddonController { null }
        compose.setContent {
            val inputMode = LocalInputModeManager.current
            LaunchedEffect(television) { if (television) inputMode.requestInputMode(InputMode.Keyboard) }
            KleerAddonTheme(television) {
                AddonContent(CoreSnapshot(addons = addons), controller, television, dispatch, { null }, onBack = onBack)
            }
        }
    }
}
