package app.kleer.core

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import android.content.Context
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Exercises the packaged Rust library; no fake core or network service is used. */
@RunWith(AndroidJUnit4::class)
class NativeCoreSmokeTest {
    @Test fun startsReadsActualCoreStateAndRestarts() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = File(context.noBackupFilesDir, "native-smoke-${System.nanoTime()}")
        try {
            val first = NativeCoreHost.start(storage)
            val state = first.use {
                JSONObject(it.snapshot()).also { value ->
                    assertTrue(value.getJSONObject("ctx").getJSONObject("profile").getJSONArray("addons").length() > 0)
                    assertTrue(value.has("library"))
                }
            }
            first.close() // Resource cleanup is idempotent.
            assertThrows(IllegalStateException::class.java) { first.snapshot() }
            // An upstream environment value really persisted through JNI Storage, not Kotlin state.
            assertTrue(File(storage, "installation_id").isFile)
            val installation = File(storage, "installation_id").readText()
            NativeCoreHost.start(storage).use { restarted ->
                val again = JSONObject(restarted.snapshot())
                assertEquals(state.getJSONObject("ctx").getJSONObject("profile").toString(),
                    again.getJSONObject("ctx").getJSONObject("profile").toString())
                assertEquals(installation, File(storage, "installation_id").readText())
            }
        } finally { storage.deleteRecursively() }
    }

    @Test fun rejectsConcurrentHostsAndCanChangeStorageAfterClosing() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(context.noBackupFilesDir, "native-isolation-${System.nanoTime()}")
        try {
            NativeCoreHost.start(File(root, "first")).use {
                assertThrows(IllegalStateException::class.java) { NativeCoreHost.start(File(root, "second")) }
            }
            NativeCoreHost.start(File(root, "second")).use { assertTrue(JSONObject(it.snapshot()).has("ctx")) }
            assertNotEquals(File(root, "first/installation_id").readText(), File(root, "second/installation_id").readText())
        } finally { root.deleteRecursively() }
    }
}
