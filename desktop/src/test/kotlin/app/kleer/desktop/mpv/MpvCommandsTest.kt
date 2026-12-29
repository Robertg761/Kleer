package app.kleer.desktop.mpv

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class MpvCommandsTest {
    @Test fun pendingSamplesCollapseWithoutOvertakingButtonsKeysOrOtherKindsOfInput() = runBlocking {
        val calls = mutableListOf<String>()
        val start = CountDownLatch(1)
        val done = CountDownLatch(1)
        val queue = MpvCommands(this) { throw it }
        try {
            queue.submit { assertTrue(start.await(5, TimeUnit.SECONDS)) }
            repeat(1_000) { i -> queue.submit(MpvCommands.Sample.POINTER) { calls += "move $i" } }
            queue.submit { calls += "down" }
            repeat(200) { i -> queue.submit(MpvCommands.Sample.POINTER) { calls += "drag $i" } }
            queue.submit { calls += "up" }
            repeat(50) { i -> queue.submit(MpvCommands.Sample.SEEK) { calls += "seek $i" } }
            queue.submit(MpvCommands.Sample.POINTER) { calls += "move" }
            queue.submit { calls += "key"; done.countDown() }
            start.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("move 999", "down", "drag 199", "up", "seek 49", "move", "key"), calls)
        } finally {
            start.countDown()
            queue.cancel()
            queue.join()
        }
    }

    @Test fun releasingDoesNotWaitOnTheCallerOrRunQueuedCommands() = runBlocking {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val calls = mutableListOf<String>()
        val queue = MpvCommands(this) { throw it }
        queue.submit {
            entered.countDown()
            assertTrue(unblock.await(5, TimeUnit.SECONDS))
            calls += "in flight"
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        queue.submit { calls += "queued" }
        queue.cancel()
        queue.submit { calls += "after release" }
        unblock.countDown()
        queue.join()
        assertEquals(listOf("in flight"), calls)
    }
}
