package app.kleer.addons

import androidx.lifecycle.ViewModel
import app.kleer.core.CoreFacade
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Retains in-memory addon preview/install state across configuration changes without persisting URLs. */
class AddonViewModel internal constructor(
    val controller: AddonController,
    private val scope: CoroutineScope,
) : ViewModel() {
    constructor(core: CoreFacade) : this(AddonController(core), CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
    private var previewJob: Job? = null

    fun startPreview(request: InstallRequest) {
        previewJob?.cancel()
        controller.cancelPreview()
        previewJob = scope.launch { controller.preview(request) }
    }

    fun install(preview: AddonPreview) {
        scope.launch { controller.install(preview) }
    }

    fun cancelPreview() {
        previewJob?.cancel()
        previewJob = null
        controller.cancelPreview()
    }

    override fun onCleared() {
        cancelPreview()
        scope.cancel()
    }
}
