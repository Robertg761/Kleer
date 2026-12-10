package app.kleer.features

/** Desktop: no Simkl client id is built in (one can still be pasted in Settings). */
internal object SimklBuildValues {
    val clientId: String get() = System.getenv("KLEER_SIMKL_CLIENT_ID").orEmpty()
    val appVersion: String get() = "desktop"
}
