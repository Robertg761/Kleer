package app.kleer.core
import java.nio.file.Files
import javax.crypto.KeyGenerator
import org.junit.Assert.*
import org.junit.Test
import kotlin.test.assertContentEquals
class CoreStorageJvmTest {
    @Test fun encryptedBytesSurviveReopeningAndRejectTampering() {
        val dir = Files.createTempDirectory("core-encrypted").toFile()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val original = "fixture-secret-token".toByteArray()
        try {
            CoreStorage(dir) { key }.write("profile", original)
            val storage = CoreStorage(dir) { key }
            storage.write("empty", byteArrayOf())
            assertContentEquals(byteArrayOf(), storage.read("empty"))
            storage.write("other", "other-value".toByteArray())
            dir.resolve("other").writeBytes(dir.resolve("profile").readBytes())
            assertThrows(CoreStorageException::class.java) { storage.read("other") }
            assertContentEquals(original, storage.read("profile"))
            assertTrue(dir.listFiles()!!.all { !it.readBytes().toString(Charsets.ISO_8859_1).contains("fixture-secret-token") })
            val file = dir.resolve("profile")
            val data = file.readBytes(); data[data.lastIndex] = (data.last().toInt() xor 1).toByte(); file.writeBytes(data)
            assertThrows(CoreStorageException::class.java) { storage.read("profile") }
            storage.write("profile", null)
            assertNull(storage.read("profile"))
        } finally { dir.deleteRecursively() }
    }
}
