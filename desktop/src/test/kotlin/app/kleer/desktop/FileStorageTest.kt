package app.kleer.desktop

import android.content.SharedPreferences
import app.kleer.core.CoreStorage
import javax.crypto.KeyGenerator
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FileStorageTest {
    @Test fun subsequentWritesSurviveReopeningBothStores() {
        val dir = createTempDirectory().toFile()
        try {
            val key = KeyGenerator.getInstance("AES").generateKey()
            val store = CoreStorage(dir) { key }
            val file = dir.resolve("prefs.properties")
            val prefs = SharedPreferences(file)
            for (value in listOf("first", "second")) {
                store.write("profile", value.toByteArray())
                assertTrue(prefs.edit().putString("profile", value).commit())
            }
            assertEquals("second", CoreStorage(dir) { key }.read("profile")?.decodeToString())
            assertEquals("second", SharedPreferences(file).getString("profile", null))
        } finally { dir.deleteRecursively() }
    }
}
