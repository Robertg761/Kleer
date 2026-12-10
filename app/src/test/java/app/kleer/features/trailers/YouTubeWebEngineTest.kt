package app.kleer.features.trailers

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowWebView

/**
 * Whether trailers are offered is decided while a title page draws its buttons, so it must come from the system's
 * answer and never from making a WebView (the first one of a run loads Chromium: a long pause on a TV).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class YouTubeWebEngineTest {
    private val context = ApplicationProvider.getApplicationContext<android.app.Application>()

    @After fun tearDown() { YouTubeWebEngine.forgetAvailability(); ShadowWebView.setCurrentWebViewPackage(null) }

    @Test fun aDeviceWithAWebViewPackageOffersTrailers() {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_WEBVIEW, true)
        ShadowWebView.setCurrentWebViewPackage(PackageInfo().apply { packageName = "com.google.android.webview" })
        YouTubeWebEngine.forgetAvailability()
        assertTrue(YouTubeWebEngine.available(context))
    }

    @Test fun theAnswerComesFromTheSystemWithoutMakingAWebView() {
        // A WebView could be made here (Robolectric makes one), but the system names no WebView package: no trailers.
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_WEBVIEW, true)
        ShadowWebView.setCurrentWebViewPackage(null)
        YouTubeWebEngine.forgetAvailability()
        assertFalse(YouTubeWebEngine.available(context))
        WebView(context).destroy()
    }

    @Test fun aDeviceWithoutTheWebViewFeatureOffersNone() {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_WEBVIEW, false)
        YouTubeWebEngine.forgetAvailability()
        assertFalse(YouTubeWebEngine.available(context))
    }
}
