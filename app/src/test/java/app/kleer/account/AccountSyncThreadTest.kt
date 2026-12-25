package app.kleer.account

import app.kleer.core.account.AccountClient
import app.kleer.core.account.AccountConfig
import app.kleer.core.account.AccountSync
import app.kleer.core.account.HttpTransport
import app.kleer.ui.TvShellDriver
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The account sync is called from the screens' own (main-thread) scope. Android refuses a network call on the main
 * thread, and the refusal is not an IOException, so the viewer only ever saw "Something went wrong. Try again.":
 * that is what asking for an email sign-in code did until 2026-12-07.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AccountSyncThreadTest {
    private val config = AccountConfig("https://standin.test", "test", "https://web.test")

    @Test fun tvPollFailureReturnsToSignInWithAnError() {
        val core = TvShellDriver.standInCore()
        var polled = false
        val transport = HttpTransport { url, _, _ ->
            if (url.endsWith("tv/start")) 200 to """{"result":{"code":"TEST","pollSecret":"secret","url":"https://web.test"}}"""
            else { polled = url.endsWith("tv/poll"); 503 to "{}" }
        }
        try {
            runBlocking {
                val account = AccountController(this, AccountSync(core, AccountClient(config, transport), "test"), true, 1)
                try {
                    account.showTvCode()
                    val failed = withTimeout(5_000) { account.state.first { it.message != null } }
                    assertTrue(polled)
                    assertEquals(AccountStep.Start, failed.step)
                    assertEquals(AccountMessage.Tone.Error, failed.message?.tone)
                } finally { coroutineContext.cancelChildren() }
            }
        } finally { core.close() }
    }

    @Test fun askingForASignInCodeNeverUsesTheCallersThread() {
        val core = TvShellDriver.standInCore()
        val threads = CopyOnWriteArrayList<Thread>()
        val transport = HttpTransport { _, _, _ -> threads += Thread.currentThread(); 200 to "{}" }
        val sync = AccountSync(core, AccountClient(config, transport), "test")
        try {
            val caller = Thread.currentThread()
            runBlocking { sync.requestCode("someone@example.com") }
            assertTrue("the service was asked", threads.isNotEmpty())
            assertTrue("asked on the caller's thread", threads.none { it === caller })
        } finally { core.close() }
    }

    /** A service that fails the "what is unsent?" question must not make signing out impossible. */
    @Test fun signingOutIsStillOfferedWhenTheUnsentCheckFails() {
        val core = TvShellDriver.standInCore(signedInAs = "someone@example.com")
        val transport = HttpTransport { url, _, _ ->
            if (url.endsWith("library/unsent")) 500 to """{"error":{"code":500,"message":"Unavailable"}}""" else 200 to """{"result":{}}"""
        }
        val sync = AccountSync(core, AccountClient(config, transport), "test")
        try {
            val result = runBlocking { sync.signOut(force = false) }
            assertEquals(AccountSync.SignOutResult.Unsent(0, false), result)
        } finally { core.close() }
    }
}
