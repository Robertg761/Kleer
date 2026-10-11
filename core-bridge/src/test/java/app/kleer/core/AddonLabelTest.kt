package app.kleer.core

import com.stremio.core.Storage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AddonLabelTest {
    private val fixture = """{"ctx":{"profile":{"addons":[
      {"transportUrl":"https://provider.test/config-a/manifest.json","manifest":{"id":"same","name":"Provider","types":["movie"],"catalogs":[]}},
      {"transportUrl":"https://provider.test/config-b/manifest.json","manifest":{"id":"same","name":"Provider","types":["movie"],"catalogs":[]}}
    ]}}}"""
    private class MemoryStorage : Storage {
        val values = mutableMapOf<String,String>()
        var fail = false
        override fun get(key:String) = Storage.Result.Ok(values[key])
        override fun set(key:String,value:String?):Storage.Result<Unit> {
            if (fail) return Storage.Result.Err("write failed")
            if (value == null) values.remove(key) else values[key] = value
            return Storage.Result.Ok(Unit)
        }
    }
    private fun open(storage:Storage) = CoreFacade(object : CoreDriver {
        override fun snapshot() = fixture
        override fun dispatch(field:String,action:kotlinx.serialization.json.JsonObject) {}
        override fun close() {}
    }, storage = storage)

    @Test fun aliasesDistinguishConfigurationsAndSurviveRestart() = runBlocking {
        val storage=MemoryStorage()
        var core=open(storage)
        try {
            val key=core.state.value.addons.first().key
            assertEquals(CoreCommandResult.Success,core.dispatchWithResult(CoreCommand.SetAddonLabel(key,"Living room")))
            assertEquals(listOf("Living room","Provider"),core.state.value.addons.map { it.displayName })
            assertEquals(listOf("Provider","Provider"),core.state.value.addons.map { it.name })
            core.close(); core=open(storage)
            assertEquals("Living room",core.state.value.addons.first().displayName)
            assertFalse(storage.values.getValue("kleer_addons").contains("https://"))
            assertEquals(CoreCommandResult.Success,core.dispatchWithResult(CoreCommand.SetAddonLabel(key,"")))
            assertEquals("Provider",core.state.value.addons.first().displayName)
        } finally {core.close()}
    }
    @Test fun failedAliasSaveKeepsPreviousValueInMemoryAndOnDisk() = runBlocking {
        val storage=MemoryStorage();val core=open(storage)
        try {
            val key=core.state.value.addons.first().key
            core.dispatch(CoreCommand.SetAddonLabel(key,"Saved label"));val before=storage.values.toMap()
            storage.fail=true
            assertTrue(core.dispatchWithResult(CoreCommand.SetAddonLabel(key,"Unsaved label")) is CoreCommandResult.Failure)
            assertEquals("Saved label",core.state.value.addons.first().displayName)
            assertEquals(before,storage.values)
        } finally {core.close()}
    }
}
