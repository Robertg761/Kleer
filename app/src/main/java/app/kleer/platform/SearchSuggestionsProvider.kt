package app.kleer.platform

import android.app.SearchManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.provider.BaseColumns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Answers the TV's own search with Kleer's titles (see [TitleSearch]). Read-only, quick, and never fatal: whatever
 * goes wrong, the answer is an empty list.
 */
class SearchSuggestionsProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
        sortOrder: String?): Cursor = query(uri, projection, selection, selectionArgs, sortOrder, null)

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
        sortOrder: String?, cancellationSignal: CancellationSignal?): Cursor {
        val cursor = MatrixCursor(COLUMNS)
        runCatching {
            if (uri.pathSegments.firstOrNull() != SearchManager.SUGGEST_URI_PATH_QUERY) return cursor
            // The framework passes the typed text as the last path segment, or as the selection's argument.
            val text = selectionArgs?.firstOrNull()?.takeIf { it.isNotBlank() }
                ?: uri.pathSegments.getOrNull(1)?.takeIf { it != SearchManager.SUGGEST_URI_PATH_QUERY }
                ?: return cursor
            val limit = (uri.getQueryParameter(SearchManager.SUGGEST_PARAMETER_LIMIT)?.toIntOrNull() ?: TitleSearch.MAX_RESULTS)
                .coerceIn(1, TitleSearch.MAX_RESULTS)
            if (cancellationSignal?.isCanceled == true) return cursor
            val matches = lookup(text, limit, cancellationSignal)
            matches.forEachIndexed { index, match -> cursor.addRow(row(index.toLong(), match)) }
        }
        return cursor
    }

    private fun lookup(text: String, limit: Int, cancellationSignal: CancellationSignal?): List<TitleMatch> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val work = scope.async { search.find(text, limit) }
            cancellationSignal?.setOnCancelListener { scope.cancel() }
            return runBlocking { withTimeoutOrNull(budgetMs) { runCatching { work.await() }.getOrNull() } }.orEmpty()
        } finally {
            cancellationSignal?.setOnCancelListener(null)
            scope.cancel()
        }
    }

    override fun getType(uri: Uri): String? =
        if (uri.pathSegments.firstOrNull() == SearchManager.SUGGEST_URI_PATH_QUERY) SearchManager.SUGGEST_MIME_TYPE else null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        /** Replaced in tests with recorded answers. */
        @Volatile internal var search: TitleSearch = TitleSearch.shared
        /** The longest the TV waits on Kleer for one query. */
        @Volatile internal var budgetMs: Long = 3_000L

        val COLUMNS = arrayOf(BaseColumns._ID, SearchManager.SUGGEST_COLUMN_TEXT_1, SearchManager.SUGGEST_COLUMN_TEXT_2,
            SearchManager.SUGGEST_COLUMN_RESULT_CARD_IMAGE, SearchManager.SUGGEST_COLUMN_CONTENT_TYPE,
            SearchManager.SUGGEST_COLUMN_IS_LIVE, SearchManager.SUGGEST_COLUMN_PRODUCTION_YEAR, SearchManager.SUGGEST_COLUMN_DURATION,
            SearchManager.SUGGEST_COLUMN_INTENT_ACTION, SearchManager.SUGGEST_COLUMN_INTENT_DATA,
            SearchManager.SUGGEST_COLUMN_INTENT_DATA_ID, SearchManager.SUGGEST_COLUMN_SHORTCUT_ID)

        /**
         * One result. Its link opens the title in Kleer: kleer://title plus "/type:id" (the framework appends the id).
         * Cinemeta's search answer has no running time; 0 says it is unknown.
         */
        internal fun row(rowId: Long, match: TitleMatch): Array<Any?> = arrayOf(rowId, match.name,
            listOfNotNull(if (match.type == "movie") "Movie" else "Series", match.year?.toString()).joinToString(" · "),
            match.poster, "video/*", 0, match.year, 0L,
            Intent.ACTION_VIEW, "${SearchIntents.SCHEME}://${SearchIntents.TITLE_HOST}", "${match.type}:${match.id}",
            SearchManager.SUGGEST_NEVER_MAKE_SHORTCUT)
    }
}
