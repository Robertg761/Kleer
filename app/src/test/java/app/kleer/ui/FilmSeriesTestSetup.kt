package app.kleer.ui

import app.kleer.features.FeatureRegistry
import app.kleer.features.FeatureStarter
import app.kleer.features.SecretStore
import app.kleer.features.SecretStoreRuntime
import app.kleer.features.keys.Service
import app.kleer.features.keys.ServiceHttp
import app.kleer.features.keys.ServiceKeys
import app.kleer.features.ratings.TitleFacts
import app.kleer.features.series.FilmSeries
import app.kleer.features.series.TmdbStandIn
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/** The app's modules with a stand-in TMDB: Film 1 (TV Home) and Interstellar (phone Continue watching) are The Dark Knight. */
internal class FilmSeriesTestSetup {
    val secrets = SecretStore.inMemory()
    val keys: ServiceKeys get() = ServiceKeys.of(secrets)
    val tmdb = TmdbStandIn()

    fun install() {
        FeatureRegistry.installForTests(null); FeatureStarter.resetForTests()
        SecretStoreRuntime.install(secrets)
        TitleFacts.resetForTests(); FilmSeries.resetForTests()
        TitleFacts.testIds = { id -> if (id == "top-movie-0" || id == "w3") "tt0468569" else null }
        // MDBList is never asked here (no key for it); TMDB is the stand-in.
        FilmSeries.http = tmdb
        ServiceHttp.current = tmdb
    }

    fun tearDown() {
        TitleFacts.resetForTests(); FilmSeries.resetForTests(); ServiceHttp.current = ServiceHttp.Real
        SecretStoreRuntime.install(null); FeatureStarter.resetForTests()
    }

    fun setKey(key: String = "0123456789abcdef0123456789abcdef") = runBlocking {
        keys.set(Service.Tmdb, key)
        keys.state(Service.Tmdb).filterNotNull().first { it.set }
    }
}
