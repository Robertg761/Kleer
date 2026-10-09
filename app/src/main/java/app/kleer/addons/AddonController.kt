package app.kleer.addons

import app.kleer.core.CoreCommand
import app.kleer.core.CoreFacade
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Display metadata and an in-memory confirmation, never a transport URL. */
class AddonPreview internal constructor(val name: String, val description: String,
    val resources: List<String>, val types: List<String>, val supportsConfiguration: Boolean,
    val requiresConfiguration: Boolean, internal val configure: suspend () -> String? = { null },
    private val confirm: suspend () -> Unit) {
    internal suspend fun install() = confirm()
    override fun toString() = "AddonPreview([private])"
}
data class AddonInstallState(val preview: AddonPreview? = null, val loading: Boolean = false, val message: String? = null)

class AddonController internal constructor(private val fetch: suspend (InstallRequest) -> AddonPreview?) {
    constructor(core: CoreFacade) : this({ request ->
        core.previewAddon(request.transportUrl)?.let { reviewed ->
            AddonPreview(reviewed.name, reviewed.description, reviewed.resources, reviewed.types,
                reviewed.supportsConfiguration, reviewed.requiresConfiguration, configure = { core.configurationUrl(reviewed) }) {
                core.dispatch(CoreCommand.InstallPreview(reviewed))
            }
        }
    })
    private val mutableState = MutableStateFlow(AddonInstallState())
    val state: StateFlow<AddonInstallState> = mutableState.asStateFlow()
    private var generation = 0L

    suspend fun preview(request: InstallRequest): AddonPreview? {
        val mine = ++generation
        mutableState.value = AddonInstallState(loading = true)
        val result = try { fetch(request) }
        catch (cancelled: CancellationException) { if (mine == generation) cancelPreview(); throw cancelled }
        catch (_: Exception) { null }
        if (mine == generation) mutableState.value = AddonInstallState(result, message = if (result == null)
            "Could not preview this addon. Check the link or try again." else null)
        return result.takeIf { mine == generation }
    }
    fun cancelPreview() { generation++; mutableState.value = AddonInstallState() }
    suspend fun install(preview: AddonPreview) {
        check(mutableState.value.preview === preview && !mutableState.value.loading) { "Preview is no longer active." }
        val mine = ++generation
        mutableState.value = AddonInstallState(loading = true)
        try {
            preview.install()
            if (mine == generation) mutableState.value = AddonInstallState(message = "Installation request sent.")
        } catch (cancelled: CancellationException) { if (mine == generation) cancelPreview(); throw cancelled }
        catch (_: Exception) { if (mine == generation) mutableState.value = AddonInstallState(message = "Could not install this addon. Try again.") }
    }
}
