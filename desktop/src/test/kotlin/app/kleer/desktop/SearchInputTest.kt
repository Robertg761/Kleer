package app.kleer.desktop

import androidx.compose.runtime.collectAsState
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import app.kleer.browse.BrowseViewModel
import app.kleer.browse.SearchScreen
import app.kleer.core.CoreCommand
import app.kleer.core.CoreSnapshot
import app.kleer.ui.KleerTheme
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule

@OptIn(ExperimentalTestApi::class)
class SearchInputTest {
    @get:Rule val compose = createComposeRule()
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val searches = mutableListOf<String>()
    private val field get() = compose.onNodeWithTag("search-field")

    @AfterTest fun close() = scope.cancel()

    private fun openSearch(onEntry: Boolean = false) {
        val model = BrowseViewModel(MutableStateFlow(CoreSnapshot()), { command ->
            if (command is CoreCommand.Search) searches += command.query
        }, scope)
        compose.setContent {
            KleerTheme(television = true) {
                SearchScreen(model.state.collectAsState().value, model, onOpen = { _, _ -> }, onAddons = {},
                    entryFocusRequest = onEntry, desktop = true)
            }
        }
    }

    @Test fun oneClickLetsYouTypeEditAndSubmit() {
        openSearch()
        field.performMouseInput { click() }.assertIsFocused().performTextInput("Dne")
        field.performKeyInput { pressKey(Key.DirectionLeft); pressKey(Key.DirectionLeft) }
        field.performTextInput("u")
        field.assertTextEquals("Dune")
        field.performKeyInput { pressKey(Key.Enter) }
        compose.runOnIdle { assertEquals(listOf("Dune"), searches) }
    }

    @Test fun openingSearchAndClearingItBothAllowImmediateTyping() {
        openSearch(onEntry = true)
        field.assertIsFocused().performTextInput("Alien")
        field.assertTextEquals("Alien")
        compose.onNodeWithContentDescription("Clear Search movies and series").performMouseInput { click() }
        field.assertIsFocused().performTextInput("Dune")
        field.assertTextEquals("Dune")
    }

    @Test fun downReachesCatalogsAndUpReturnsToTyping() {
        openSearch(onEntry = true)
        field.assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        field.assertIsNotFocused()
        compose.onNodeWithText("Catalogs").assertIsFocused().performKeyInput { pressKey(Key.DirectionUp) }
        field.assertIsFocused().performTextInput("Twin Peaks")
        field.assertTextEquals("Twin Peaks")
    }
}
