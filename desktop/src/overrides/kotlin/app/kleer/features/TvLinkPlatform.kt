package app.kleer.features

import android.content.Context

/** Desktop has no Android NSD or Activity lifecycle. Do not offer pairing here. */
internal object TvLinkPlatform {
    const val supported = false
    const val phoneName = "Desktop"
    fun discovery(context: Context): LinkDiscovery? = null
    fun observe(context: Context, started: () -> Unit, stopped: () -> Unit) {}
    fun deviceName(context: Context) = "Desktop"
}
