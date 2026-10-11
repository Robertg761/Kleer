package app.kleer.core

import com.stremio.core.Storage
import java.io.File
import java.security.MessageDigest
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test

class ImportedMediaRegistryTest {
    private val hash = "0123456789abcdef0123456789abcdef01234567"
    private class Memory : Storage {
        val values = mutableMapOf<String, String>()
        var fail = false
        override fun get(key: String): Storage.Result<String?> = Storage.Result.Ok(values[key])
        override fun set(key: String, value: String?): Storage.Result<Unit> {
            if (fail) return Storage.Result.Err("secret-storage-path")
            if (value == null) values.remove(key) else values[key] = value
            return Storage.Result.Ok(Unit)
        }
    }
    @Test fun failedRegistrationDoesNotPublishOrOverwritePriorProvenance() {
        val storage = Memory()
        val registry = ImportedMediaRegistry(storage)
        val original = registry.register(hash, 0, "Video", ImportedSource.magnet("magnet:?xt=urn:btih:$hash&tr=https%3A%2F%2Fprivate.invalid%2Fold"))
        storage.fail = true
        assertThrows(CoreStorageException::class.java) { registry.register(hash, 0, "Changed", ImportedSource.magnet("magnet:?xt=urn:btih:$hash&tr=https%3A%2F%2Fprivate.invalid%2Fnew")) }
        assertEquals("Video", registry.entries().single().name)
        assertEquals(original.id, ImportedMediaRegistry(storage).entries().single().id)
        assertFalse(registry.entries().toString().contains("private.invalid"))
    }
    @Test fun metainfoBytesAreOwnedAndBindHashAndSelectedFileBeforeRegistration() {
        val info = ("d6:lengthi4e4:name9:video.mp412:piece lengthi4e6:pieces20:" + "0".repeat(20) + "e").toByteArray()
        val bytes = "d4:info".toByteArray() + info + "e".toByteArray()
        val torrentHash = MessageDigest.getInstance("SHA-1").digest(info).joinToString("") { "%02x".format(it) }
        val source = ImportedSource.torrent(bytes)
        bytes.fill(0)
        val registry = ImportedMediaRegistry(Memory())
        val item = registry.register(torrentHash, 0, "Video", source)
        assertEquals(torrentHash, item.infoHash)
        val returned = (item.source as ImportedSource.Torrent).bytes()
        returned.fill(0)
        assertEquals('d'.code.toByte(), (item.source as ImportedSource.Torrent).bytes()[0])
        assertThrows(IllegalArgumentException::class.java) { registry.register(hash, 0, "Video", source) }
        assertThrows(IllegalArgumentException::class.java) { registry.register(torrentHash, 1, "Video", source) }
    }
    @Test fun forgedMagnetAndAmbiguousOrMalformedMetainfoAreRejectedWithoutWrites() {
        val storage = Memory(); val registry = ImportedMediaRegistry(storage)
        val other = "a".repeat(40)
        assertThrows(IllegalArgumentException::class.java) { registry.register(hash, 0, "Video", ImportedSource.magnet("magnet:?xt=urn:btih:$other")) }
        assertThrows(IllegalArgumentException::class.java) { ImportedSource.magnet("magnet:?xt=urn:btih:$hash&xt=urn:btih:$other") }
        assertThrows(IllegalArgumentException::class.java) { ImportedSource.torrent("d4:infode4:infodee".toByteArray()) }
        assertThrows(IllegalArgumentException::class.java) { ImportedSource.torrent("d4:info".toByteArray()) }
        assertTrue(storage.values.isEmpty())
    }
    @Test fun sameTorrentAndFileHaveStableIdentityAcrossSourcesAndRegistryRestart() {
        val storage = Memory(); val registry = ImportedMediaRegistry(storage)
        val first = registry.register(hash.uppercase(), 2, "First", ImportedSource.magnet("magnet:?xt=urn:btih:${hash.uppercase()}"))
        val again = ImportedMediaRegistry(storage).register(hash, 2, "Second", ImportedSource.magnet("magnet:?xt=urn:btih:$hash&dn=secret"))
        assertEquals(first.id, again.id)
        assertFalse(first.id.contains(hash))
        assertNotEquals(first.id, registry.register(hash, 3, "Third", ImportedSource.magnet("magnet:?xt=urn:btih:$hash")).id)
    }
    @Test fun encryptedRegistrySurvivesRestartWithoutPlaintextProvenance() {
        val dir = java.nio.file.Files.createTempDirectory("kleer-imports").toFile()
        try {
            val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val storage = CoreStorage(dir) { key }
            val source = ImportedSource.magnet("magnet:?xt=urn:btih:$hash&tr=https%3A%2F%2Fprivate.invalid%2Fcredential")
            val item = ImportedMediaRegistry(storage).register(hash, 0, "Private movie", source)
            assertEquals(item.id, ImportedMediaRegistry(storage).entries().single().id)
            val disk = File(dir, ImportedMediaRegistry.KEY).readBytes().toString(Charsets.ISO_8859_1)
            assertFalse(disk.contains("credential")); assertFalse(disk.contains("Private movie")); assertFalse(disk.contains(hash))
        } finally { dir.deleteRecursively() }
    }
    @Test fun boundsRejectWithoutEvictionAndMalformedNumbersOrExcessiveNestingFail() {
        val storage = Memory(); val registry = ImportedMediaRegistry(storage)
        val source = ImportedSource.magnet("magnet:?xt=urn:btih:$hash")
        repeat(ImportedMediaRegistry.MAX_ENTRIES) { registry.register(hash, it, "Video", source) }
        val before = storage.values.toMap()
        assertThrows(ImportCapacityException::class.java) { registry.register(hash, 16, "Overflow", source) }
        assertEquals(before, storage.values)
        assertEquals(16, registry.entries().size)
        assertThrows(IllegalArgumentException::class.java) { ImportedSource.torrent(ByteArray(ImportedSource.MAX_BYTES + 1)) }
        assertThrows(IllegalArgumentException::class.java) { ImportedSource.torrent(("l".repeat(34) + "e".repeat(34)).toByteArray()) }
        listOf("i-0e", "i01e", "i999999999999999999999999e", "03:abc").forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { ImportedSource.torrent(invalid.toByteArray()) }
        }
    }
    @Test fun removingSavedImportDurablyFreesCapacityWithoutDeletingOtherEntries() {
        val storage = Memory(); val registry = ImportedMediaRegistry(storage)
        val source = ImportedSource.magnet("magnet:?xt=urn:btih:$hash")
        val items = (0 until ImportedMediaRegistry.MAX_ENTRIES).map { registry.register(hash, it, "Video $it", source) }
        assertTrue(registry.remove(items[3].id))
        assertEquals(items.filterIndexed { index, _ -> index != 3 }.map { it.id }, ImportedMediaRegistry(storage).entries().map { it.id })
        assertEquals(16, registry.register(hash, 16, "New video", source).let { registry.entries().size })
        assertFalse(registry.remove(items[3].id))
    }
    @Test fun failedRemovalKeepsSavedImportInMemoryAndOnDisk() {
        val storage = Memory(); val registry = ImportedMediaRegistry(storage)
        val source = ImportedSource.magnet("magnet:?xt=urn:btih:$hash")
        val item = registry.register(hash, 0, "Video", source)
        storage.fail = true
        assertThrows(CoreStorageException::class.java) { registry.remove(item.id) }
        assertEquals(item.id, registry.entries().single().id)
        storage.fail = false
        assertEquals(item.id, ImportedMediaRegistry(storage).entries().single().id)
    }
    @Test fun failedImportWriteStaysVisibleAndUnrelatedNativeRetryDoesNotReplayRejectedImport() = runBlocking<Unit> {
        val storage = Memory()
        val core = CoreFacade(object : CoreDriver {
            override fun snapshot() = "{}"
            override fun dispatch(field: String, action: JsonObject) {}
            override fun close() {}
        }, storage = storage)
        try {
            val source = ImportedSource.magnet("magnet:?xt=urn:btih:$hash")
            storage.fail = true
            val failed = core.registerImportedTorrent(hash, 0, "Video", source) as ImportedMediaResult.Failure
            assertEquals(CoreErrorCategory.STORAGE, failed.error.category)
            assertTrue(core.state.value.errors.any { it.requestKey == "import-registry" })
            storage.fail = false
            core.dispatch(CoreCommand.RetryLibraryPersistence)
            assertTrue(core.importedMedia().isEmpty())
            assertFalse(storage.values.containsKey(ImportedMediaRegistry.KEY))
            assertTrue(core.state.value.errors.any { it.requestKey == "import-registry" })
            assertTrue(core.registerImportedTorrent(hash, 0, "Video", source) is ImportedMediaResult.Success)
            assertTrue(core.state.value.errors.none { it.requestKey == "import-registry" })
        } finally { core.close() }
    }
    @Test fun hybridMagnetKeepsExactUriAndCanonicalV1IdentityAcrossEncryptedRestart() {
        val dir = java.nio.file.Files.createTempDirectory("kleer-hybrid-import").toFile()
        try {
            val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val storage = CoreStorage(dir) { key }
            val btih = "xt=urn:btih:${hash.uppercase()}"
            val btmh = "xt=urn:btmh:1220${"a".repeat(64)}"
            listOf("$btih&$btmh", "$btmh&$btih").forEach { topics ->
                val uri = "magnet:?$topics&tr=https%3A%2F%2Fprivate.invalid%2Fa%252Fb&dn=Original+name"
                val source = ImportedSource.magnet(uri)
                val item = ImportedMediaRegistry(storage).register(hash, 3, "Hybrid", source)
                assertEquals(hash, item.infoHash)
                val restored = ImportedMediaRegistry(storage).entries().single()
                assertEquals(item.id, restored.id)
                assertEquals(uri, (restored.source as ImportedSource.Magnet).uri)
            }
        } finally { dir.deleteRecursively() }
    }
    @Test fun hybridSupportStillRejectsAmbiguousV1AndUnsupportedExactTopics() {
        val btih = "xt=urn:btih:$hash"; val btmh = "xt=urn:btmh:1220${"a".repeat(64)}"
        listOf(btmh, "$btih&$btih", "$btih&xt=urn:btih:${"f".repeat(40)}&$btmh",
            "$btih&$btmh&$btmh", "$btih&xt=urn:btmh:1220bad", "$btih&xt=urn:sha1:${"a".repeat(40)}").forEach { topics ->
            assertThrows(IllegalArgumentException::class.java) { ImportedSource.magnet("magnet:?$topics") }
        }
    }
}
