package app.kleer.core
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
class CoreFacadeTest {
    @Test fun detailsLoadingWaitsForRemainingMetadataProviderAfterAnotherFails() {
        val snapshot = CoreProjection.project(Json.parseToJsonElement("""{
          "metaDetails":{"selected":{"metaPath":{"type":"series","id":"series:progress"}},"metaItems":[
            {"request":{"base":"https://failed.test/manifest.json"},"content":{"type":"Err","content":{"type":"EmptyContent"}}},
            {"request":{"base":"https://pending.test/manifest.json"},"content":{"type":"Loading"}}
          ]}
        }""").jsonObject)
        assertTrue("One failed provider must not finish the current metadata request", snapshot.detailsLoading)
        assertNull(snapshot.details)
        assertEquals(1, snapshot.errors.count { it.operation == CoreOperation.DETAILS })
    }

    @Test fun detailsLoadingIgnoresUnrelatedCatalogWorkAfterMetadataFinishes() {
        val snapshot = CoreProjection.project(Json.parseToJsonElement("""{
          "board":{"catalogs":[[{"request":{"base":"https://catalog.test/manifest.json","path":{"type":"movie","id":"top"}},
            "content":{"type":"Loading"}}]]},
          "metaDetails":{"selected":{"metaPath":{"type":"series","id":"series:progress"}},"metaItems":[
            {"request":{"base":"https://metadata.test/manifest.json"},"content":{"type":"Ready", "content":
              {"id":"series:progress","type":"series","name":"Series"}}}
          ]}
        }""").jsonObject)
        assertTrue(snapshot.loading)
        assertFalse(snapshot.detailsLoading)
        assertEquals("series:progress", snapshot.details?.id)
    }

    @Test fun clearProgressSendsOnlyNativeRewindAndWaitsForAuthoritativeState() = kotlinx.coroutines.runBlocking {
        val actions = mutableListOf<Pair<String, JsonObject>>()
        val core = CoreFacade(object : CoreDriver {
            override fun snapshot() = progressFixture
            override fun dispatch(field: String, action: JsonObject) { actions += field to action }
            override fun close() {}
        })
        try {
            val before = core.state.value.library.single()
            assertEquals(CoreCommandResult.Success,
                core.dispatchWithResult(CoreCommand.ClearProgress("series", "series:progress")))
            assertEquals(listOf("Ctx" to Json.parseToJsonElement("""{
                "action":"Ctx","args":{"action":"RewindLibraryItem","args":"series:progress"}
            }""").jsonObject), actions)
            assertEquals("Only native state may update progress, membership, or watched history",
                before, core.state.value.library.single())
        } finally { core.close() }
    }

    @Test fun settledModelIsPolledSlowlyButStillPicksUpNativeChanges() = kotlinx.coroutines.runBlocking<Unit> {
        val polls = java.util.concurrent.atomic.AtomicInteger()
        val source = java.util.concurrent.atomic.AtomicReference("""{"ctx":{"profile":{"addons":[]}}}""")
        val core = CoreFacade(object : CoreDriver {
            override fun snapshot(): String { polls.incrementAndGet(); return source.get() }
            override fun dispatch(field: String, action: JsonObject) {}
            override fun close() {}
        })
        try {
            // Nothing dispatched and nothing changing: the whole-model snapshot must not be taken ten times a second.
            kotlinx.coroutines.delay(400)
            polls.set(0)
            kotlinx.coroutines.delay(2_000)
            assertTrue("idle polls in 2 s: ${polls.get()}", polls.get() in 1..5)
            // A change that arrives without a command (an addon answering late) still lands within the idle interval.
            source.set("""{"ctx":{"profile":{"addons":[]}},"search":{"selected":{"extra":[["search","late"]]}}}""")
            kotlinx.coroutines.withTimeout(1_500) { core.state.first { it.searchQuery == "late" } }
        } finally { core.close() }
    }

