package app.kleer.account

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import app.kleer.core.CoreFacade
import app.kleer.core.account.AccountSync
import app.kleer.core.account.KleerService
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
    private var networkWatched = false

    /** A TV code from a scanned QR link, waiting for the shell to open Account. */
    val pendingTvCode = MutableStateFlow<String?>(null)

    /** Tests and renders: an account sync talking to a stand-in service. */
    @Synchronized internal fun install(replacement: AccountSync?) { sync = replacement }

    @Synchronized fun sync(core: CoreFacade): AccountSync =
        sync ?: AccountSync(core, deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().take(80)).also { sync = it }

    /** App start, return to the foreground, player closed, network back. Coalesced so bursts send once. */
    @Synchronized fun syncSoon(delayMs: Long = 500) {
        val current = sync ?: return
        pending?.cancel()
        pending = scope.launch {
            delay(delayMs)
            runCatching { current.syncNow() }
        }
    }

    @Synchronized fun watchNetwork(context: Context) {
        if (networkWatched) return
        networkWatched = true
        runCatching {
            context.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = syncSoon(2_000)
            })
        }
    }

    /** https://<web>/tv?code=XXXX opened on a phone with Kleer installed. */
    fun readTvLink(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_VIEW) return null
        val data = intent.data ?: return null
        val web = android.net.Uri.parse(KleerService.WEB_URL)
        if (data.scheme != "https" || data.host != web.host || data.path?.trimEnd('/') != "/tv") return null
        return data.getQueryParameter("code")?.uppercase()?.filter { it.isLetterOrDigit() }?.take(12)?.takeIf { it.isNotEmpty() }
    }
}
