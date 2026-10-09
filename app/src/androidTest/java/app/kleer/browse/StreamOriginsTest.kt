@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
package app.kleer.browse

import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.kleer.core.*
import app.kleer.ui.KleerTheme
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class StreamOriginsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @Test fun fetchedAndEmbeddedRowsFromOneProviderAreBothSelectableWithoutCollidingKeys() {
        val source = MutableStateFlow(CoreSnapshot())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val model = BrowseViewModel(source, {}, scope)
        val chosen = mutableListOf<String>()
        val metadata = """{"id":"opaque","type":"movie","name":"Both origins"}"""
        fun snapshot() = CoreProjection.project(Json.parseToJsonElement("""{
          "metaDetails":{"selected":{"metaPath":{"id":"opaque"},"streamPath":{"id":"opaque"}},
          "metaItems":[{"content":{"type":"Ready","content":$metadata}}],
          "streams":[{"request":{"base":"https://fixture.invalid/manifest.json","path":{"resource":"stream","type":"movie","id":"opaque"}},"content":{"type":"Ready","content":[{"name":"Fetched","url":"https://fixture.invalid/fetched"},{"name":"Fetched duplicate","url":"https://fixture.invalid/fetched"}]}}],
          "metaStreams":[{"request":{"base":"https://fixture.invalid/manifest.json","path":{"resource":"stream","type":"movie","id":"opaque"}},"content":{"type":"Ready","content":[{"name":"Embedded","url":"https://fixture.invalid/embedded"}]}}]}}
        """).jsonObject)
        try {
            compose.setContent {
                val state by model.state.collectAsState()
                KleerTheme(false) { StreamPickerScreen(state, model, {}) { chosen += it.stream.payload["url"]!!.jsonPrimitive.content } }
            }
            compose.runOnIdle { model.openDetails("movie", "opaque"); source.value = snapshot() }
            compose.waitUntil { model.state.value.details != null }
            compose.runOnIdle { model.openStreams("movie", "opaque"); source.value = snapshot() }
            compose.waitUntil { model.state.value.streams.size == 2 }
            for (label in listOf("Select Fetched", "Select Fetched duplicate", "Select Embedded")) {
                compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(label))
                compose.onNodeWithText(label).performClick()
            }
            assertEquals(listOf("https://fixture.invalid/fetched", "https://fixture.invalid/fetched", "https://fixture.invalid/embedded"), chosen)
        } finally { scope.cancel() }
    }
}
