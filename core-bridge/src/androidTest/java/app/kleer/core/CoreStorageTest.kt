package app.kleer.core
import androidx.test.core.app.ApplicationProvider
import android.content.Context
import org.junit.Test
import org.junit.Assert.*
import kotlin.test.assertContentEquals
class CoreStorageTest {
    @Test fun keystoreCiphertextSurvivesReopeningWithoutPlaintextToken() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val original = "fixture-secret-token".toByteArray()
        CoreStorage(context).write("instrumentation_private", original)
        val storage = CoreStorage(context)
        try {
            assertContentEquals(original, storage.read("instrumentation_private"))
            val file = java.io.File(context.noBackupFilesDir, "kleer-core/instrumentation_private")
            assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains("fixture-secret-token"))
        } finally { storage.write("instrumentation_private", null) }
    }
}