    @Test fun unchangedNativeRevisionSkipsWholeSnapshotsUntilTheModelChanges() = kotlinx.coroutines.runBlocking<Unit> {
        val snapshots = java.util.concurrent.atomic.AtomicInteger()
        val revision = java.util.concurrent.atomic.AtomicLong(1)
        val source = java.util.concurrent.atomic.AtomicReference("""{"ctx":{"profile":{"addons":[]}}}""")
        val core = CoreFacade(object : CoreDriver {
            override fun snapshot(): String { snapshots.incrementAndGet(); return source.get() }
            override fun revision() = revision.get()
            override fun dispatch(field: String, action: JsonObject) { revision.incrementAndGet() }
            override fun close() {}
        })
        try {
            kotlinx.coroutines.delay(300)
            snapshots.set(0)
            // Commands keep the poll fast, but a model whose revision does not move is never serialized again.
            core.dispatch(CoreCommand.Search("first"))
            val afterCommand = snapshots.get()
            assertTrue("a command takes one fresh snapshot: $afterCommand", afterCommand in 1..2)
            kotlinx.coroutines.delay(1_500)
            assertEquals("no snapshot while the revision stands still", afterCommand, snapshots.get())
            // A change from the core's own effects (an addon answering late) raises the revision and is picked up.
            source.set("""{"ctx":{"profile":{"addons":[]}},"search":{"selected":{"extra":[["search","late"]]}}}""")
            revision.incrementAndGet()
            kotlinx.coroutines.withTimeout(1_500) { core.state.first { it.searchQuery == "late" } }
            // A model changed without a new revision is not looked at: the revision alone decides.
            source.set("""{"ctx":{"profile":{"addons":[]}},"search":{"selected":{"extra":[["search","unseen"]]}}}""")
            kotlinx.coroutines.delay(1_000)
            assertEquals("late", core.state.value.searchQuery)
        } finally { core.close() }
    }

    @Test fun driverWithoutRevisionsStillSnapshotsEveryPoll() = kotlinx.coroutines.runBlocking<Unit> {
        val source = java.util.concurrent.atomic.AtomicReference("""{"ctx":{"profile":{"addons":[]}}}""")
        val core = CoreFacade(object : CoreDriver {
            override fun snapshot() = source.get()
            override fun revision(): Long = throw UnsatisfiedLinkError("older native library")
            override fun dispatch(field: String, action: JsonObject) {}
            override fun close() {}
        })
        try {
            source.set("""{"ctx":{"profile":{"addons":[]}},"search":{"selected":{"extra":[["search","late"]]}}}""")
            kotlinx.coroutines.withTimeout(1_500) { core.state.first { it.searchQuery == "late" } }
        } finally { core.close() }
    }

    private fun cinemetaFixture(remote: String) = """{"ctx":{"profile":{"addons":[{"transportUrl":"https://cinemeta.test/manifest.json",
        "manifest":{"id":"com.linvo.cinemeta","version":"1.0.0","name":"Cinemeta","resources":[],"types":[],"catalogs":[]},"flags":{}}]}},
        "addonDetails":{"selected":{"transportUrl":"https://cinemeta.test/manifest.json"},
            "remoteAddon":{"transport_url":"https://cinemeta.test/manifest.json","content":$remote}}}"""

    @Test fun startupCinemetaRefreshDoesNotHoldBackOtherCommandsWhileTheManifestLoads() = kotlinx.coroutines.runBlocking<Unit> {
        val actions = java.util.Collections.synchronizedList(mutableListOf<String>())
        val core = CoreFacade(object : CoreDriver {
            override fun snapshot() = cinemetaFixture("""{"type":"Loading"}""")
            override fun dispatch(field: String, action: JsonObject) { actions += field }
            override fun close() {}
        })
        try {
            val refresh = launch(kotlinx.coroutines.Dispatchers.IO) { core.refreshBundledCinemeta(timeoutMs = 3_000) }
            kotlinx.coroutines.withTimeout(1_000) { while ("AddonDetails" !in actions) kotlinx.coroutines.delay(10) }
            val started = System.nanoTime()
            core.dispatch(CoreCommand.LoadCatalog(null, "movie"))
            val waitedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("Home's catalogs waited ${waitedMs} ms behind the manifest fetch", waitedMs < 1_000)
            assertTrue(refresh.isActive)
            refresh.join()
            assertFalse("a manifest that never arrived installs nothing", actions.contains("Ctx"))
        } finally { core.close() }
    }

    @Test fun startupCinemetaRefreshInstallsTheNewManifestOnceItArrives() = kotlinx.coroutines.runBlocking<Unit> {
        val installs = java.util.concurrent.atomic.AtomicInteger()
        val ready = """{"type":"Ready","content":{"transportUrl":"https://cinemeta.test/manifest.json",
            "manifest":{"id":"com.linvo.cinemeta","version":"2.0.0","name":"Cinemeta","resources":[],"types":[],"catalogs":[]},"flags":{}}}"""
        val core = CoreFacade(object : CoreDriver {
            override fun snapshot() = cinemetaFixture(ready)
            override fun dispatch(field: String, action: JsonObject) {
                if (action.toString().contains("InstallAddon") && action.toString().contains("2.0.0")) installs.incrementAndGet()
            }
            override fun close() {}
        })
        try {
            core.refreshBundledCinemeta(timeoutMs = 2_000)
            assertEquals(1, installs.get())
        } finally { core.close() }
    }

