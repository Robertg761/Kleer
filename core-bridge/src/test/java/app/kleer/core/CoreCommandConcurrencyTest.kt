package app.kleer.core

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** The native model has one slot each for addon details, title details and the player. */
class CoreCommandConcurrencyTest {
    private val url = "https://provider.test/manifest.json"
    private fun start(id: String = "tt1") = CoreCommand.StartPlayback(
        SelectedStream("movie", id, StreamDescriptor(opaqueKey(url), obj("url" to "https://media.test/$id")), 0, id), id)

    private inner class Driver : CoreDriver {
        val loads = Channel<String>(Channel.UNLIMITED)
        val events = CopyOnWriteArrayList<String>()
        val manifest = AtomicReference<String?>(null)
        val metadata = AtomicReference<String?>(null)
        val readyPlayer = AtomicReference<String?>(null)
        val account = AtomicReference<String?>(null)
        private var selected: JsonObject? = null
        private var details: JsonObject? = null
        private var addon: String? = null

        private fun descriptor(transport: String) = obj("transportUrl" to transport, "flags" to obj(), "manifest" to
            obj("id" to "com.linvo.cinemeta", "name" to "Fixture", "version" to "1.0.0", "types" to JsonArray(emptyList())))
        private fun loadingOr(value: JsonObject?) = if (value == null) obj("type" to "Loading")
            else obj("type" to "Ready", "content" to value)
        override fun snapshot(): String {
            val path = details?.obj("metaPath")
            val item = metadata.get()?.takeIf { it == path?.str("id") }?.let {
                obj("id" to it, "name" to "Title", "type" to path?.str("type"))
            }
            val selectedId = selected?.obj("streamRequest")?.obj("path")?.str("id")
            val playerItem = readyPlayer.get()?.takeIf { it == selectedId }?.let {
                obj("_id" to it, "name" to "Title", "type" to "movie", "state" to obj("video_id" to it))
            }
            return obj(
                "ctx" to obj("profile" to obj("auth" to obj("key" to account.get()), "addons" to JsonArray(listOf(descriptor(url))))),
                "metaDetails" to obj("selected" to details, "metaItems" to JsonArray(listOf(obj(
                    "request" to obj("base" to url, "path" to path), "content" to loadingOr(item))))),
                "addonDetails" to obj("selected" to obj("transportUrl" to addon), "remoteAddon" to obj("transport_url" to addon,
                    "content" to loadingOr(manifest.get()?.let(::descriptor)))),
                "player" to obj("selected" to selected, "libraryItem" to playerItem)
            ).toString()
        }
        override fun dispatch(field: String, action: JsonObject) {
            val kind = action.str("action")
            val args = action.obj("args")
            events += "$field." + (args.str("action") ?: kind)
            if (field == "Player" && kind == "Unload") selected = null
            if (kind != "Load") return
            val input = args.obj("args")
            when (field) {
                "MetaDetails" -> details = input
                "Player" -> selected = input
                "AddonDetails" -> addon = input.str("transportUrl")
                else -> return
            }
            loads.trySend(field)
        }
        override fun close() {}
        suspend fun loaded(field: String) = assertEquals(field, withTimeout(2_000) { loads.receive() })
    }

    private suspend fun CoreFacade.catalogWhileWaiting(pending: Deferred<*>) {
        val result = withTimeout(1_500) { dispatchWithResult(CoreCommand.LoadCatalog()) }
        assertEquals(CoreCommandResult.Success, result)
        assertTrue("the original request is still waiting", pending.isActive)
    }
    private suspend fun Deferred<CoreCommandResult>.outcome() = withTimeout(2_000) { await() }
    private suspend fun Deferred<CoreCommandResult>.assertReplaced() {
        val result = outcome() as CoreCommandResult.Failure
        assertEquals(CoreErrorCategory.CANCELLED, result.error.category)
    }

    @Test fun installLetsOtherCommandsFinishAndIgnoresTheirErrors() = runBlocking {
        val driver = Driver()
        CoreFacade(driver).use { core ->
            val install = async { core.dispatchWithResult(CoreCommand.InstallAddon(url)) }
            driver.loaded("AddonDetails")
            core.catalogWhileWaiting(install)
            assertTrue(core.dispatchWithResult(CoreCommand.ClearProgress("movie", "missing")) is CoreCommandResult.Failure)
            driver.manifest.set(url)
            assertEquals(CoreCommandResult.Success, install.outcome())
            assertEquals(1, driver.events.count { it == "Ctx.InstallAddon" })
        }
    }

    @Test fun replacedInstallCannotConsumeTheNewPreviewEvenForTheSameUrl() = runBlocking {
        val driver = Driver()
        CoreFacade(driver).use { core ->
            val old = async { core.dispatchWithResult(CoreCommand.InstallAddon(url)) }
            driver.loaded("AddonDetails")
            val preview = async { core.previewAddon(url) }
            driver.loaded("AddonDetails")
            core.catalogWhileWaiting(preview)
            driver.manifest.set(url)
            assertNotNull(withTimeout(2_000) { preview.await() })
            old.assertReplaced()
            assertFalse(driver.events.contains("Ctx.InstallAddon"))
        }
    }

