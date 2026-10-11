package app.kleer.core

import com.stremio.core.Storage
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.*

/** Owned reopen material; constructors validate without fetching or logging private input. */
sealed class ImportedSource private constructor(internal val canonicalHash: String, internal val fileCount: Int?) {
    class Magnet internal constructor(val uri: String, hash: String) : ImportedSource(hash, null)
    class Torrent internal constructor(bytes: ByteArray, hash: String, files: Int) : ImportedSource(hash, files) {
        private val owned = bytes.copyOf()
        fun bytes(): ByteArray = owned.copyOf()
    }
    final override fun toString() = "ImportedSource([private])"
    internal fun json(): JsonObject = when (this) {
        is Magnet -> obj("kind" to "magnet", "value" to uri)
        is Torrent -> obj("kind" to "torrent", "value" to Base64.getEncoder().encodeToString(bytes()))
    }
    companion object {
        const val MAX_BYTES = 8 * 1024 * 1024
        fun magnet(uri: String): ImportedSource = sanitized {
            require(uri.toByteArray(Charsets.UTF_8).size <= MAX_BYTES && uri.startsWith("magnet:?", true))
            require(!uri.contains('#') && uri.none { it.code < 32 })
            val topics = uri.substringAfter('?').split('&').map { parameter ->
                URLDecoder.decode(parameter.substringBefore('='), "UTF-8") to URLDecoder.decode(parameter.substringAfter('=', ""), "UTF-8")
            }.filter { it.first == "xt" }.map { it.second }
            val v1 = topics.filter { it.startsWith("urn:btih:", true) }
            val v2 = topics.filter { it.matches(Regex("urn:btmh:1220[0-9a-f]{64}", RegexOption.IGNORE_CASE)) }
            // Hybrid torrents may carry one SHA-256 BTMH alongside their unambiguous v1 identity.
            // Preserve the URI verbatim; reject duplicate/unknown topics instead of silently discarding them.
            require(v1.size == 1 && v2.size <= 1 && topics.size == v1.size + v2.size)
            val value = v1.single().substring(9)
            val hash = when {
                value.matches(Regex("[0-9a-fA-F]{40}")) -> value.lowercase()
                value.matches(Regex("[A-Za-z2-7]{32}")) -> {
                    var buffer = 0; var bits = 0; val decoded = ArrayList<Byte>(20)
                    value.uppercase().forEach { character ->
                        val digit = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".indexOf(character)
                        buffer = (buffer shl 5) or digit; bits += 5
                        if (bits >= 8) { bits -= 8; decoded += (buffer shr bits).toByte() }
                    }
                    decoded.toByteArray().hex()
                }
                else -> throw IllegalArgumentException()
            }
            Magnet(uri, hash)
        }
        fun torrent(bytes: ByteArray): ImportedSource = sanitized {
            require(bytes.isNotEmpty() && bytes.size <= MAX_BYTES)
            val owned = bytes.copyOf()
            val parsed = TorrentIdentityParser(owned).parse()
            Torrent(owned, parsed.first, parsed.second)
        }
        internal fun fromJson(value: JsonObject): ImportedSource = when (value.str("kind")) {
            "magnet" -> magnet(requireNotNull(value.str("value")))
            "torrent" -> torrent(Base64.getDecoder().decode(requireNotNull(value.str("value"))))
            else -> throw IllegalArgumentException("Invalid import source")
        }
        private inline fun <T> sanitized(block: () -> T): T = try { block() }
            catch (_: Exception) { throw IllegalArgumentException("Invalid import source") }
    }
}

/** Facade-issued token. Public fields are read-only; raw stream JSON cannot create this origin. */
class ImportedMedia internal constructor(val id: String, val name: String, val infoHash: String,
    val fileIndex: Int, val source: ImportedSource) {
    override fun toString() = "ImportedMedia([private])"
    internal fun descriptor() = StreamDescriptor(IMPORT_ADDON_KEY, obj("infoHash" to infoHash, "fileIdx" to fileIndex))
    internal fun metadata() = obj("id" to id, "type" to "other", "name" to name,
        "videos" to JsonArray(listOf(obj("id" to id, "title" to name))))
    internal fun json() = obj("id" to id, "name" to name, "hash" to infoHash, "file" to fileIndex, "source" to source.json())
}