    @Test fun steadyPlaybackReportsWriteThePlaceThroughOnlyNowAndThen() = kotlinx.coroutines.runBlocking<Unit> {
        val flushes = java.util.concurrent.atomic.AtomicInteger()
        val core = CoreFacade(object : CoreDriver {
            override fun snapshot() = "{}"
            override fun dispatch(field: String, action: JsonObject) { if (action.toString().contains("PausedChanged")) flushes.incrementAndGet() }
            override fun close() {}
        }, progressFlushMs = 600)
        try {
            suspend fun report(position: Long, paused: Boolean = false, seek: Boolean = false, ended: Boolean = false) =
                assertEquals(CoreCommandResult.Success, core.dispatchWithResult(CoreCommand.ReportPlayback(position, 600_000, paused, seek, ended)))
            report(1_000, seek = true)
            assertEquals("the first report writes the place", 1, flushes.get())
            report(6_000); report(11_000)
            assertEquals("playing on within the interval writes nothing more", 1, flushes.get())
            kotlinx.coroutines.delay(700)
            report(16_000)
            assertEquals("once the interval has passed, the next report writes", 2, flushes.get())
            report(17_000, paused = true)
            report(90_000, seek = true)
            report(600_000, paused = true, ended = true)
            assertEquals("a pause, a seek and the end always write", 5, flushes.get())
            assertEquals(CoreCommandResult.Success, core.dispatchWithResult(CoreCommand.StopPlayback))
            report(2_000)
            assertEquals("the next playback's first report writes again", 6, flushes.get())
        } finally { core.close() }
    }

    @Test fun clearProgressRejectsMissingOrWrongTypeIdentityWithoutDispatching() = kotlinx.coroutines.runBlocking {
        val actions = mutableListOf<Pair<String, JsonObject>>()
        val core = CoreFacade(object : CoreDriver {
            override fun snapshot() = progressFixture
            override fun dispatch(field: String, action: JsonObject) { actions += field to action }
            override fun close() {}
        })
        try {
            for (command in listOf(CoreCommand.ClearProgress("movie", "series:progress"),
                CoreCommand.ClearProgress("series", "missing"))) {
                val result = core.dispatchWithResult(command)
                assertTrue(result is CoreCommandResult.Failure)
                assertEquals(CoreOperation.LIBRARY, (result as CoreCommandResult.Failure).error.operation)
                assertEquals(CoreErrorCategory.INVALID_INPUT, result.error.category)
            }
            assertTrue(actions.isEmpty())
            assertEquals(45_000L, core.state.value.library.single().positionMs)
        } finally { core.close() }
    }

    @Test fun clearProgressReportsNativeRejectionWithoutDroppingHistory() = kotlinx.coroutines.runBlocking {
        val core = CoreFacade(object : CoreDriver {
            override fun snapshot() = progressFixture
            override fun dispatch(field: String, action: JsonObject) {
                if (field == "Ctx") throw IllegalStateException("private-native-error")
            }
            override fun close() {}
        })
        try {
            val before = core.state.value.library.single()
            val result = core.dispatchWithResult(CoreCommand.ClearProgress("series", "series:progress"))
            assertTrue(result is CoreCommandResult.Failure)
            assertEquals(CoreOperation.LIBRARY, (result as CoreCommandResult.Failure).error.operation)
            assertEquals(CoreErrorCategory.UNAVAILABLE, result.error.category)
            assertEquals(before, core.state.value.library.single())
            assertFalse(result.toString().contains("private-native-error"))
        } finally { core.close() }
    }

