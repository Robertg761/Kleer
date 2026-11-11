package app.kleer.playback

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import kotlinx.coroutines.async
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Tracks whether the default network can currently reach the Internet. Read from loader threads
 * (load-error policy) and the main thread; written by the ConnectivityManager callback thread.
 */
internal class NetworkMonitor(context: Context) {
    private val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    @Volatile private var offlineSinceMs: Long? = null
    @Volatile private var onlineSinceMs: Long? = null
    @Volatile var onChange: ((online: Boolean) -> Unit)? = null
    /**
     * A new default network, the default back after an outage, or new addresses on it: sockets bound to
     * the old address are dead. Called on the ConnectivityManager callback thread.
     */
    @Volatile var onRouteChange: (() -> Unit)? = null
    private val routes = DefaultRouteTracker()
    private var registered = false
    // Networks that have passed Android's Internet validation; losing it then means an outage.
    private val everValidated = java.util.Collections.synchronizedSet(HashSet<Long>())
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = update(network, capabilities)
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            val addresses = properties.linkAddresses.mapNotNullTo(HashSet()) { it.address?.hostAddress }
            if (routes.addresses(network.networkHandle, addresses)) routeChanged()
        }
        override fun onLost(network: Network) = update(network, null)
    }

    /** Milliseconds the device has been offline, or null while online (or when unknown). */
    val offlineForMs: Long? get() = offlineSinceMs?.let { SystemClock.elapsedRealtime() - it }
    val online: Boolean get() = offlineSinceMs == null
    /**
     * Offline, or back online for less than [RECONNECT_SETTLE_MS]. Loads that failed while offline
     * still carry their error counts and DNS failures for a moment after reconnecting; they must
     * not be judged as deterministic server problems.
     */
    val unsettled: Boolean get() = offlineSinceMs != null ||
        onlineSinceMs?.let { SystemClock.elapsedRealtime() - it < RECONNECT_SETTLE_MS } == true

    fun start() {
        if (registered || manager == null) return
        routes.reset() // The first observation of each start is a baseline, not a change.
        try {
            val active = manager.activeNetwork
            update(active, active?.let(manager::getNetworkCapabilities))
            manager.registerDefaultNetworkCallback(callback)
            registered = true
        } catch (_: Exception) {
            // Without ACCESS_NETWORK_STATE or under callback limits, behave as always online.
            offlineSinceMs = null
        }
    }

    fun stop() {
        onChange = null
        onRouteChange = null
        if (!registered) return
        registered = false
        try { manager?.unregisterNetworkCallback(callback) } catch (_: Exception) {}
    }

    private fun update(network: Network?, capabilities: NetworkCapabilities?) {
        val handle = network?.networkHandle
        if (handle != null && capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true) everValidated += handle
        val online = isUsable(capabilities, handle != null && handle in everValidated)
        val wasOnline = offlineSinceMs == null
        if (online) { if (!wasOnline) onlineSinceMs = SystemClock.elapsedRealtime(); offlineSinceMs = null }
        else if (wasOnline) offlineSinceMs = SystemClock.elapsedRealtime()
        if (online != wasOnline) onChange?.invoke(online)
        if (routes.network(handle, online)) routeChanged()
    }

    // An exception here would be thrown on the ConnectivityManager thread; the reopen is best-effort.
    private fun routeChanged() { try { onRouteChange?.invoke() } catch (_: Exception) { } }

    private companion object {
        /**
         * Validated Internet is usable. A network that was validated and lost it has an outage. One
         * that never validated (LAN-only media servers, regions without probes) is usable unless it
         * is a captive portal.
         */
        fun isUsable(capabilities: NetworkCapabilities?, wasValidated: Boolean): Boolean {
            if (capabilities == null || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return true
            return !wasValidated && !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        }
    }
}

/** How long loads keep retrying (and the player keeps buffering) while the device is offline. */
internal const val OFFLINE_GRACE_MS = 3 * 60_000L
internal const val RECONNECT_SETTLE_MS = 15_000L

/** [Connectivity] from the device's own network state and a plain connection attempt to the server in question. */
internal class DeviceConnectivity(context: Context, private val scope: kotlinx.coroutines.CoroutineScope) : Connectivity {
    private val monitor = NetworkMonitor(context).also { it.start() }
    override val online: Boolean get() = monitor.online
    override suspend fun reachable(url: String): Boolean {
        val target = url.toHttpUrlOrNull() ?: return true
        if (BuildConfig.FAULT_INJECTION && PlaybackFaults.blocksConnections(url)) return false
        // Name lookups cannot be interrupted: the attempt runs to its own end, and the answer is only awaited so long.
        val attempt = scope.async(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val address = java.net.InetAddress.getAllByName(target.host).first()
                java.net.Socket().use { it.connect(java.net.InetSocketAddress(address, target.port), CONNECT_PROBE_MS) }
                true
            } catch (_: Exception) { false }
        }
        return kotlinx.coroutines.withTimeoutOrNull(CONNECT_PROBE_MS + 2_000L) { attempt.await() } ?: false
    }
    private companion object { const val CONNECT_PROBE_MS = 4_000 }
}
