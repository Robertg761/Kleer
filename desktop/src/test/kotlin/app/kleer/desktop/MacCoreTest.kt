package app.kleer.desktop

import app.kleer.core.NativeCoreHost
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertTrue

class MacCoreTest {
    @Test fun loadBundledCoreAndReadGuestState() {
        if (!Platform.mac) return
        val profile = createTempDirectory("kleer-core").toFile()
        try {
            NativeCoreHost.start(profile).use { host ->
                assertTrue(Json.parseToJsonElement(host.snapshot()).jsonObject.isNotEmpty())
            }
        } finally {
            profile.deleteRecursively()
        }
    }
}
