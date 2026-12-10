package app.kleer.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import app.kleer.features.FeatureRegistry
import app.kleer.features.FeatureStarter
import app.kleer.features.SecretStore
import app.kleer.features.SecretStoreRuntime
import app.kleer.features.keys.Service
import app.kleer.features.keys.ServiceAnswer
import app.kleer.features.keys.ServiceHttp
import app.kleer.features.keys.ServiceKeys
import app.kleer.features.ratings.TitleFacts
import app.kleer.features.ratings.mdbFixture
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/** The app's modules with a stand-in MDBList: every film of the stand-in core's Popular row, and War, is Jaws, every answer the documented one. */
internal class RatingsTestSetup {
    val secrets = SecretStore.inMemory()
    val keys: ServiceKeys get() = ServiceKeys.of(secrets)
    val asked = CopyOnWriteArrayList<String>()

    fun install() {
        FeatureRegistry.installForTests(null); FeatureStarter.resetForTests()
        SecretStoreRuntime.install(secrets)
        TitleFacts.resetForTests()
        TitleFacts.testIds = { id -> if (id.startsWith("top-movie-") || id == "w1") "tt0073195" else null }
        val http = ServiceHttp { url, _ ->
            asked += url.substringBefore("apikey=")
            when {
                url.startsWith("https://api.mdblist.com/user") -> ServiceAnswer(200, "{\"rate_limit\":1000}")
                url.startsWith("https://api.mdblist.com/imdb/") -> ServiceAnswer(200, mdbFixture("movie-jaws.json"))
                else -> ServiceAnswer(404, null)
            }
        }
        TitleFacts.http = http
        ServiceHttp.current = http
    }

    fun tearDown() {
        TitleFacts.resetForTests(); ServiceHttp.current = ServiceHttp.Real
        SecretStoreRuntime.install(null); FeatureStarter.resetForTests()
    }

    fun setKey(key: String = "test-key-abcd") = runBlocking {
        keys.set(Service.MdbList, key)
        keys.state(Service.MdbList).filterNotNull().first { it.set }
    }

    companion object {
        /** Saves the window as `<kleer.shots>/<name>.png` when screenshots were asked for. */
        fun shot(compose: androidx.compose.ui.test.junit4.AndroidComposeTestRule<*, ComponentActivity>, name: String, settle: (Long) -> Unit) {
            val dir = System.getProperty("kleer.shots") ?: return
            settle(300)
            val window = compose.activity.window
            val bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
            var result = -1
            compose.runOnUiThread { android.view.PixelCopy.request(window, bitmap, { result = it }, android.os.Handler(android.os.Looper.getMainLooper())) }
            val deadline = System.currentTimeMillis() + 5_000
            while (result == -1 && System.currentTimeMillis() < deadline) settle(50)
            File(dir).mkdirs()
            File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
