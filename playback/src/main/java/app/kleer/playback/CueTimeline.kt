package app.kleer.playback

/**
 * Time-indexed view of possibly overlapping subtitle cues. Overlapping entries are merged, so a
 * query returns every item active at that instant in start order. Built once, queried per frame.
 */
internal class CueTimeline<T> private constructor(private val starts: LongArray, private val ends: LongArray,
    private val segments: List<List<T>>) {
    class Entry<T>(val startUs: Long, val endUs: Long, val items: List<T>)

    val isEmpty: Boolean get() = segments.isEmpty()
    val size: Int get() = segments.size

    /** Items visible at [timeUs]; the same list instance is returned for the whole segment. */
    fun at(timeUs: Long): List<T> {
        val index = segmentIndex(timeUs)
        return if (index >= 0) segments[index] else emptyList()
    }

    /** First time strictly after [timeUs] at which the visible items change, or null. */
    fun nextChangeAfter(timeUs: Long): Long? {
        val index = segmentIndex(timeUs)
        if (index >= 0) return ends[index]
        // Between segments: the next segment start, if any.
        var low = 0
        var high = starts.size - 1
        var answer: Long? = null
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (starts[mid] > timeUs) { answer = starts[mid]; high = mid - 1 } else low = mid + 1
        }
        return answer
    }

    private fun segmentIndex(timeUs: Long): Int {
        var low = 0
        var high = starts.size - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            when {
                timeUs < starts[mid] -> high = mid - 1
                timeUs >= ends[mid] -> low = mid + 1
                else -> return mid
            }
        }
        return -1
    }

    companion object {
        fun <T> build(entries: List<Entry<T>>): CueTimeline<T> {
            val valid = entries.withIndex().filter { (_, entry) ->
                entry.endUs > entry.startUs && entry.items.isNotEmpty()
            }
            if (valid.isEmpty()) return CueTimeline(LongArray(0), LongArray(0), emptyList())
            val boundaries = valid.flatMap { listOf(it.value.startUs, it.value.endUs) }.distinct().sorted()
            val ordered = valid.sortedWith(compareBy({ it.value.startUs }, { it.index }))
            val starts = ArrayList<Long>()
            val ends = ArrayList<Long>()
            val segments = ArrayList<List<T>>()
            // Sweep boundaries, keeping the start-ordered entries active in each half-open interval.
            val active = ArrayList<IndexedValue<Entry<T>>>()
            var next = 0
            for (position in 0 until boundaries.size - 1) {
                val from = boundaries[position]
                val to = boundaries[position + 1]
                active.removeAll { it.value.endUs <= from }
                while (next < ordered.size && ordered[next].value.startUs <= from) {
                    if (ordered[next].value.endUs > from) active += ordered[next]
                    next++
                }
                if (active.isEmpty()) continue
                val items = active.flatMap { it.value.items }
                // Merge adjacent intervals that show identical items.
                if (segments.isNotEmpty() && ends.last() == from && segments.last() == items) {
                    ends[ends.size - 1] = to
                } else {
                    starts += from; ends += to; segments += items
                }
            }
            return CueTimeline(starts.toLongArray(), ends.toLongArray(), segments)
        }
    }
}
