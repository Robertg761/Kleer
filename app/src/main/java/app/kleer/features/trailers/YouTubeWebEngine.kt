package app.kleer.features.trailers

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView

/**
 * The real trailer player: YouTube's official IFrame player, in a WebView that loads only [hostPage]. The page is
 * given the base URL [BaseUrl] so the WebView sends it as the Referer (YouTube's Required Minimum Functionality asks
 * WebView apps to identify themselves this way; without it embeds fail with error 153).
 * Desktop: replaced by `desktop/src/overrides/kotlin/app/kleer/features/trailers/YouTubeWebEngine.kt` (no WebView).
 */
@Composable internal fun deviceTrailerEngine(): TrailerEngine? {
    val context = LocalContext.current.applicationContext
    return remember(context) { if (YouTubeWebEngine.available(context)) YouTubeWebEngine else null }
}

internal object YouTubeWebEngine : TrailerEngine {
    /** The app's id as an HTTPS origin, as YouTube asks of WebView apps. */
    const val BaseUrl = "https://app.kleer"
    @Volatile private var known: Boolean? = null

    /**
     * Whether this device has a WebView: some TV builds ship without one. Asked of the system only, without making a
     * WebView: this runs while a title page draws its buttons, and the first WebView of a run loads Chromium (hundreds
     * of milliseconds on a TV). One that still cannot be made later fails in [create], and the page says so.
     */
    fun available(context: Context): Boolean = known ?: run {
        val has = context.packageManager.hasSystemFeature(PackageManager.FEATURE_WEBVIEW) &&
            runCatching { WebView.getCurrentWebViewPackage() != null }
                .getOrElse { error -> Log.w("Kleer", "No WebView: ${error.javaClass.simpleName}"); false }
        known = has; has
    }

    /** Tests: forget what [available] found. */
    @androidx.annotation.VisibleForTesting internal fun forgetAvailability() { known = null }

    private val players = java.util.WeakHashMap<TrailerPlayer, WebView>()

    @Composable override fun rememberPlayer(events: (PlayerEvent) -> Unit): TrailerPlayer? {
        val context = LocalContext.current
        val latest = androidx.compose.runtime.rememberUpdatedState(events)
        return remember(context) { create(context) { latest.value(it) } }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun create(context: Context, events: (PlayerEvent) -> Unit): TrailerPlayer? {
        val view = runCatching { WebView(context) }.getOrNull() ?: return null
        view.setBackgroundColor(Color.BLACK)
        view.isFocusable = false; view.isFocusableInTouchMode = false
        view.keepScreenOn = true // while the page shows; the view goes with it
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        // Transparent (not INVISIBLE: Chromium treats a hidden WebView as a hidden page and may hold back its media and
        // timers) until the player reports PLAYING; Kleer's black page and loading circle show through. Never a white flash.
        view.alpha = 0f
        view.settings.apply {
            javaScriptEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            setGeolocationEnabled(false)
            domStorageEnabled = true // the IFrame player keeps playback settings there
        }
        // Cookies: YouTube's player may set its own; third-party cookies are refused and nothing is kept on purpose.
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, false)
        view.webViewClient = object : WebViewClient() {
            // The only page is our own; every navigation (a YouTube logo, an end-screen link) stays put.
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
        }
        view.webChromeClient = WebChromeClient()
        val main = Handler(Looper.getMainLooper())
        view.addJavascriptInterface(Bridge { event -> main.post { if (event is PlayerEvent.State && event.code == 1) view.alpha = 1f; events(event) } }, "KleerBridge")
        val player = WebPlayer(view)
        players[player] = view
        return player
    }

    @Composable override fun OnBackground(action: () -> Unit) {
        val owner = androidx.compose.ui.platform.LocalLifecycleOwner.current
        val latest = androidx.compose.runtime.rememberUpdatedState(action)
        androidx.compose.runtime.DisposableEffect(owner) {
            val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) latest.value() }
            owner.lifecycle.addObserver(observer)
            onDispose { owner.lifecycle.removeObserver(observer) }
        }
    }

    @Composable override fun Surface(player: TrailerPlayer, modifier: Modifier) {
        val view = players[player] ?: return
        AndroidView(factory = { view }, modifier = modifier)
    }

    /** Receives only the player's state, time and error, as numbers. Nothing else is exposed to the page. */
    private class Bridge(private val send: (PlayerEvent) -> Unit) {
        @JavascriptInterface fun ready() = send(PlayerEvent.Ready)
        @JavascriptInterface fun state(code: Int) = send(PlayerEvent.State(code))
        @JavascriptInterface fun time(positionSeconds: Double, durationSeconds: Double) =
            send(PlayerEvent.Time((positionSeconds * 1000).toLong(), (durationSeconds * 1000).toLong()))
        @JavascriptInterface fun error(code: Int) = send(PlayerEvent.Error(code))
    }

    private class WebPlayer(private val view: WebView) : TrailerPlayer {
        private var released = false
        override fun load(youTubeId: String) {
            if (released || !youTubeId.matches(Regex("[A-Za-z0-9_-]{11}"))) return
            view.alpha = 0f
            view.loadDataWithBaseURL("$BaseUrl/", hostPage(youTubeId, BaseUrl), "text/html", "utf-8", null)
        }
        override fun play() = js("play()")
        override fun pause() = js("pause()")
        override fun seekTo(positionMs: Long) = js("seek(${positionMs / 1000.0})")
        private fun js(call: String) { if (!released) view.evaluateJavascript("window.kleer && kleer.$call", null) }
        override fun release() {
            if (released) return
            released = true
            view.evaluateJavascript("window.kleer && kleer.pause()", null)
            view.stopLoading()
            view.loadUrl("about:blank")
            (view.parent as? android.view.ViewGroup)?.removeView(view)
            view.removeJavascriptInterface("KleerBridge")
            view.destroy()
        }
    }
}
