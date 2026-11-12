package app.kleer.ui

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.kleer.core.CoreFacade
import app.kleer.core.SafeDiagnostics
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.lang.reflect.Proxy

/**
 * The television shell with a stand-in core, driven with the remote's keys: where focus is when Home comes back
 * from a title's page.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class TvHomeFocusTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun homeOpensOnTheBillboard() = withShell {
        assertEquals("More info about Film 1", focused())
    }

    @Test fun aShelfCardFarDownTheListTakesFocusBack() = withShell {
        repeat(4) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        repeat(3) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        assertEquals("Premiere 4", focused())
        press(KeyEvent.KEYCODE_DPAD_CENTER); awaitFocus("Play The title's page")
        press(KeyEvent.KEYCODE_BACK)
        assertEquals("Premiere 4", focused())
        settle(2_500)
        assertEquals("Premiere 4", focused())
        // And from there the remote moves it as usual.
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("Premiere 5", focused())
        settle(2_500)
        assertEquals("Premiere 5", focused())
    }

    @Test fun aContinueWatchingCardOpenedWithMenuTakesFocusBack() = withShell {
        press(KeyEvent.KEYCODE_DPAD_DOWN); press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("Resume Dexter", focused())
        press(KeyEvent.KEYCODE_MENU); awaitFocus("Resume The title's page")
        press(KeyEvent.KEYCODE_BACK)
        assertEquals("Resume Dexter", focused())
        settle(2_500)
        assertEquals("Resume Dexter", focused())
    }

    @Test fun theBillboardComesBackOnTheSameTitleAndButton() = withShell {
        // A focused card puts its title on the billboard; Up reaches that title's actions.
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals("Resume War", focused())
        settle(600)
        press(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNode(hasText("Resume") and hasClickAction()).assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("More info", focused())
        press(KeyEvent.KEYCODE_DPAD_CENTER); awaitFocus("Resume The title's page")
        press(KeyEvent.KEYCODE_BACK)
        // Not the "More info" of whichever title the billboard's rotation is on.
        assertEquals("More info", focused())
        compose.onNode(hasText("Resume") and hasClickAction()).assertIsDisplayed()
        compose.onNodeWithContentDescription("More info about Film 1").assertDoesNotExist()
        settle(2_500)
        assertEquals("More info", focused())
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals("Resume War", focused())
        compose.onNode(hasText("Resume") and hasClickAction()).assertIsFocused()
    }

    @Test fun downFromTheBillboardGoesToTheCardWhoseTitleItShows() = withShell {
        // On its own rotation the billboard belongs to no card: Down goes to the row below as it always did.
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals("Resume War", focused())
        for ((steps, card) in listOf(1 to "Resume Dexter", 2 to "Resume Dune")) {
            repeat(steps) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
            assertEquals(card, focused())
            settle(600)
            press(KeyEvent.KEYCODE_DPAD_UP)
            assertTrue(focused(), focused() == "More info" || focused().startsWith("Resume ") && focused() != card)
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            assertEquals(card, focused())
            // From either of the billboard's buttons.
            press(KeyEvent.KEYCODE_DPAD_UP)
            val first = focused()
            press(if (first == "More info") KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT)
            assertNotEquals(first, focused())
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            assertEquals(card, focused())
        }
    }

    @Test fun rightFromTheRailGoesBackToTheCardThatWasLeft() = withShell {
        repeat(3) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        assertEquals("Show 1", focused())
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals("Home", focused())
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("Show 1", focused())
        // Back on Home opens the rail, and from there the way back is the same.
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("Show 2", focused())
        press(KeyEvent.KEYCODE_BACK)
        assertEquals("Home", focused())
        settle(2_500)
        assertEquals("Home", focused())
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("Show 2", focused())
    }

    private fun focused(): String = compose.onAllNodes(isFocused(), useUnmergedTree = false).fetchSemanticsNodes().joinToString(" | ") { node ->
        (node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString() ?: node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }).toString()
    }.ifEmpty { "(nothing)" }

    /** The title's page comes from the stand-in core's own threads: wait for it, within reason, rather than for a fixed time. */
    private fun awaitFocus(expected: String) {
        val deadline = System.currentTimeMillis() + 10_000
        while (focused() != expected && System.currentTimeMillis() < deadline) settle(100)
        assertEquals(expected, focused())
        settle(1_000)
    }

    /** Lets [ms] of the screen's own time pass, with the stand-in core's updates delivered along the way. */
    private fun settle(ms: Long) {
        var left = ms
        while (left > 0) {
            compose.mainClock.advanceTimeBy(minOf(50, left)); left -= 50
            Thread.sleep(5)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        }
    }

    private fun press(key: Int) {
        val at = android.os.SystemClock.uptimeMillis()
        compose.runOnUiThread {
            compose.activity.dispatchKeyEvent(KeyEvent(at, at, KeyEvent.ACTION_DOWN, key, 0))
            compose.activity.dispatchKeyEvent(KeyEvent(at, at, KeyEvent.ACTION_UP, key, 0))
        }
        settle(400)
    }

    private fun withShell(test: () -> Unit) {
        val core = standInCore()
        try {
            compose.mainClock.autoAdvance = false
            lateinit var inputMode: InputModeManager
            compose.setContent {
                inputMode = LocalInputModeManager.current
                KleerTheme(true) { TvShell(core, null, {}) }
            }
            compose.mainClock.advanceTimeByFrame()
            // A television is never in touch mode; Robolectric's window starts in it.
            compose.runOnUiThread { assertTrue(inputMode.requestInputMode(InputMode.Keyboard)) }
            settle(1_000)
            awaitFocus("More info about Film 1")
            test()
        } finally { core.close() }
    }

    private companion object {
        const val BASE = "https://provider.test/manifest.json"
        fun title(id: String, type: String, name: String) = buildJsonObject { put("id", id); put("type", type); put("name", name) }
        fun shelf(type: String, catalog: String, prefix: String, count: Int) = buildJsonArray { add(buildJsonObject {
            put("request", buildJsonObject { put("base", BASE); put("path", buildJsonObject { put("type", type); put("id", catalog) }) })
            put("content", buildJsonObject { put("type", "Ready"); put("content", buildJsonArray {
                repeat(count) { add(title("$catalog-$type-$it", type, "$prefix ${it + 1}")) } }) })
        }) }
        fun watching(id: String, type: String, name: String, video: String?, minute: Int, modified: String) = buildJsonObject {
            put("_id", id); put("type", type); put("name", name); put("_mtime", modified); put("_ctime", "2026-01-01T00:00:00Z")
            put("state", buildJsonObject { put("timeOffset", minute * 60_000L); put("duration", 50 * 60_000L); video?.let { put("video_id", it) } })
        }

        /** A core whose model is this document: four shelves, five titles in progress, and whichever title's page was asked for. */
        fun standInCore(): CoreFacade {
            var model = buildJsonObject {
                put("ctx", buildJsonObject { put("profile", buildJsonObject { put("addons", buildJsonArray { add(buildJsonObject {
                    put("transportUrl", BASE)
                    put("manifest", buildJsonObject {
                        put("id", "provider"); put("name", "Provider"); put("types", buildJsonArray { add("movie"); add("series") })
                        put("catalogs", buildJsonArray {
                            add(buildJsonObject { put("type", "movie"); put("id", "top"); put("name", "Popular") })
                            add(buildJsonObject { put("type", "series"); put("id", "top"); put("name", "Popular") })
                            add(buildJsonObject { put("type", "movie"); put("id", "new"); put("name", "New") })
                            add(buildJsonObject { put("type", "series"); put("id", "new"); put("name", "New") })
                        })
                    })
                }) }) }) })
                put("board", buildJsonObject { put("catalogs", buildJsonArray {
                    add(shelf("movie", "top", "Film", 14)); add(shelf("series", "top", "Show", 14))
                    add(shelf("movie", "new", "Premiere", 14)); add(shelf("series", "new", "Pilot", 14))
                }) })
                put("library", buildJsonObject { put("items", buildJsonObject {
                    put("w1", watching("w1", "series", "War", "w1:1:4", 2, "2026-11-12T05:00:00Z"))
                    put("w2", watching("w2", "series", "Dexter", "w2:1:7", 1, "2026-11-12T04:00:00Z"))
                    put("w3", watching("w3", "movie", "Interstellar", null, 20, "2026-11-11T05:00:00Z"))
                    put("w4", watching("w4", "movie", "Dune", null, 30, "2026-11-10T05:00:00Z"))
                    put("w5", watching("w5", "series", "Nocturne", "w5:1:1", 5, "2026-11-09T05:00:00Z"))
                }) })
            }
            fun dispatch(field: String, action: JsonObject) {
                if (field != "MetaDetails") return
                val args = (action["args"] as? JsonObject)?.get("args") as? JsonObject
                val path = args?.get("metaPath") as? JsonObject
                val details = if (action["action"]?.jsonPrimitive?.content == "Load" && path != null) buildJsonObject {
                    put("selected", buildJsonObject { put("metaPath", path) })
                    put("metaItems", buildJsonArray { add(buildJsonObject {
                        put("request", buildJsonObject { put("base", BASE); put("path", path) })
                        put("content", buildJsonObject { put("type", "Ready"); put("content",
                            title(path["id"]!!.jsonPrimitive.content, path["type"]!!.jsonPrimitive.content, "The title's page")) })
                    }) })
                } else JsonObject(emptyMap())
                synchronized(this) { model = JsonObject(model + ("metaDetails" to details)) }
            }
            // The facade's constructor and its driver are internal to the core module: reach them as the JVM sees them.
            val driverType = Class.forName("app.kleer.core.CoreDriver")
            val driver = Proxy.newProxyInstance(driverType.classLoader, arrayOf(driverType)) { _, method, arguments ->
                when (method.name) {
                    "snapshot" -> synchronized(this) { model }.toString()
                    "dispatch" -> { dispatch(arguments[0] as String, arguments[1] as JsonObject); null }
                    else -> null
                }
            }
            val constructor = CoreFacade::class.java.declaredConstructors.first { it.parameterTypes.size == 3 && it.parameterTypes[0] == driverType }
            constructor.isAccessible = true
            return constructor.newInstance(driver, SafeDiagnostics(), null) as CoreFacade
        }
    }
}
