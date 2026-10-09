package app.kleer.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.io.File

/** Runs real upstream Rust through JNI on the build host; Android smoke is separate. */
class NativeCoreHostJvmTest {
    @Before fun requireNativeHostLibrary() {
        assumeTrue("Run scripts/test-native-host.sh", System.getProperty("kleer.nativeHostTest") == "true")
    }

    @Test fun readsRealDefaultProfileAndRestartsWithPersistentStorage() {
        val root = Files.createTempDirectory("kleer-native-jni").toFile()
        try {
            val first = NativeCoreHost.start(root)
            val profile = first.use {
                val snapshot = JSONObject(it.snapshot())
                val value = snapshot.getJSONObject("ctx").getJSONObject("profile")
                assertTrue(value.getJSONArray("addons").length() > 0)
                assertTrue(snapshot.has("library"))
                value
            }
            first.close()
            assertThrows(IllegalStateException::class.java) { first.snapshot() }
            val installation = File(root, "installation_id").readText()
            assertTrue(installation.length > 10)
            NativeCoreHost.start(root).use { next ->
                assertEquals(profile.toString(), JSONObject(next.snapshot()).getJSONObject("ctx").getJSONObject("profile").toString())
                assertEquals(installation, File(root, "installation_id").readText())
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun isolatesStorageAndRejectsOverlappingLifetimes() {
        val root = Files.createTempDirectory("kleer-native-isolation").toFile()
        try {
            NativeCoreHost.start(File(root, "one")).use {
                assertThrows(IllegalStateException::class.java) { NativeCoreHost.start(File(root, "two")) }
            }
            NativeCoreHost.start(File(root, "two")).use { assertTrue(JSONObject(it.snapshot()).has("ctx")) }
            assertNotEquals(File(root, "one/installation_id").readText(), File(root, "two/installation_id").readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun invalidStoredJsonFailsCleanlyAndAllowsLaterStart() {
        val root = Files.createTempDirectory("kleer-native-corrupt").toFile()
        try {
            NativeCoreHost.start(root).close()
            File(root, "profile").writeText("{broken")
            assertThrows(IllegalStateException::class.java) { NativeCoreHost.start(root) }
            File(root, "profile").delete()
            NativeCoreHost.start(root).use { assertTrue(JSONObject(it.snapshot()).has("ctx")) }
        } finally { root.deleteRecursively() }
    }
}
