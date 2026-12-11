package app.kleer.features

import app.kleer.ui.TvShellDriver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Final review: in the app the browse model (and with it Home's "From your Simkl watchlist" row) is made before the
 * feature modules start, and SimklSync.start sets the watchlist cache only then. The row must follow the cache set
 * after it was made; it used to keep reading the empty stand-in it saw first, so the row never showed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SimklWatchlistRowTest {
    @Test fun theRowFollowsTheCacheSetAfterHomeBegan() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val before = SimklWatchlistRuntime.cache
        try {
            val env = ContentFilterEnv(TvShellDriver.standInCore(), scope, null)
            val live = SimklWatchlistRow.create(env) // Home first, as BrowseViewModel does
            val cache = SimklWatchlistCache(null)
            SimklWatchlistRuntime.cache = cache // then the modules start (SimklSync.start)
            cache.lists.value = mapOf(env.profileId() to listOf(SimklTitle("tt0000001", "movie", "A", null, null)))
            withTimeout(5_000) { live.active.first { it } }
            assertEquals(listOf(SimklRowName), live.apply(emptyList()).map { it.name })
        } finally {
            SimklWatchlistRuntime.cache = before
            scope.cancel()
        }
    }
}
