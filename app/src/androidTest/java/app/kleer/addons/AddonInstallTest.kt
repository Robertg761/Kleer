package app.kleer.addons

import android.content.Intent
import android.net.Uri
import android.text.SpannableString
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.kleer.MainActivity
import app.kleer.core.CoreCommand
import app.kleer.core.CoreFacade
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Run with a fresh app install and the synthetic fixture server. No private credentials required. */
@RunWith(AndroidJUnit4::class)
class AddonInstallTest {
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val base get() = InstrumentationRegistry.getArguments().getString("fixtureBase") ?: "http://10.0.2.2:8765"

    @Test fun previewCancelInstallRestartManageAndRemoveFixtureConfigurations() = runBlocking {
        var core = CoreFacade.open(context)
        try {
            core.state.value.addons.filter { it.manifestId == "org.kleer.fixture.comet" }.forEach { core.dispatch(CoreCommand.RemoveAddon(it.key)) }
            val originalKeys = core.state.value.addons.map { it.key }.toSet()
            val controller = AddonController(core)
            val oneRequest = InstallLinkParser().parse("$base/comet/config-one/manifest.json")
            val one = requireNotNull(controller.preview(oneRequest))
            assertEquals(originalKeys, core.state.value.addons.map { it.key }.toSet())
            controller.cancelPreview()
            assertEquals(originalKeys, core.state.value.addons.map { it.key }.toSet())
            val confirmedOne = requireNotNull(controller.preview(oneRequest))
            controller.install(confirmedOne)
            val two = requireNotNull(controller.preview(InstallLinkParser().parse("$base/comet/config-two/manifest.json")))
            controller.install(two)
            assertFalse(one.toString().contains("config-one"))
            val extraPrefixes = listOf("/comet", "/comet/s/fixture-secret-token",
                "/comet/s/fixture-secret-token/eyJrZXkiOiJhL2I9In0%3D",
                "/deployment/comet/s/fixture-secret-token/eyJrZXkiOiJhL2I9In0%3D",
                "/comet/config%2Fwith%2Breserved%3D%E9%9B%AA")
            extraPrefixes.forEach { prefix ->
                val extra = requireNotNull(controller.preview(InstallLinkParser().parse("$base$prefix/manifest.json")))
                controller.install(extra)
            }
            val installed = awaitFixtures(core, 2 + extraPrefixes.size)
            assertEquals(2 + extraPrefixes.size, installed.map { it.key }.distinct().size)
            assertEquals(1, installed.map { it.manifestId }.distinct().size)
            val expectedKeys = (listOf("/comet/config-one", "/comet/config-two") + extraPrefixes)
                .map { InstallLinkParser().parse("$base$it/manifest.json").identity }.toSet()
            assertEquals(expectedKeys, installed.map { it.key }.toSet())
            core.dispatch(CoreCommand.SetAddonLabel(installed[0].key, "Fixture living room"))
            core.dispatch(CoreCommand.SetAddonLabel(installed[1].key, "Fixture bedroom"))
            core.dispatch(CoreCommand.SetAddonEnabled(installed[0].key, false))
            val order = core.state.value.addons.map { it.key }.reversed()
            core.dispatch(CoreCommand.ReorderAddons(order))
            core.close()
            core = CoreFacade.open(context)
            assertEquals(order, core.state.value.addons.map { it.key })
            assertFalse(core.state.value.addons.first { it.key == installed[0].key }.enabled)
            assertEquals("Fixture living room", core.state.value.addons.first { it.key == installed[0].key }.displayName)
            assertEquals("Fixture bedroom", core.state.value.addons.first { it.key == installed[1].key }.displayName)
            assertEquals(expectedKeys, core.state.value.addons.filter { it.manifestId == "org.kleer.fixture.comet" }.map { it.key }.toSet())
            extraPrefixes.forEach { prefix ->
                val key = InstallLinkParser().parse("$base$prefix/manifest.json").identity
                assertEquals("$base$prefix/configure", core.configurationUrl(key))
            }
            assertNull(AddonController(core).preview(InstallLinkParser().parse("$base/broken/manifest.json")))
            assertEquals(2 + extraPrefixes.size, core.state.value.addons.count { it.manifestId == "org.kleer.fixture.comet" })
            installed.forEach { core.dispatch(CoreCommand.RemoveAddon(it.key)) }
            awaitFixtures(core, 0)
            core.close()
            core = CoreFacade.open(context)
            assertTrue(core.state.value.addons.none { it.manifestId == "org.kleer.fixture.comet" })
        } finally { core.close() }
    }