    @Test fun aPreviewCannotInstallADescriptorForAnotherRequest() = runBlocking {
        val driver = Driver()
        CoreFacade(driver).use { core ->
            val installing = async { core.dispatchWithResult(CoreCommand.InstallAddon(url)) }
            driver.loaded("AddonDetails")
            driver.manifest.set("https://other.test/manifest.json")
            assertTrue(installing.outcome() is CoreCommandResult.Failure)
            assertFalse(driver.events.contains("Ctx.InstallAddon"))
        }
    }

    @Test fun aResponseFromThePreviousAccountCannotInstallAnAddon() = runBlocking {
        val driver = Driver()
        driver.account.set("first")
        CoreFacade(driver).use { core ->
            val installing = async { core.dispatchWithResult(CoreCommand.InstallAddon(url)) }
            driver.loaded("AddonDetails")
            driver.account.set("second")
            driver.manifest.set(url)
            installing.assertReplaced()
            assertFalse(driver.events.contains("Ctx.InstallAddon"))
        }
    }

    @Test fun cancellingBeforePlayerLoadCannotUnloadTheCurrentPlayer() = runBlocking {
        val driver = Driver()
        CoreFacade(driver).use { core ->
            driver.metadata.set("tt1")
            driver.readyPlayer.set("tt1")
            assertEquals(CoreCommandResult.Success, core.dispatchWithResult(start()))
            driver.loaded("MetaDetails")
            driver.loaded("Player")
            val next = async { core.dispatchWithResult(start("tt2")) }
            driver.loaded("MetaDetails")
            next.cancelAndJoin()
            assertFalse(driver.events.contains("Player.Unload"))
        }
    }

    @Test fun movieAndSeriesMarksDoNotBlockOrMarkAReplacementTitle() = runBlocking {
        for (type in listOf("movie", "series")) {
            val driver = Driver()
            CoreFacade(driver).use { core ->
                val marking = async { core.dispatchWithResult(CoreCommand.SetWatched(type, "tt1", true)) }
                driver.loaded("MetaDetails")
                core.catalogWhileWaiting(marking)
                core.dispatch(CoreCommand.LoadDetails(type, "tt2"))
                driver.metadata.set("tt2")
                marking.assertReplaced()
                assertFalse(driver.events.any { "Mark" in it })
                assertTrue(core.state.value.errors.none { it.requestKey == "command" })
            }
        }
    }

    @Test fun aMarkFinishesAfterTheMetadataArrives() = runBlocking {
        val driver = Driver()
        CoreFacade(driver).use { core ->
            val mark = async { core.dispatchWithResult(CoreCommand.SetWatched("movie", "tt1", true)) }
            driver.loaded("MetaDetails")
            core.catalogWhileWaiting(mark)
            driver.metadata.set("tt1")
            assertEquals(CoreCommandResult.Success, mark.outcome())
            assertEquals(1, driver.events.count { it == "MetaDetails.MarkAsWatched" })
        }
    }

    @Test fun playbackReleasesTheLockDuringBothWaitsAndPublishesState() = runBlocking {
        val driver = Driver()
        CoreFacade(driver).use { core ->
            val playing = async { core.dispatchWithResult(start()) }
            driver.loaded("MetaDetails")
            core.catalogWhileWaiting(playing)
            driver.metadata.set("tt1")
            driver.loaded("Player")
            core.catalogWhileWaiting(playing)
            withTimeout(1_000) { core.state.first { it.details?.id == "tt1" } }
            driver.readyPlayer.set("tt1")
            assertEquals(CoreCommandResult.Success, playing.outcome())
            assertEquals(1, driver.events.count { it == "Player.Load" })
        }
    }

    @Test fun stopCancelsAStartStillWaitingForTitleMetadata() = runBlocking {
        val driver = Driver()
        CoreFacade(driver).use { core ->
            val starting = async { core.dispatchWithResult(start()) }
            driver.loaded("MetaDetails")
            withTimeout(1_500) { core.dispatch(CoreCommand.StopPlayback) }
            driver.metadata.set("tt1")
            starting.assertReplaced()
            assertFalse(driver.events.contains("Player.Load"))
        }
    }

    @Test fun replacedStartupCannotUnloadAnotherPlayerEvenOnTheSameVideo() = runBlocking {
        val driver = Driver()
        CoreFacade(driver).use { core ->
            driver.metadata.set("tt1")
            val old = async { core.dispatchWithResult(start()) }
            driver.loaded("MetaDetails")
            driver.loaded("Player")
            val replacement = async { core.dispatchWithResult(start()) }
            driver.loaded("Player")
            driver.readyPlayer.set("tt1")
            old.assertReplaced()
            assertEquals(CoreCommandResult.Success, replacement.outcome())
            assertTrue(driver.events.last() == "Player.Load")
            assertTrue(core.state.value.errors.none { it.requestKey == "command" })
        }
    }

    @Test fun cancellingALoadedPlayerUnloadsOnlyThatPlayer() = runBlocking {
        val driver = Driver()
        CoreFacade(driver).use { core ->
            driver.metadata.set("tt1")
            val starting = async { core.dispatchWithResult(start()) }
            driver.loaded("MetaDetails")
            driver.loaded("Player")
            starting.cancelAndJoin()
            assertEquals(1, driver.events.count { it == "Player.Unload" })
            assertTrue(core.state.value.errors.any { it.operation == CoreOperation.PLAYBACK && it.category == CoreErrorCategory.CANCELLED })
        }
    }
}
