package app.kleer.platform

import app.kleer.browse.BrowseUiState
import app.kleer.core.MediaItem
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Hands each request from outside the app to [handle], newest first: a request that arrives while the last one is
 * still being handled (waiting for search results) replaces it.
 */
suspend fun receivePlatformRequests(handle: suspend (PlatformRequest) -> Unit) {
    PlatformInbox.pending.filterNotNull().collectLatest { pending ->
        PlatformInbox.consume(pending)
        handle(pending.request)
    }
}

/** How long "play X" waits for Kleer's own search before leaving the viewer on its results. */
const val PLAY_MATCH_WAIT_MS = 10_000L

/** The search for [query] once its results are in (or have stopped coming), and the title it names, if any. */
suspend fun awaitPlayMatch(query: String, state: StateFlow<BrowseUiState>): MediaItem? {
    // A slow addon does not hold the answer back for ever: past the wait, the results already in are used.
    val done = withTimeoutOrNull(PLAY_MATCH_WAIT_MS) {
        state.first { it.query == query && !it.searchLoading && !it.discovering }
    } ?: state.value.takeIf { it.query == query && !it.discovering } ?: return null
    return PlayMatch.best(query, done.searchRows)
}
