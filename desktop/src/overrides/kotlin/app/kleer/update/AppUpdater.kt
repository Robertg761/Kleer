package app.kleer.update

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class UpdatePhase { IDLE, DOWNLOADING, VERIFYING, READY, ERROR }

data class UpdateState(val checking: Boolean = false, val available: ReleaseInfo? = null,
    val phase: UpdatePhase = UpdatePhase.IDLE, val progress: Float = 0f, val message: String = "",
    val automatic: Boolean = true, val installedVersion: String = "", val supported: Boolean = true)

/**
 * Desktop stand-in for the Android updater: the desktop app does not install updates itself, so Settings points at
 * the releases page instead.
 */
class AppUpdater private constructor() {
    private val mutable = MutableStateFlow(UpdateState(supported = false,
        installedVersion = System.getProperty("kleer.version")?.substringBefore("-dev").orEmpty().ifBlank { "0.0.0" }))
    val state: StateFlow<UpdateState> = mutable.asStateFlow()
    val sheetOpen: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
    fun automatic(enabled: Boolean) {}
    fun foreground() {}
    fun check(manual: Boolean = true) {
        mutable.value = mutable.value.copy(message = "New desktop versions are on github.com/${ReleaseInfo.REPO}/releases.")
    }
    fun download() {}
    fun cancel() {}
    fun openSheet() {}
    fun closeSheet() {}
    fun promptOnce(info: ReleaseInfo) {}
    suspend fun install(launch: (Any) -> Unit) { error("The desktop app is updated from its releases page.") }

    companion object {
        private val instance by lazy { AppUpdater() }
        fun get(context: Context): AppUpdater = instance
    }
}