sealed interface ImportedMediaResult {
    class Success(val media: ImportedMedia) : ImportedMediaResult { override fun toString() = "ImportedMediaResult.Success([private])" }
    data class Failure(val error: CoreError) : ImportedMediaResult
}

internal const val IMPORT_BASE = "kleer-import://local/"
internal const val IMPORT_ADDON_KEY = "kleer-private-import"
internal fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

/** A distinct capacity outcome so callers can offer saved-import removal. */
class ImportCapacityException : IllegalArgumentException("Saved import limit reached")

/** Synchronous durable provenance acknowledgement. Failed writes never change the live registry. */
internal class ImportedMediaRegistry(private val storage: Storage) {
    private var items: List<ImportedMedia> = load()
    @Synchronized fun entries(): List<ImportedMedia> = items.toList()
    @Synchronized fun register(hash: String, file: Int, name: String, source: ImportedSource): ImportedMedia {
        val item = validated(hash, file, name, source)
        val next = items.filterNot { it.id == item.id } + item
        persist(next)
        return item
    }
    /** A missing ID is already removed. A failed durable write retains the live entry. */
    @Synchronized fun remove(id: String): Boolean {
        if (items.none { it.id == id }) return false
        persist(items.filterNot { it.id == id })
        return true
    }
    @Synchronized fun requireCurrent(media: ImportedMedia): ImportedMedia = items.firstOrNull { it.id == media.id && it.json() == media.json() }
        ?: throw IllegalArgumentException("Import is no longer registered")
    private fun persist(next: List<ImportedMedia>) {
        if (next.size > MAX_ENTRIES) throw ImportCapacityException()
        val encoded = obj("version" to 1, "items" to JsonArray(next.map { it.json() })).toString()
        if (encoded.toByteArray(Charsets.UTF_8).size > MAX_REGISTRY_BYTES) throw ImportCapacityException()
        try { if (storage.set(KEY, encoded) is Storage.Result.Err) throw CoreStorageException() }
        catch (_: Exception) { throw CoreStorageException() }
        items = next
    }
    private fun load(): List<ImportedMedia> = try {
        val stored = when (val result = storage.get(KEY)) {
            is Storage.Result.Ok -> result.value ?: return emptyList()
            is Storage.Result.Err -> throw CoreStorageException()
        }
        require(stored.toByteArray(Charsets.UTF_8).size <= MAX_REGISTRY_BYTES)
        val json = Json.parseToJsonElement(stored).jsonObject
        require(json.long("version") == 1L)
        val rows = requireNotNull(json["items"] as? JsonArray); require(rows.size <= MAX_ENTRIES)
        val restored = rows.map { value ->
            val row = value.jsonObject
            val file = requireNotNull((row["file"] as? JsonPrimitive)?.intOrNull)
            validated(requireNotNull(row.str("hash")), file, requireNotNull(row.str("name")), ImportedSource.fromJson(row.obj("source")))
                .also { require(it.id == row.str("id")) }
        }
        require(restored.map { it.id }.distinct().size == restored.size)
        restored
    } catch (_: Exception) { throw CoreStorageException() }
    private fun validated(hash: String, file: Int, name: String, source: ImportedSource): ImportedMedia {
        require(hash.matches(Regex("[0-9a-fA-F]{40}")) && hash.lowercase() == source.canonicalHash)
        require(file in 0..65535 && (source.fileCount == null || file < source.fileCount))
        require(name.length in 1..512)
        val safeName = SafeDiagnostics.displayText(name).filter { it.code >= 32 }.take(512).ifBlank { "Imported video" }
        val canonical = hash.lowercase()
        val id = "kleer-import:" + MessageDigest.getInstance("SHA-256").digest("$canonical:$file".toByteArray()).hex()
        return ImportedMedia(id, safeName, canonical, file, source)
    }
    companion object {
        const val KEY = "kleer_imports_v1"
        const val MAX_ENTRIES = 16
        const val MAX_REGISTRY_BYTES = 32 * 1024 * 1024
    }
}

