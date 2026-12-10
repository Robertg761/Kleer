package app.kleer.features

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Where each Real-Debrid file was left, on this device only (never synced, never in Continue watching). Keyed by a
 * stable id of the file (`torrent id:file id`), newest first, at most [LIMIT] files. [read] and [write] hold the
 * stored text (an AppSettings string in the app, memory in tests); it holds ids and positions, no names or links.
 */
internal class RealDebridResume(private val read: () -> String?, private val write: (String) -> Unit) {
    class Place(val positionMs: Long, val durationMs: Long) {
        /** Ninety per cent in, or under three minutes left: the app's usual "finished". */
        val finished: Boolean get() = durationMs > 0 && (positionMs >= durationMs * 9 / 10 || durationMs - positionMs < 180_000)
        val resumable: Boolean get() = positionMs >= 30_000 && !finished
    }

    fun place(fileId: String): Place? = entries()[fileId]

    fun record(fileId: String, positionMs: Long, durationMs: Long) {
        if (positionMs < 0 || durationMs < 0) return
        val next = LinkedHashMap<String, Place>()
        next[fileId] = Place(positionMs, durationMs)
        for ((id, place) in entries()) if (id != fileId && next.size < LIMIT) next[id] = place
        write(JsonArray(next.map { (id, p) -> JsonArray(listOf(JsonPrimitive(id), JsonPrimitive(p.positionMs), JsonPrimitive(p.durationMs))) }).toString())
    }

    fun forget(fileId: String) {
        val left = entries().filterKeys { it != fileId }
        write(JsonArray(left.map { (id, p) -> JsonArray(listOf(JsonPrimitive(id), JsonPrimitive(p.positionMs), JsonPrimitive(p.durationMs))) }).toString())
    }

    private fun entries(): LinkedHashMap<String, Place> {
        val result = LinkedHashMap<String, Place>()
        val array = runCatching { Json.parseToJsonElement(read() ?: return result) as? JsonArray }.getOrNull() ?: return result
        for (item in array) {
            val row = item as? JsonArray ?: continue
            val id = (row.getOrNull(0) as? JsonPrimitive)?.content ?: continue
            val position = (row.getOrNull(1) as? JsonPrimitive)?.longOrNull ?: continue
            val duration = (row.getOrNull(2) as? JsonPrimitive)?.longOrNull ?: continue
            if (result.size < LIMIT) result.putIfAbsent(id, Place(position, duration))
        }
        return result
    }

    companion object {
        const val LIMIT = 200
        fun fileId(torrentId: String, fileId: Int) = "$torrentId:$fileId"
    }
}
