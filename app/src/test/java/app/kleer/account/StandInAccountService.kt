package app.kleer.account

import app.kleer.core.CoreFacade
import app.kleer.core.account.AccountClient
import app.kleer.core.account.AccountConfig
import app.kleer.core.account.AccountSync
import app.kleer.core.account.HttpTransport
import kotlinx.serialization.json.*

/**
 * The account service's profile endpoints, answered in memory, for rendering and driving the profile screens on the
 * JVM. Switching is not answered (it needs the real core: AccountSyncIntegrationTest covers it).
 */
internal class StandInAccountService(names: List<String>, var current: String = "p0") {
    data class P(val id: String, var name: String, var color: Int)
    val profiles = names.mapIndexed { i, n -> P("p$i", n, i) }.toMutableList()
    val calls = mutableListOf<String>()

    private fun list() = buildJsonObject {
        put("profiles", JsonArray(profiles.map { p -> buildJsonObject {
            put("id", p.id); put("name", p.name); put("color", p.color); put("main", p.id == "p0")
        } }))
        put("current", current)
    }

    val transport = HttpTransport { url, _, body ->
        val path = url.substringAfter("/functions/v1/kleer/")
        calls += path
        val request = Json.parseToJsonElement(body).jsonObject
        val result: JsonElement = when (path) {
            "profiles/list" -> list()
            "profiles/save" -> {
                val id = request["id"]?.jsonPrimitive?.contentOrNull
                val name = request["name"]!!.jsonPrimitive.content
                val color = request["color"]!!.jsonPrimitive.int
                if (id == null) profiles += P("p${profiles.size}", name, color)
                else profiles.first { it.id == id }.apply { this.name = name; this.color = color }
                list()
            }
            "profiles/remove" -> { profiles.removeAll { it.id == request["id"]!!.jsonPrimitive.content }; list() }
            else -> return@HttpTransport 404 to """{"error":{"code":404,"message":"Not supported"}}"""
        }
        200 to buildJsonObject { put("result", result) }.toString()
    }

    /** An account sync for [core] (signed in) talking to this service, installed as the app's one sync. */
    fun install(core: CoreFacade): AccountSync =
        AccountSync(core, AccountClient(AccountConfig("https://standin.test", "test", "https://web.test"), transport), "test")
            .also { AccountRuntime.install(it) }
}
