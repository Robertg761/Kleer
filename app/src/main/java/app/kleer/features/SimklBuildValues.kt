package app.kleer.features

import app.kleer.BuildConfig

/**
 * Values the build bakes in for Simkl. The client id comes from the Gradle property `kleer.simklClientId` or the
 * environment variable `KLEER_SIMKL_CLIENT_ID` (empty by default; never committed). The desktop build has its own copy.
 */
internal object SimklBuildValues {
    val clientId: String get() = BuildConfig.SIMKL_CLIENT_ID
    val appVersion: String get() = BuildConfig.VERSION_NAME
}
