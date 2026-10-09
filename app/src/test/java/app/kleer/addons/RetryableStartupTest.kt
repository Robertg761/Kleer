package app.kleer.addons

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class RetryableStartupTest {
    @Test fun explicitRetryReplacesFailedStartupAndRetainsSuccessfulOwner() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var attempts = 0
        val startup = RetryableStartup(scope) { if (++attempts == 1) error("synthetic failure") else "owner" }
        val failed = startup.get()
        try { failed.await(); fail() } catch (_: IllegalStateException) { }
        assertSame(failed, startup.get())
        val ready = startup.get(retryFailed = true)
        assertEquals("owner", ready.await())
        assertSame(ready, startup.get(retryFailed = true))
        assertEquals(2, attempts)
        scope.cancel()
    }
    @Test fun retryCannotCancelOrReplaceLiveStartup() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val gate = CompletableDeferred<String>()
        val startup = RetryableStartup(scope) { gate.await() }
        val live = startup.get()
        assertSame(live, startup.get(retryFailed = true))
        gate.complete("live owner")
        assertEquals("live owner", live.await())
        assertSame(live, startup.get(retryFailed = true))
        scope.cancel()
    }
}
