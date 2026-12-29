package app.kleer.update

import android.content.Context
import app.kleer.desktop.Platform
import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class UpdatePhase { IDLE, DOWNLOADING, VERIFYING, READY, ERROR }

data class UpdateState(val checking: Boolean = false, val available: ReleaseInfo? = null,
    val phase: UpdatePhase = UpdatePhase.IDLE, val progress: Float = 0f, val message: String = "",
    val automatic: Boolean = false, val installedVersion: String = "", val supported: Boolean = false,
    val signingProblem: String? = null)

/** Only a packaged Mac build with a pinned update key includes this library. */
internal interface MacUpdates : Library {
    fun interface Status : Callback { fun changed(canCheck: Int, automatic: Int) }
    fun kleerUpdatesStart(status: Status)
    fun kleerUpdatesCheck()
    fun kleerUpdatesAutomatic(enabled: Int)
    fun kleerUpdatesPlayerVisible(visible: Int)
}

private fun loadMacUpdates(): MacUpdates? {
    if (!Platform.mac) return null
    val resources = System.getProperty("compose.application.resources.dir") ?: return null
    val library = File(resources).parentFile?.parentFile?.resolve("Frameworks/libkleer_updates.dylib")
    if (library == null || !library.isFile) return null
    return try {
        Native.load(library.absolutePath, MacUpdates::class.java)
    } catch (_: LinkageError) {
        // An unavailable updater must not prevent launching the player.
        null
    }
}

/** Sparkle owns the Mac dialogs, scheduling and preferences. Other builds keep their manual release instructions. */
class AppUpdater internal constructor(private val mac: MacUpdates?) {
    private val mutable = MutableStateFlow(UpdateState(
        installedVersion = System.getProperty("kleer.version")?.substringBefore("-dev").orEmpty().ifBlank { "0.0.0" }))
    val state: StateFlow<UpdateState> = mutable.asStateFlow()

    // Keep a strong reference as long as AppKit can call us. JNA only holds a weak reference.
    private val status = MacUpdates.Status { canCheck, automatic ->
        mutable.value = mutable.value.copy(supported = canCheck >= 0, checking = canCheck == 0,
            automatic = automatic != 0, message = when (canCheck) {
                -2 -> "Move Kleer to Applications and open it there to enable updates."
                -1 -> "In-app updates are unavailable. Visit github.com/${ReleaseInfo.REPO}/releases."
                else -> ""
            })
    }

    init { mac?.kleerUpdatesStart(status) }

    fun automatic(enabled: Boolean) {
        if (state.value.supported) mac?.kleerUpdatesAutomatic(if (enabled) 1 else 0)
    }

    fun playerVisible(visible: Boolean) { mac?.kleerUpdatesPlayerVisible(if (visible) 1 else 0) }

    fun check() {
        val current = state.value
        if (current.supported) {
            if (!current.checking) mac?.kleerUpdatesCheck()
        } else if (current.message.isEmpty()) {
            mutable.value = current.copy(message = "New desktop versions are on github.com/${ReleaseInfo.REPO}/releases.")
        }
    }

    fun openSheet() = check()

    companion object {
        const val INSTALL_HINT = "Kleer checks GitHub for signed updates. You choose when to install and restart."
        const val AUTOMATIC_HINT = "Once a day while Kleer is open"
        private val instance by lazy { AppUpdater(loadMacUpdates()) }
        fun get(context: Context): AppUpdater = instance
    }
}
