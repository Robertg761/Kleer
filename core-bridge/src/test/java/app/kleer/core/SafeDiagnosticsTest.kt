package app.kleer.core
import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.json.Json
class SafeDiagnosticsTest {
    @Test fun exceptionsAndPrivateModelsNeverExposeCredentials() {
        val logs = mutableListOf<String>()
        val diagnostics = SafeDiagnostics(logs::add)
        diagnostics.record(CoreOperation.INSTALL, CoreErrorCategory.NETWORK)
        val private = StreamDescriptor("opaque-key", Json.parseToJsonElement("""{"url":"https://host/s/fixture-secret-token","behaviorHints":{"proxyHeaders":{"request":{"Authorization":"fixture-secret-token"}}}}""").let { it as kotlinx.serialization.json.JsonObject })
        logs.add(private.toString())
        logs.add(SelectedStream("series", "kitsu:123:7", private, 100).toString())
        val capturedLogs = logs.joinToString()
        assertFalse(capturedLogs.contains("fixture-secret-token"))
        assertFalse(SafeDiagnostics.displayText("Failure https://host/s/fixture-secret-token").contains("fixture-secret-token"))
    }
}
