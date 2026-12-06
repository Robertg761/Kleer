package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Fingers need 48dp. Small controls keep their look on a phone but answer taps across 48dp; TV is unchanged. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-xxhdpi")
class TouchTargetTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun SemanticsNodeInteraction.sizes(): Pair<Pair<Dp, Dp>, Pair<Dp, Dp>> {
        val node = fetchSemanticsNode()
        val density = compose.density
        with(density) {
            val visual = node.boundsInRoot
            val touch = node.touchBoundsInRoot
            return (visual.width.toDp() to visual.height.toDp()) to (touch.width.toDp() to touch.height.toDp())
        }
    }

    private fun assertTouchAtLeast48(node: SemanticsNodeInteraction, visualHeight: Dp) {
        val (visual, touch) = node.sizes()
        assertEquals("drawn size is unchanged", visualHeight.value, visual.second.value, .5f)
        assertTrue("touch width ${touch.first} >= 48dp", touch.first.value >= 47.5f)
        assertTrue("touch height ${touch.second} >= 48dp", touch.second.value >= 47.5f)
    }

    @Test fun smallPhoneControlsAnswerTapsAcross48dp() {
        var removed by mutableIntStateOf(0)
        compose.setContent {
            KleerTheme(false) {
                Row {
                    CinemaChip("4K", selected = false, onClick = {})
                    CinemaButton("More", {}, size = ButtonSize.Compact)
                    CinemaIconButton(Icons.Default.Delete, "Remove", { removed++ }, size = ButtonSize.Compact)
                }
            }
        }
        assertTouchAtLeast48(compose.onNodeWithText("4K"), 36.dp)
        assertTouchAtLeast48(compose.onNodeWithText("More"), 40.dp)
        val remove = compose.onNodeWithContentDescription("Remove")
        assertTouchAtLeast48(remove, 40.dp)
        // A tap 3dp below the drawn circle still lands on it.
        val below = with(compose.density) { 43.dp.toPx() }
        remove.performTouchInput { click(Offset(centerX, below)) }
        compose.waitForIdle()
        assertEquals(1, removed)
    }

    @Test fun televisionControlsKeepTheirSize() {
        compose.setContent {
            KleerTheme(true) {
                Row(Modifier.testTag("row")) { CinemaIconButton(Icons.Default.Delete, "Remove", {}, size = ButtonSize.Compact) }
            }
        }
        val row = compose.onNodeWithTag("row").fetchSemanticsNode().boundsInRoot
        assertEquals(40f, with(compose.density) { row.height.toDp() }.value, .5f)
    }
}
