package app.kleer.addons

import app.kleer.core.CoreCommandResult
import app.kleer.core.CoreCommand
import app.kleer.core.CoreFacade
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.*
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
data class AddonInstallState(val preview: AddonPreview? = null, val loading: Boolean = false,
    val message: String? = null, val input: String = "",
    /** The last install went through: the core confirmed it, so [message] is a success, not a failure. */
    val installed: Boolean = false) {
    override fun toString() = "AddonInstallState(loading=$loading,[private])"
}

/** Activity-owned memory only: credentials survive rotation, never process death or saved state. */
class AddonController internal constructor(
    private val workScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val fetch: suspend (InstallRequest) -> AddonPreview?) : ViewModel() {
    constructor(core: CoreFacade) : this(fetch = { request ->
        core.previewAddon(request.transportUrl)?.let { reviewed ->
            AddonPreview(reviewed.name, reviewed.description, reviewed.resources, reviewed.types,
                reviewed.supportsConfiguration, reviewed.requiresConfiguration, configure = { core.configurationUrl(reviewed) }) {
                check(core.dispatchWithResult(CoreCommand.InstallPreview(reviewed)) == CoreCommandResult.Success) {
                    "Addon installation was rejected."
                }
            }
        }
    })
    private val mutableState = MutableStateFlow(AddonInstallState())
    val state: StateFlow<AddonInstallState> = mutableState.asStateFlow()
    private var generation = 0L
    private var operationJob: Job? = null

    fun updateInput(value: String) {
        cancelPreview()
        mutableState.value = state.value.copy(input = value)
    }
    suspend fun previewInput(): AddonPreview? {
        val request = try { InstallLinkParser().parse(state.value.input) }
        catch (_: IllegalArgumentException) {
            mutableState.value = state.value.copy(message = InstallLinkParser.NOT_A_SETUP_LINK)
            return null
        }
        return preview(request)
    }
    fun submitPreview() {
        operationJob?.cancel()
        operationJob = workScope.launch { previewInput() }
    }
    fun submitInstall(preview: AddonPreview) {
        if (state.value.preview !== preview || state.value.loading) return
        operationJob = workScope.launch { install(preview) }
    }

    suspend fun preview(request: InstallRequest): AddonPreview? {
        val mine = ++generation
        mutableState.value = AddonInstallState(loading = true, input = state.value.input)
        val result = try { fetch(request) }
        catch (cancelled: CancellationException) { if (mine == generation) cancelPreview(); throw cancelled }
        catch (_: Exception) { null }
        if (mine == generation) mutableState.value = AddonInstallState(result, input = state.value.input,
            message = if (result == null) "Couldn't open this addon. Check the setup link, or try again." else null)
        return result.takeIf { mine == generation }
    }
    fun cancelPreview() {
        generation++
        operationJob?.cancel(); operationJob = null
        mutableState.value = AddonInstallState(input = state.value.input)
    }
    fun dismiss() { cancelPreview(); mutableState.value = AddonInstallState() }
    override fun onCleared() { dismiss(); workScope.cancel() }
    companion object {
        /** Shown once the core has confirmed an install ([AddonPreview.install] throws on anything else). */
        const val INSTALLED = "Addon installed."
    }
    suspend fun install(preview: AddonPreview) {
        check(mutableState.value.preview === preview && !mutableState.value.loading) { "Preview is no longer active." }
        val mine = ++generation
        mutableState.value = AddonInstallState(loading = true, input = state.value.input)
        try {
            preview.install()
            if (mine == generation) mutableState.value = AddonInstallState(message = INSTALLED, installed = true)
        } catch (cancelled: CancellationException) { if (mine == generation) cancelPreview(); throw cancelled }
        catch (_: Exception) { if (mine == generation) mutableState.value = AddonInstallState(
            preview = preview, message = "Could not install this addon. Try again.", input = state.value.input) }
    }
}
