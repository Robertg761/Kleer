package app.kleer.core

import com.stremio.core.Storage
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Real configured instances/native profile, with failure confined to Kleer's preference callback. */
class AddonRecoveryIntegrationTest {
    private class Fixture : AutoCloseable {
        val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }.first { File(it, "fixtures/server.py").exists() }
        val server = ProcessBuilder("python3", "-m", "fixtures.server", "--port", "0").directory(root).redirectErrorStream(true).start()
        val base = server.inputStream.bufferedReader().readLine().substringAfter("Fixture server: ")
        val values = ConcurrentHashMap<String, String>()
        val failPreferences = AtomicBoolean(false)
        val blockPreferences = AtomicBoolean(false)
        val retryEntered = CountDownLatch(1)
        val retryGate = CountDownLatch(1)
        val profileWrites = AtomicInteger()
        val storage = object : Storage {
            override fun get(key: String): Storage.Result<String?> = Storage.Result.Ok(values[key])
            override fun set(key: String, value: String?): Storage.Result<Unit> {
                if (key == "kleer_addons") {
                    if (failPreferences.get()) return Storage.Result.Err("fixture-private-storage")
                    if (blockPreferences.get()) { retryEntered.countDown(); check(retryGate.await(10, TimeUnit.SECONDS)) }
                }
                if (value == null) values.remove(key) else values[key] = value
                if (key == "profile") profileWrites.incrementAndGet()
                return Storage.Result.Ok(Unit)
            }
        }
        lateinit var host: NativeCoreHost
        lateinit var core: CoreFacade
        init {
            val profile = NativeCoreHost.start(storage).use { Json.parseToJsonElement(it.snapshot()).jsonObject.obj("ctx").obj("profile") }
            values["profile"] = JsonObject(profile + ("addons" to JsonArray(emptyList()))).toString()
            open()
        }
        fun open() {
            host = NativeCoreHost.start(storage)
            val ownedHost = host
            core = CoreFacade(object : CoreDriver {
                override fun snapshot() = ownedHost.snapshot()
                override fun dispatch(field: String, action: JsonObject) = ownedHost.dispatch(field, action.toString())
                override fun close() = ownedHost.close()
            }, storage = storage)
        }
        fun nativeAddons() = Json.parseToJsonElement(host.snapshot()).jsonObject.obj("ctx").obj("profile").arr("addons")
        fun preferences() = Json.parseToJsonElement(values.getValue("kleer_addons")).jsonObject
        fun visible() = core.state.value.addons.map { it.key to it.enabled }
        fun warning() = core.state.value.errors.any { it.requestKey == "addon-preferences" }
        suspend fun installConfiguredInstances() {
            core.dispatch(CoreCommand.InstallAddon("$base/comet/config-one/manifest.json"))
            core.dispatch(CoreCommand.InstallAddon("$base/comet/config-two/manifest.json"))
            await { core.state.value.addons.size == 2 }
            assertEquals(1, core.state.value.addons.map { it.manifestId }.distinct().size)
        }
        suspend fun verifyProviderOrder(keys: List<String>) {
            core.dispatch(CoreCommand.LoadStreams("series", "kitsu:123", "kitsu:123:7", forceReload = true))
            await { core.state.value.streams.size == keys.size && core.state.value.streams.none { it.loading } }
            assertEquals(keys, core.state.value.streams.map { it.addonKey })
            assertTrue(core.state.value.streams.all { it.streams.isNotEmpty() })
        }
        override fun close() {
            failPreferences.set(false); blockPreferences.set(false); retryGate.countDown()
            core.close(); server.destroy(); server.waitFor()
        }
    }
    @Test fun failedDisableRetryAndReopenPreserveEnabledConfiguredInstances() = failedPreNativeChange(disable = true)
    @Test fun failedNonemptyReorderRetryAndReopenPreserveNativeProviderOrder() = failedPreNativeChange(disable = false)

    private fun failedPreNativeChange(disable: Boolean) = runBlocking {
        assumeTrue(System.getProperty("kleer.nativeHostTest", "false") == "true")
        Fixture().use { fixture ->
            fixture.installConfiguredInstances()
            // Disable also initializes an absent order; verify rollback restores both preference fields.
            if (!disable) fixture.core.dispatch(CoreCommand.ReorderAddons(fixture.core.state.value.addons.map { it.key }))
            val nativeBefore = fixture.nativeAddons()
            val visibleBefore = fixture.visible()
            val preferencesBefore = fixture.preferences()
            val keys = visibleBefore.map { it.first }
            fixture.failPreferences.set(true)
            val rejected = fixture.core.dispatchWithResult(if (disable) CoreCommand.SetAddonEnabled(keys.first(), false) else CoreCommand.ReorderAddons(keys.reversed()))
            assertTrue(rejected is CoreCommandResult.Failure)
            assertTrue(fixture.warning())
            fixture.core.dispatch(CoreCommand.StopPlayback) // Unrelated success must not acknowledge the write.
            assertTrue(fixture.warning())
            assertEquals(visibleBefore, fixture.visible())
            assertEquals(nativeBefore, fixture.nativeAddons())
            assertEquals(preferencesBefore, fixture.preferences())
            assertTrue(fixture.core.dispatchWithResult(CoreCommand.RetryProfilePersistence) is CoreCommandResult.Failure)
            assertTrue(fixture.warning())
            fixture.failPreferences.set(false); fixture.blockPreferences.set(true)
            val writesBefore = fixture.profileWrites.get()
            val retry = async { fixture.core.dispatchWithResult(CoreCommand.RetryProfilePersistence) }
            await { fixture.retryEntered.count == 0L }
            assertFalse(retry.isCompleted)
            assertTrue(fixture.warning())
            fixture.retryGate.countDown()
            assertEquals(CoreCommandResult.Success, retry.await())
            await { fixture.profileWrites.get() > writesBefore && !fixture.warning() }
            assertEquals("Retry must persist the previously coherent preferences", preferencesBefore, fixture.preferences())
            assertEquals(nativeBefore, fixture.nativeAddons())
            assertEquals(visibleBefore, fixture.visible())
            fixture.verifyProviderOrder(keys)
            fixture.core.close()
            fixture.open()
            assertEquals(preferencesBefore, fixture.preferences())
            assertEquals(nativeBefore, fixture.nativeAddons())
            assertEquals(visibleBefore, fixture.visible())
            assertEquals(nativeBefore, Json.parseToJsonElement(fixture.values.getValue("profile")).jsonObject.arr("addons"))
            fixture.verifyProviderOrder(keys)
            assertFalse(fixture.warning())
        }
    }
    @Test fun postNativeInstallWriteFailureKeepsInstalledConfigurationForRetryAndReopen() = runBlocking {
        assumeTrue(System.getProperty("kleer.nativeHostTest", "false") == "true")
        Fixture().use { fixture ->
            fixture.core.dispatch(CoreCommand.InstallAddon("${fixture.base}/comet/config-one/manifest.json"))
            val key = fixture.core.state.value.addons.single().key
            fixture.core.dispatch(CoreCommand.SetAddonEnabled(key, false))
            assertFalse(fixture.core.state.value.addons.single().enabled)
            fixture.failPreferences.set(true)
            assertTrue(fixture.core.dispatchWithResult(CoreCommand.InstallAddon("${fixture.base}/comet/config-one/manifest.json")) is CoreCommandResult.Failure)
            fixture.core.dispatch(CoreCommand.StopPlayback)
            assertTrue(fixture.core.state.value.addons.single().enabled)
            assertTrue(fixture.warning())
            val installed = fixture.nativeAddons()
            fixture.failPreferences.set(false)
            assertEquals(CoreCommandResult.Success, fixture.core.dispatchWithResult(CoreCommand.RetryProfilePersistence))
            assertFalse(fixture.warning())
            assertTrue(fixture.preferences().arr("disabled").isEmpty())
            fixture.core.close(); fixture.open()
            assertEquals(installed, fixture.nativeAddons())
            assertTrue(fixture.core.state.value.addons.single().enabled)
            assertEquals(key, fixture.core.state.value.addons.single().key)
        }
    }
    companion object {
        private suspend fun await(predicate: () -> Boolean) = withTimeout(8_000) { while (!predicate()) delay(20) }
    }
}
