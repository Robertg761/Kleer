package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import app.kleer.core.CoreFacade
import app.kleer.platform.PlatformInbox
import app.kleer.platform.PlatformRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/** "Search for X on Kleer" and "play X on Kleer" on a phone, where the Google app sends them. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h740dp-port-xhdpi")
class PhonePlatformRequestTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var core: CoreFacade? = null
    private val dispatched = mutableListOf<String>()
    @Before fun clearInbox() { PlatformInbox.pending.value?.let(PlatformInbox::consume) }
    @After fun close() { core?.close(); TvShellDriver.forgetSharedPlayer(); clearInbox() }

    private fun start() {
        compose.mainClock.autoAdvance = false
        val core = TvShellDriver.standInCore(dispatched = dispatched).also { core = it }
        compose.setContent { KleerTheme(false) { PhoneShell(core, null, {}) } }
        settle(3_000)
    }

    private fun settle(ms: Long) {
        var left = ms
        while (left > 0) { compose.mainClock.advanceTimeBy(minOf(50, left)); left -= 50; Thread.sleep(5); ShadowLooper.idleMainLooper() }
    }
    private fun await(check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!check()) { if (System.currentTimeMillis() > deadline) fail("Timed out"); settle(100) }
    }
    private fun shown(text: String) = compose.onAllNodes(hasText(text) or hasContentDescription(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    private fun opened(id: String) = synchronized(dispatched) { dispatched.any { it.startsWith("MetaDetails") && "\"Load\"" in it && "\"$id\"" in it } }
    private fun fieldText() = compose.onNodeWithTag("search-field").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text

    @Test fun searchForXShowsSearchWithItsResults() {
        start()
        PlatformInbox.post(PlatformRequest.Search("Dune"))
        await { shown("Dune 1") }
        assertEquals("Dune", fieldText())
    }

    @Test fun aChosenTitleOpensItsPageAndBackGoesHome() {
        start()
        PlatformInbox.post(PlatformRequest.OpenTitle("movie", "top-movie-4"))
        await { opened("top-movie-4") && shown("Play The title's page") }
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        // Home can show this same title in Recently viewed. Its detail actions must be gone.
        await { !shown("Play The title's page") && shown("Continue watching") && shown("Resume War") }
    }

    @Test fun playXOpensTheTitleXNames() {
        start()
        PlatformInbox.post(PlatformRequest.PlayBest(TvShellDriver.EXACT))
        await { opened("found-movie-1") && shown("The title's page") }
        assertTrue(!opened("found-movie-0"))
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        await { !shown("The title's page") && shown("$EXACT_AGAIN") }
        assertEquals(TvShellDriver.EXACT, fieldText())
    }

    private companion object { val EXACT_AGAIN = "${TvShellDriver.EXACT} Again" }
}
