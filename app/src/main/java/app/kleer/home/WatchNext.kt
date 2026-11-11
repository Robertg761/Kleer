package app.kleer.home

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.tv.TvContract
import app.kleer.core.LibraryEntry

/** One card Kleer wants on the Google TV home screen's "Continue watching" row. */
data class WatchNextRow(val key: String, val type: String, val id: String, val title: String, val poster: String?,
    val season: Int?, val episode: Int?, val positionMs: Long, val durationMs: Long, val engagedAt: Long) {
    /**
     * A series whose last episode was finished waits at the first millisecond of the next one. The launcher shows that
     * as the next episode to watch rather than one in progress with an empty bar.
     */
    val nextEpisode: Boolean get() = type == "series" && positionMs <= 1
}

/** A card of ours already stored by the TV provider. */
data class StoredWatchNext(val rowId: Long, val key: String, val positionMs: Long, val engagedAt: Long, val browsable: Boolean)

data class WatchNextPlan(val inserts: List<WatchNextRow>, val updates: List<Pair<Long, WatchNextRow>>, val deletes: List<Long>)

object WatchNext {
    const val ACTION_RESUME = "app.kleer.action.RESUME"
    const val EXTRA_TYPE = "app.kleer.extra.TYPE"
    const val EXTRA_ID = "app.kleer.extra.ID"
    private const val LIMIT = 8
    private val numbered = Regex(""":(\d{1,4}):(\d{1,5})$""")

    /** Titles in progress, most recent first. The launcher needs a known length to draw progress, so others are left out. */
    fun rows(library: List<LibraryEntry>): List<WatchNextRow> = library.asSequence()
        .filter { it.canResume && it.durationMs > 0 && it.type in setOf("movie", "series") && it.id.isNotBlank() && it.name.isNotBlank() }
        .sortedByDescending { it.modifiedAt }.take(LIMIT).map { entry ->
            val match = if (entry.type == "series") entry.videoId?.let(numbered::find) else null
            WatchNextRow("${entry.type}:${entry.id}", entry.type, entry.id, entry.name, entry.poster?.takeIf { it.startsWith("https://") },
                match?.groupValues?.get(1)?.toIntOrNull(), match?.groupValues?.get(2)?.toIntOrNull(),
                entry.positionMs, entry.durationMs, entry.modifiedAt)
        }.toList()

    /**
     * What to change so the stored cards match [wanted]. A card the viewer removed from the row stays
     * removed until they watch more of that title.
     */
    fun plan(stored: List<StoredWatchNext>, wanted: List<WatchNextRow>): WatchNextPlan {
        val inserts = mutableListOf<WatchNextRow>(); val updates = mutableListOf<Pair<Long, WatchNextRow>>(); val deletes = mutableListOf<Long>()
        val byKey = stored.groupBy { it.key }
        wanted.forEach { row ->
            val existing = byKey[row.key].orEmpty()
            existing.drop(1).forEach { deletes += it.rowId }
            val current = existing.firstOrNull()
            val unchanged = current != null && current.positionMs == row.positionMs && current.engagedAt == row.engagedAt
            when {
                current == null -> inserts += row
                unchanged -> Unit
                current.browsable -> updates += current.rowId to row
                else -> { deletes += current.rowId; inserts += row }
            }
        }
        val keys = wanted.mapTo(HashSet()) { it.key }
        stored.filter { it.key !in keys }.forEach { deletes += it.rowId }
        return WatchNextPlan(inserts, updates, deletes)
    }

    /** Brings the launcher row in line with the library. Safe to call on devices without a TV provider. */
    fun publish(context: Context, library: List<LibraryEntry>) {
        runCatching {
            val resolver = context.contentResolver
            val uri = TvContract.WatchNextPrograms.CONTENT_URI
            val stored = resolver.query(uri, arrayOf(TvContract.WatchNextPrograms._ID,
                TvContract.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID,
                TvContract.WatchNextPrograms.COLUMN_LAST_PLAYBACK_POSITION_MILLIS,
                TvContract.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS,
                TvContract.WatchNextPrograms.COLUMN_BROWSABLE), null, null, null)?.use { cursor ->
                buildList<StoredWatchNext> {
                    while (cursor.moveToNext()) add(StoredWatchNext(cursor.getLong(0), cursor.getString(1).orEmpty(),
                        cursor.getLong(2), cursor.getLong(3), cursor.getInt(4) != 0))
                }
            } ?: return@runCatching
            val plan = plan(stored, rows(library))
            plan.deletes.forEach { resolver.delete(ContentUris.withAppendedId(uri, it), null, null) }
            plan.updates.forEach { (rowId, row) -> resolver.update(ContentUris.withAppendedId(uri, rowId), values(context, row), null, null) }
            plan.inserts.forEach { resolver.insert(uri, values(context, it)) }
        }
    }

    private fun values(context: Context, row: WatchNextRow) = ContentValues().apply {
        put(TvContract.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID, row.key)
        put(TvContract.WatchNextPrograms.COLUMN_WATCH_NEXT_TYPE, if (row.nextEpisode) TvContract.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT
            else TvContract.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE)
        put(TvContract.WatchNextPrograms.COLUMN_TYPE, when {
            row.type == "movie" -> TvContract.WatchNextPrograms.TYPE_MOVIE
            row.episode != null -> TvContract.WatchNextPrograms.TYPE_TV_EPISODE
            else -> TvContract.WatchNextPrograms.TYPE_TV_SERIES
        })
        put(TvContract.WatchNextPrograms.COLUMN_TITLE, row.title)
        row.season?.let { put(TvContract.WatchNextPrograms.COLUMN_SEASON_DISPLAY_NUMBER, it.toString()) }
        row.episode?.let { put(TvContract.WatchNextPrograms.COLUMN_EPISODE_DISPLAY_NUMBER, it.toString()) }
        row.poster?.let {
            put(TvContract.WatchNextPrograms.COLUMN_POSTER_ART_URI, it)
            put(TvContract.WatchNextPrograms.COLUMN_POSTER_ART_ASPECT_RATIO, TvContract.WatchNextPrograms.ASPECT_RATIO_2_3)
        }
        put(TvContract.WatchNextPrograms.COLUMN_LAST_PLAYBACK_POSITION_MILLIS, row.positionMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        put(TvContract.WatchNextPrograms.COLUMN_DURATION_MILLIS, row.durationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        put(TvContract.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS, row.engagedAt)
        put(TvContract.WatchNextPrograms.COLUMN_INTENT_URI, Intent(ACTION_RESUME).setClassName(context, "app.kleer.MainActivity")
            .putExtra(EXTRA_TYPE, row.type).putExtra(EXTRA_ID, row.id).toUri(Intent.URI_INTENT_SCHEME))
    }

    /** The title a launcher card asked to resume, as type and id. */
    fun read(intent: Intent?): Pair<String, String>? {
        if (intent?.action != ACTION_RESUME) return null
        val type = intent.getStringExtra(EXTRA_TYPE)?.takeIf { it == "movie" || it == "series" } ?: return null
        val id = intent.getStringExtra(EXTRA_ID)?.takeIf { it.isNotBlank() && it.length <= 256 } ?: return null
        return type to id
    }
}
