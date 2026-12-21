package app.kleer.features

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.provider.Settings

internal object TvLinkPlatform {
    const val supported = true
    val phoneName get() = Build.MODEL ?: "Phone"
    fun discovery(context: Context): LinkDiscovery? = (context as? Application)?.let { NsdLinkDiscovery(it) }
    fun observe(context: Context, started: () -> Unit, stopped: () -> Unit) {
        val app = context as? Application ?: return
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { started() }
            override fun onActivityStopped(activity: Activity) { stopped() }
            override fun onActivityCreated(activity: Activity, state: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    fun deviceName(context: Context): String =
        runCatching { Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: Build.MODEL?.takeIf { it.isNotBlank() } ?: "Kleer TV"
}

/**
 * NSD: the TV registers `_kleer._tcp` with its name and link id; the phone discovers and resolves one service at a
 * time (before Android 14, a second resolve while one runs fails with FAILURE_ALREADY_ACTIVE). A lost service is
 * dropped. Registration is redone each time Kleer comes to the foreground, so a new network address is announced.
 */
internal class NsdLinkDiscovery(context: Context) : LinkDiscovery {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var registration: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val resolved = linkedMapOf<String, FoundTv>()
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var report: (List<FoundTv>) -> Unit = {}

    override fun advertise(name: String, tvId: String, port: Int) {
        stopAdvertising()
        val info = NsdServiceInfo().apply { serviceName = name.take(60); serviceType = TvLinkProtocol.ServiceType; this.port = port; setAttribute("id", tvId) }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) { if (registration === this) registration = null }
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) {}
        }
        registration = listener
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }.onFailure { registration = null }
    }

    override fun stopAdvertising() { registration?.let { runCatching { nsd.unregisterService(it) } }; registration = null }

    override fun discover(onChange: (List<FoundTv>) -> Unit) {
        if (discoveryListener != null) return
        report = onChange
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, error: Int) { if (discoveryListener === this) discoveryListener = null }
            override fun onStopDiscoveryFailed(type: String, error: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) { synchronized(queue) { queue.addLast(info) }; next() }
            override fun onServiceLost(info: NsdServiceInfo) {
                val list = synchronized(resolved) { resolved.remove(info.serviceName); resolved.values.toList() }
                report(list)
            }
        }
        discoveryListener = listener
        runCatching { nsd.discoverServices(TvLinkProtocol.ServiceType, NsdManager.PROTOCOL_DNS_SD, listener) }.onFailure { discoveryListener = null }
    }

    @Suppress("DEPRECATION")
    private fun next() {
        val info = synchronized(queue) { if (resolving) return; queue.removeFirstOrNull()?.also { resolving = true } } ?: return
        runCatching {
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, error: Int) { done() }
                override fun onServiceResolved(info: NsdServiceInfo) {
                    val host = info.host
                    if (host != null) {
                        val id = info.attributes["id"]?.toString(Charsets.UTF_8)
                        val list = synchronized(resolved) { resolved[info.serviceName] = FoundTv(info.serviceName, id, host, info.port); resolved.values.toList() }
                        report(list)
                    }
                    done()
                }
            })
        }.onFailure { done() }
    }

    private fun done() { synchronized(queue) { resolving = false }; next() }

    override fun stopDiscovery() {
        discoveryListener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        discoveryListener = null
        synchronized(resolved) { resolved.clear() }
        synchronized(queue) { queue.clear() }
    }
}
