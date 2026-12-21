package app.kleer.features

import android.os.SystemClock
import app.kleer.account.AccountRuntime
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Account lane: account, profiles and sign-in. */
internal object AccountFeatures : FeatureModule {
    override val settings: List<SettingsSlot> = buildList {
        add(ViewingStatsSettings)
        if (TvLinkPlatform.supported) { add(TvLinkTvSettings); add(TvLinkPhoneSettings) }
        add(SimklSettings)
        add(app.kleer.features.kids.KidsSettings)
    }
    override val panes: List<FeaturePane> = listOf(ViewingStatsPage, TvCommandPage, TvPairPage, TvSearchPage, PhoneTvPage, app.kleer.features.kids.ProfileLockPage)
    override val titleActions: List<TitleAction> = listOf(PlayOnTvAction).filter { TvLinkPlatform.supported }
    override val episodeActions: List<EpisodeAction> = listOf(PlayEpisodeOnTv).filter { TvLinkPlatform.supported }
    override val homeRows: List<HomeRowsTransform> = listOf(SimklWatchlistRow)
    override val filters: List<ContentFilter> = listOf(app.kleer.features.kids.KidsFilter)

    override fun onStart(env: FeatureStartEnv) {
        // Kids profiles: certifications kept beside the app's cache; title requests from outside are checked.
        app.kleer.features.kids.KidsRuntime.useFolder(java.io.File(env.context.cacheDir, "certifications"))
        app.kleer.features.kids.KidsGate.install(env.settings, env::profileId, app.kleer.features.kids.KidsRuntime.lookup(env.secrets))
        // Play on TV: the TV listens and the phone looks for TVs, only while Kleer is in the foreground.
        if (TvLinkPlatform.supported) TvLink.start(env)
        // Simkl: watched marks out, the watchlist in; does nothing without a client id and a connected profile.
        SimklSync.start(env)
        val log = ViewingLog.get(env.context)
        ViewingRecorder(env.scope, env.playback.state, env.playback.nowPlaying, env::profileId, log,
            clock = SystemClock::elapsedRealtime, today = { LocalDate.now().toEpochDay().toInt() }, io = Dispatchers.IO).start()
        env.scope.launch {
            withContext(Dispatchers.IO) {
                log.since(LocalDate.now().toEpochDay().toInt())
                log.prune(System.currentTimeMillis(), env.profileId())
            }
        }
        // The profile watching now has its log read on IO, at start and on each profile change, so the first credit
        // of a viewing (which also goes through IO) finds it in memory.
        env.scope.launch { env.profileIds().distinctUntilChanged().collect { id -> withContext(Dispatchers.IO) { log.preload(id) } } }
        // A profile removed from the account (here or on another device) leaves its log behind: forget it at once.
        var seen: Pair<String, Set<String>>? = null
        env.scope.launch {
            combine(env.core.accountEmail, AccountRuntime.sync(env.core).profiles) { email, list -> email to list.profiles.map { it.id }.toSet() }
                .collect { (email, ids) ->
                    val before = seen
                    if (email != null && ids.isNotEmpty()) seen = email to ids
                    if (email == null || ids.isEmpty() || before == null || before.first != email) return@collect
                    val gone = before.second - ids
                    if (gone.isNotEmpty()) withContext(Dispatchers.IO) { gone.forEach(log::forget) }
                }
        }
    }
}
