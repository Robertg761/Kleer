package app.kleer.ui

import app.kleer.core.CoreFacade
import app.kleer.features.CachedList
import app.kleer.features.FeatureRegistry
import app.kleer.features.FeatureStarter
import app.kleer.features.ListRef
import app.kleer.features.ListSource
import app.kleer.features.ListTitle
import app.kleer.features.ListsStandIn
import app.kleer.features.PublicLists
import app.kleer.features.PublicListsStore
import app.kleer.features.SavedList
import app.kleer.features.SecretStore
import app.kleer.features.SecretStoreRuntime
import app.kleer.features.keys.Service
import app.kleer.features.keys.ServiceKeys
import app.kleer.features.publicListsKey
import app.kleer.settings.AppSettings
import app.kleer.settings.AppSettingsRuntime
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/** The app's modules, in-memory settings and keys, a stand-in MDBList and TMDB, and lists a profile already has. */
internal class PublicListsTestSetup {
    val secrets = SecretStore.inMemory()
    val settings = AppSettings.inMemory()
    val http = ListsStandIn()
    val oscars = ListRef(ListSource.Tmdb, "28")
    val weekly = ListRef(ListSource.MdbList, "linaspurinis/top-watched-movies-of-the-week")

    fun install() {
        FeatureRegistry.installForTests(null); FeatureStarter.resetForTests()
        SecretStoreRuntime.install(secrets); AppSettingsRuntime.install(settings)
        PublicListsStore.resetForTests(); PublicListsStore.http = http
    }

    fun tearDown() {
        PublicListsStore.resetForTests()
        SecretStoreRuntime.install(null); AppSettingsRuntime.install(null); FeatureStarter.resetForTests()
    }

    fun setTmdbKey() = runBlocking {
        val keys = ServiceKeys.of(secrets)
        keys.set(Service.Tmdb, "0123456789abcdef0123456789abcdef")
        keys.state(Service.Tmdb).filterNotNull().first { it.set }
    }

    /** [core]'s profile has the Oscar winners list (TMDB) on Home, read moments ago. */
    fun withOscars(core: CoreFacade) {
        runBlocking { settings.awaitLoaded() }
        PublicListsStore.cached.value = mapOf(oscars.id to CachedList(System.currentTimeMillis(), "Oscar winners", listOf(
            ListTitle("tt6710474", "movie", "Everything Everywhere All at Once", null, 545611),
            ListTitle("tt15398776", "movie", "Oppenheimer", null, 872585),
            ListTitle("tt0903747", "series", "Breaking Bad", null, 1396))))
        settings.set(publicListsKey(app.kleer.settings.currentProfileId(core)), PublicLists.encodeSaved(listOf(SavedList(oscars, "Oscar winners"))))
    }
}
