@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
package app.kleer.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.kleer.core.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

class SourceSetupJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun providerSetupReturnsToSameTitleAndReloadsSources() {
        val actions = CopyOnWriteArrayList<JsonObject>()
        val addonName = AtomicReference("Fixture")
        val core = CoreFacade(object : CoreDriver {
            override fun dispatch(field: String, action: JsonObject) { actions += action }
            override fun close() {}
            override fun snapshot() = """{
              "ctx":{"profile":{"addons":[{"transportUrl":"https://fixture.invalid/manifest.json","manifest":{"id":"fixture","name":"${addonName.get()}","types":["movie"],"catalogs":[{"id":"featured","type":"movie","name":"Featured"}]}}]}},
              "board":{"catalogs":[[{"request":{"base":"https://fixture.invalid/manifest.json","path":{"resource":"catalog","type":"movie","id":"featured","extra":[]}},"content":{"type":"Ready","content":[{"id":"opaque","type":"movie","name":"Fixture title"}]}}]]},
              "metaDetails":{"selected":{"metaPath":{"id":"opaque","type":"movie"},"streamPath":{"id":"opaque","type":"movie"}},
                "metaItems":[{"content":{"type":"Ready","content":{"id":"opaque","type":"movie","name":"Fixture title"}}}],"streams":[]}
            }"""
        })
        try {
            compose.setContent { KleerTheme(false) { BrowseShell(core, false, null, {}) } }
            compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(hasText("More info"))
            compose.onNodeWithText("More info").performClick()
            compose.onNodeWithText("Choose a source").performScrollTo().performClick()
            actions.clear()
            addonName.set("Updated provider")
            compose.waitUntil(5_000) { core.state.value.addons.firstOrNull()?.name == "Updated provider" }
            compose.waitForIdle()
            assertFalse("An addon update must not navigate Home in the background of the source picker",
                actions.any { it["args"]?.jsonObject?.get("model")?.jsonPrimitive?.content == "CatalogsWithExtra" })
            compose.onNodeWithText("Add a source addon").performScrollTo().performClick()
            compose.onNodeWithText("Set up playback").assertExists()
            compose.onNodeWithText("Connect Real-Debrid").assertExists()
            compose.onNodeWithText("Use a setup link").assertExists()
            actions.clear()
            compose.onNodeWithText("Back").performScrollTo().performClick()
            compose.onNodeWithText("Choose your source").assertExists()
            compose.waitUntil(5_000) { actions.any { it["action"]?.jsonPrimitive?.content == "Unload" } }
            val loads = actions.filter { it["action"]?.jsonPrimitive?.content == "Load" }
            assertTrue(loads.any { it.toString().contains("opaque") && it.toString().contains("streamPath") })
        } finally { core.close() }
    }
}