    @Test fun explicitlyUnwatchedItemDoesNotRemainWatchedFromPlaybackBookkeeping() {
        val snapshot = CoreProjection.project(Json.parseToJsonElement("""{
          "library":{"items":{"movie":{"_id":"movie","type":"movie","name":"Movie","removed":false,
            "state":{"timesWatched":0,"flaggedWatched":1,"video_id":"movie","timeOffset":90000,"duration":125000}}}}
        }""").jsonObject)
        assertFalse(snapshot.library.single().watched)
    }
    @Test fun twoConfiguredInstancesKeepSeparateIdentityAndSafeErrors() {
        val snapshot = CoreProjection.project(Json.parseToJsonElement("""{
          "ctx":{"profile":{"addons":[
            {"transportUrl":"https://host/config-one/manifest.json","manifest":{"id":"same","name":"One","types":["series"],"catalogs":[]}},
            {"transportUrl":"https://host/s/fixture-secret-token/config-two/manifest.json","manifest":{"id":"same","name":"Two","types":["series"],"catalogs":[]}}
          ]}},"library":{"items":{}},
          "metaDetails":{"streams":[{"request":{"base":"https://host/s/fixture-secret-token/config-two/manifest.json","path":{"resource":"stream","type":"series","id":"kitsu:123:7","extra":[]}},"content":{"type":"Err","content":"https://host/s/fixture-secret-token"}}]}
        }""").jsonObject)
        assertEquals(2, snapshot.addons.size)
        assertNotEquals(snapshot.addons[0].key, snapshot.addons[1].key)
        assertEquals("same", snapshot.addons[1].manifestId)
        assertFalse(snapshot.toString().contains("fixture-secret-token"))
        assertEquals(1, snapshot.errors.size)
    }
    @Test fun streamsKeepOriginalOrderDuplicateUrlsAndUnknownFields() {
        val json = Json.parseToJsonElement("""{"ctx":{"profile":{"addons":[]}},"library":{"items":{}},"metaDetails":{"streams":[{"request":{"base":"https://host/manifest.json","path":{"resource":"stream","type":"series","id":"kitsu:123:7","extra":[]}},"content":{"type":"Ready","content":[]},"rawStreams":[{"name":"A","url":"https://same","futureField":1},{"name":"B","url":"https://same"},{"name":"Notice"}]}]}}""").jsonObject
        val streams = CoreProjection.project(json).streams.single().streams
        assertEquals(listOf("A", "B", "Notice"), streams.map { it.payload["name"]!!.jsonPrimitive.content })
        assertEquals(1, streams[0].payload["futureField"]!!.jsonPrimitive.int)
    }
    @Test fun commandOutcomeCapturesSanitizedFailureAndSuccessfulRecovery() = kotlinx.coroutines.runBlocking {
        var fail = true
        val driver = object : CoreDriver {
            override fun snapshot() = "{}"
            override fun dispatch(field: String, action: JsonObject) { if (fail) throw CoreStorageException() }
            override fun close() {}
        }
        val core = CoreFacade(driver)
        try {
            val result = core.dispatchWithResult(CoreCommand.ReportPlayback(90_000, 125_000, paused = true))
            assertTrue(result is CoreCommandResult.Failure)
            assertEquals(CoreErrorCategory.STORAGE, (result as CoreCommandResult.Failure).error.category)
            fail = false
            assertEquals(CoreCommandResult.Success, core.dispatchWithResult(CoreCommand.StopPlayback))
            assertEquals(CoreErrorCategory.STORAGE, result.error.category)
        } finally { fail = false; core.close() }
    }

    @Test fun addonPreferenceWriteFailureSurvivesUnrelatedCommandsUntilStorageAcknowledgesRecovery() = kotlinx.coroutines.runBlocking {
        var fail = true
        val storage = object : com.stremio.core.Storage {
            override fun get(key: String): com.stremio.core.Storage.Result<String?> = com.stremio.core.Storage.Result.Ok(null)
            override fun set(key: String, value: String?): com.stremio.core.Storage.Result<Unit> =
                if (fail) com.stremio.core.Storage.Result.Err("private-error") else com.stremio.core.Storage.Result.Ok(Unit)
        }
        val core = CoreFacade(object : CoreDriver {
            override fun snapshot() = "{}"
            override fun dispatch(field: String, action: JsonObject) {}
            override fun close() {}
        }, storage = storage)
        try {
            core.dispatch(CoreCommand.ReorderAddons(emptyList()))
            assertTrue(core.state.value.errors.any { it.operation == CoreOperation.STORAGE })
            core.dispatch(CoreCommand.StopPlayback)
            assertTrue("Storage failure must survive unrelated successful commands", core.state.value.errors.any { it.operation == CoreOperation.STORAGE })
            fail = false
            core.dispatch(CoreCommand.RetryProfilePersistence)
            assertTrue(core.state.value.errors.none { it.operation == CoreOperation.STORAGE })
        } finally { core.close() }
    }

    private val progressFixture = """{
      "library":{"items":{"series:progress":{"_id":"series:progress","type":"series","name":"Series",
        "removed":false,"state":{"timesWatched":2,"flaggedWatched":0,"video_id":"series:progress:1:3",
          "timeOffset":45000,"duration":120000}}}}
    }"""
}