    @Test fun configurationQrKeepsPrivateProtectedUrlExactly() {
        val url = "https://example.test/deployment/comet/s/fixture-secret-token/eyJrZXkiOiJhL2I9In0%3D/configure"
        val bitmap = configurationQr(url)
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val source = com.google.zxing.RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
        val decoded = com.google.zxing.MultiFormatReader().decode(com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(source)))
        assertEquals(url, decoded.text)
    }

    @Test fun systemRoutesProtectedAndConfiguredHttpsLinksToInstaller() {
        listOf("/manifest.json", "/comet/manifest.json", "/deployment/comet/s/token/Y29uZmln/manifest.json",
            "/comet/config%2Fwith%2Breserved%3D%E9%9B%AA/manifest.json").forEach { path ->
            val link = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.test$path"))
                .addCategory(Intent.CATEGORY_BROWSABLE).setPackage(context.packageName)
            assertNotNull("Manifest path must resolve through the installed app filter", link.resolveActivity(context.packageManager))
        }
    }

    @Test fun shareColdLaunchAndWarmViewAcceptOnlyManifestInput() {
        val manifest = "$base/comet/config-one/manifest.json"
        val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, manifest)
        assertEquals(manifest, AddonIntentInput.read(share))
        val styledShare = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, SpannableString(manifest) as CharSequence)
        assertEquals(manifest, AddonIntentInput.read(styledShare))
        val launch = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_VIEW).setData(Uri.parse(manifest))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        // ActivityScenario matches the original Intent data on every lifecycle event.
        // MainActivity deliberately erases consumed credentials, so monitor its class instead.
        val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        var launched: MainActivity? = null
        try {
            context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            val activity = instrumentation.waitForMonitorWithTimeout(monitor, 10_000) as? MainActivity
            assertNotNull("Cold VIEW must launch the real MainActivity", activity)
            launched = requireNotNull(activity)
            instrumentation.runOnMainSync {
                assertEquals(Intent.ACTION_VIEW, activity.intent.action)
                assertNull(activity.intent.data)
                activity.startActivity(Intent(activity, MainActivity::class.java).setAction(Intent.ACTION_SEND)
                    .setType("text/plain").putExtra(Intent.EXTRA_TEXT, SpannableString(manifest) as CharSequence).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
            val deadline = SystemClock.uptimeMillis() + 10_000
            var delivered = false
            while (!delivered && SystemClock.uptimeMillis() < deadline) {
                instrumentation.runOnMainSync { delivered = activity.intent.action == Intent.ACTION_SEND }
                if (!delivered) SystemClock.sleep(50)
            }
            assertTrue("Warm SEND must reach the same MainActivity", delivered)
            instrumentation.runOnMainSync {
                assertNull(activity.intent.data)
                assertNull(activity.intent.getCharSequenceExtra(Intent.EXTRA_TEXT))
                assertNull(activity.intent.clipData)
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            launched?.let { activity -> instrumentation.runOnMainSync { activity.finish() } }
        }
        assertThrows(IllegalArgumentException::class.java) {
            InstallLinkParser().parse(requireNotNull(AddonIntentInput.read(Intent(Intent.ACTION_VIEW, Uri.parse("stremio:///detail/movie/tt1254207")))))
        }
    }
    private suspend fun awaitFixtures(core: CoreFacade, count: Int) = withTimeout(10_000) {
        while (core.state.value.addons.count { it.manifestId == "org.kleer.fixture.comet" } != count) delay(50)
        core.state.value.addons.filter { it.manifestId == "org.kleer.fixture.comet" }
    }
}