/** Strict bounded bencode scan. Hash the exact info slice, never a re-encoding. */
private class TorrentIdentityParser(private val bytes: ByteArray) {
    private var at = 0
    private var nodes = 0
    private data class Node(val start: Int, val end: Int, val number: Long? = null,
        val text: ByteArray? = null, val list: List<Node>? = null, val dict: Map<String, Node>? = null)
    fun parse(): Pair<String, Int> {
        val root = read(0); require(at == bytes.size)
        val info = requireNotNull(root.dict?.get("info")); val map = requireNotNull(info.dict)
        val name = requireNotNull(map["name"]?.text); require(name.isNotEmpty())
        val files = map["files"]
        var total = 0L
        val count = if (files == null) {
            total = requireNotNull(map["length"]?.number); require(total >= 0); 1
        } else {
            require(map["length"] == null)
            val list = requireNotNull(files.list); require(list.isNotEmpty() && list.size <= 65536)
            list.forEach { file ->
                val fields = requireNotNull(file.dict)
                val length = requireNotNull(fields["length"]?.number); require(length >= 0)
                total = Math.addExact(total, length)
                val path = requireNotNull(fields["path"]?.list); require(path.isNotEmpty())
                path.forEach { require(it.text?.isNotEmpty() == true) }
            }
            list.size
        }
        val pieceLength = requireNotNull(map["piece length"]?.number); require(pieceLength > 0)
        val pieces = requireNotNull(map["pieces"]?.text)
        require(pieces.size % 20 == 0)
        val expectedPieces = total / pieceLength + if (total % pieceLength == 0L) 0 else 1
        require(expectedPieces == (pieces.size / 20).toLong())
        return MessageDigest.getInstance("SHA-1").digest(bytes.copyOfRange(info.start, info.end)).hex() to count
    }
    private fun read(depth: Int): Node {
        require(depth <= 32 && ++nodes <= 100_000 && at < bytes.size)
        val start = at
        return when (bytes[at].toInt().toChar()) {
            'i' -> {
                at++; val end = indexOf('e')
                val value = bytes.copyOfRange(at, end).toString(Charsets.US_ASCII)
                require(value.matches(Regex("0|-?[1-9][0-9]{0,18}")))
                val number = value.toLong(); at = end + 1; Node(start, at, number = number)
            }
            'l' -> {
                at++; val list = mutableListOf<Node>()
                while (peek() != 'e') list += read(depth + 1)
                at++; Node(start, at, list = list)
            }
            'd' -> {
                at++; val dict = linkedMapOf<String, Node>(); var previous: ByteArray? = null
                while (peek() != 'e') {
                    val key = requireNotNull(read(depth + 1).text)
                    previous?.let { require(compare(it, key) < 0) }; previous = key
                    // ISO-8859-1 is a reversible one-byte key mapping; no UTF-8 replacement collisions.
                    val name = key.toString(Charsets.ISO_8859_1)
                    require(name !in dict); dict[name] = read(depth + 1)
                }
                at++; Node(start, at, dict = dict)
            }
            in '0'..'9' -> {
                val colon = indexOf(':'); require(colon - at <= 8)
                val digits = bytes.copyOfRange(at, colon).toString(Charsets.US_ASCII)
                require(digits.matches(Regex("0|[1-9][0-9]*")))
                val length = digits.toInt(); at = colon + 1
                require(length <= bytes.size - at)
                val text = bytes.copyOfRange(at, at + length); at += length; Node(start, at, text = text)
            }
            else -> throw IllegalArgumentException()
        }
    }
    private fun peek(): Char { require(at < bytes.size); return bytes[at].toInt().toChar() }
    private fun indexOf(char: Char): Int {
        var cursor = at
        while (cursor < bytes.size && bytes[cursor] != char.code.toByte()) cursor++
        require(cursor < bytes.size); return cursor
    }
    private fun compare(a: ByteArray, b: ByteArray): Int {
        for (index in 0 until minOf(a.size, b.size)) {
            val difference = (a[index].toInt() and 255) - (b[index].toInt() and 255)
            if (difference != 0) return difference
        }
        return a.size.compareTo(b.size)
    }
}
