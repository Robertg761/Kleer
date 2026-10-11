package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PhoneNavigationLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @Test fun everyDestinationRemainsReadableAtTwiceFontSize() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                KleerTheme(false) { Box(Modifier.requiredWidth(360.dp)) { PhoneNavigation("Library", {}) } }
            }
        }
        labels().forEach { label ->
            val text = compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
            val layouts = mutableListOf<TextLayoutResult>()
            text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            // Compose's semantics can return a paragraph at the available width while the
            // Text node wraps its glyphs. Check rendered lines, not unused paragraph width.
            assertFalse("$label must retain all lines", layout.multiParagraph.didExceedMaxLines)
            assertEquals("$label must retain its full label", label.length,
                layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
            repeat(layout.lineCount) { line ->
                assertFalse("$label must not be ellipsized", layout.isLineEllipsized(line))
                assertTrue("$label glyphs must fit: right=${layout.getLineRight(line)}, width=${layout.size.width}",
                    layout.getLineLeft(line) >= -1f && layout.getLineRight(line) <= layout.size.width + 1f)
            }
            assertTrue("$label lines must fit vertically", layout.multiParagraph.height <= layout.size.height + 1f)
        }
    }
    @Test fun allDestinationsFitACompactLandscapeRail() {
        compose.setContent { KleerTheme(false) { Box(Modifier.requiredSize(88.dp, 288.dp)) { PhoneNavigation("Home", {}, rail = true) } } }
        labels().forEach { compose.onNodeWithText(it).assertIsDisplayed() }
    }
    private fun labels() = listOf("Home", "Search", "Library", "Settings")
}
