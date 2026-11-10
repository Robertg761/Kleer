package app.kleer.playback

/**
 * Decides when the default route changed in a way that strands sockets bound to the old address: a
 * different default network, the default coming back after an outage, or new addresses on the same
 * default network. Capability-only updates (signal strength, bandwidth) never count, and neither does
 * the first observation after [reset]. Written by the ConnectivityManager callback thread and main.
 */
internal class DefaultRouteTracker {
    private var observed = false
    private var current: Long? = null
    private var usable = false
    private var lastUsable: Long? = null
    private var addressesOf: Long? = null
    private var addresses = emptySet<String>()

    /** [handle] is the default network (null: none) and whether it is usable now. */
    @Synchronized fun network(handle: Long?, usable: Boolean): Boolean {
        // A late loss of a former default, after the new default reported, is not an outage of this route.
        if (!usable && handle != null && current != null && handle != current) return false
        val first = !observed
        val wasUsable = this.usable
        observed = true
        current = handle
        this.usable = usable
        if (!usable) return false
        val changed = !first && (!wasUsable || handle != lastUsable)
        lastUsable = handle
        return changed
    }

    /** The first address set seen for a network only records it: a new default already counted in [network]. */
    @Synchronized fun addresses(handle: Long, addresses: Set<String>): Boolean {
        if (handle != current || addresses.isEmpty()) return false
        val previous = this.addresses.takeIf { addressesOf == handle }
        addressesOf = handle
        this.addresses = addresses
        return usable && previous != null && previous != addresses
    }

    @Synchronized fun reset() {
        observed = false; current = null; usable = false; lastUsable = null; addressesOf = null; addresses = emptySet()
    }
}
