package app.kleer.features

import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/** Library lane: the Library and what is saved or watched. */
internal object LibraryFeatures : FeatureModule {
    override val settings: List<SettingsSlot> = listOf(BrowsingSettings)
    override val filters: List<ContentFilter> = listOf(HideWatchedTitles)
    override val panes: List<FeaturePane> = listOf(RealDebridPane, RealDebridKeyPane, DownloadsPane)
    override val titleActions: List<TitleAction> = listOf(DownloadTitleAction)
    override val episodeActions: List<EpisodeAction> = listOf(DownloadEpisodeAction)
    override fun onStart(env: FeatureStartEnv) {
        // Signing out, or another profile: the Real-Debrid lists in memory are forgotten.
        env.scope.launch { env.profileIds().distinctUntilChanged().drop(1).collect { RealDebridLibrary.shared.forget() } }
        // Phone downloads: phones only; nothing is created on a TV.
        if (env.television) return
        PhoneDownloads.install(env.settings, systemTransfers(env.context))
        PhoneDownloads.reconcileAtStart(env.settings)
    }
}
