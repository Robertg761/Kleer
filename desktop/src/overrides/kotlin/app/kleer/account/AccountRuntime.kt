// Desktop override of app/src/main/java/app/kleer/account/AccountRuntime.kt: the same one account sync per process,
// without Android's network callback or TV-link intents (issue #77).
package app.kleer.account

import app.kleer.core.CoreFacade
import app.kleer.core.account.AccountSync
import app.kleer.desktop.Platform
import com.sun.jna.Library
import com.sun.jna.Native
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** One account sync per process, beside the one core. Sync runs quietly in the background; a Guest is a no-op. */
object AccountRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var sync: AccountSync? = null
    private var pending: Job? = null

    /** A TV code from a scanned QR link. A computer never receives one; kept so the shared shell code reads the same. */
    val pendingTvCode = MutableStateFlow<String?>(null)

    @Synchronized internal fun install(replacement: AccountSync?) { sync = replacement }

    @Synchronized fun sync(core: CoreFacade): AccountSync = sync ?: AccountSync(core, deviceName = deviceName()).also { sync = it }

    /** App start, player closed. Coalesced so bursts send once. */
    @Synchronized fun syncSoon(delayMs: Long = 500) {
        val current = sync ?: return
        pending?.cancel()
        pending = scope.launch {
            delay(delayMs)
            runCatching { current.syncNow() }
        }
    }

    /** "Kleer on Linux", or the computer's name when it has one. */
    private fun deviceName(): String {
        val os = System.getProperty("os.name").orEmpty().substringBefore(' ').ifBlank { "Desktop" }
        val host = runCatching {
            // On macOS resolving the computer's .local hostname can ask for Local Network access
            // at launch, even for a Guest. Read the name directly without doing a DNS lookup.
            if (Platform.mac) {
                val name = ByteArray(256)
                val libc = Native.load("c", MacHost::class.java)
                if (libc.gethostname(name, name.size.toLong()) == 0) Native.toString(name) else null
            } else java.net.InetAddress.getLocalHost().hostName
        }.getOrNull()?.takeIf { it.isNotBlank() && it != "localhost" }
        return (host?.let { "$it ($os)" } ?: "Kleer on $os").take(80)
    }

    private interface MacHost : Library {
        fun gethostname(name: ByteArray, size: Long): Int
    }
}
