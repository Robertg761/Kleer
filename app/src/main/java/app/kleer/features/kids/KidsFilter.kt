package app.kleer.features.kids

import app.kleer.core.MediaItem
import app.kleer.features.ContentFilter
import app.kleer.features.ContentFilterEnv
import app.kleer.features.LiveContentFilter
import app.kleer.features.SecretStore
import app.kleer.features.keys.ServiceKeys
import app.kleer.settings.AppSettings
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/** One per process: where certifications are kept, set at start ([KidsRuntime.useFolder]). */
internal object KidsRuntime {
    @Volatile private var folder: File? = null
    private var lookup: CertificationLookup? = null
    fun useFolder(dir: File?) { folder = dir }
    @Synchronized fun lookup(secrets: SecretStore): CertificationLookup =
        lookup ?: CertificationLookup(folder, ServiceKeys.of(secrets)).also { lookup = it }
    @androidx.annotation.VisibleForTesting @Synchronized fun install(replacement: CertificationLookup?) { lookup = replacement }

    /** Whether [profile] is a kids profile on this device (memory only: false until settings are read). */
    fun isKids(settings: AppSettings, profile: String): Boolean = settings.get(ProfileGuard.kidsKey(profile), false)
}

/**
 * In a kids profile: hides every title whose certification is unknown, missing, or above the profile's limit, on Home,
 * catalogs, Search and More like this. Starts active and hiding everything until the settings are read, so nothing
 * shows for a moment at start; outside a kids profile it turns itself off and costs nothing.
 */
internal object KidsFilter : ContentFilter {
    override fun create(env: ContentFilterEnv): LiveContentFilter = live(env.settings, env.profileIds(), KidsRuntime.lookup(env.secrets), env.scope)

    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun live(settings: AppSettings, profiles: Flow<String>, lookup: CertificationLookup,
        scope: kotlinx.coroutines.CoroutineScope): LiveContentFilter = object : LiveContentFilter {
        @Volatile private var ready = false
        @Volatile private var limit: KidsLimit? = null
        private val wanted = LinkedHashSet<Pair<String, String>>()
        private val nudge = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        private val changed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        override val active: StateFlow<Boolean> = MutableStateFlow(true).also { flag ->
            scope.launch {
                settings.awaitLoaded()
                profiles.flatMapLatest { p ->
                    combine(settings.flow(ProfileGuard.kidsKey(p), false), settings.flow(ProfileGuard.limitKey(p), KidsLimit.Kids.ordinal)) { kids, rung ->
                        if (kids) KidsLimit.entries.getOrNull(rung) ?: KidsLimit.LittleKids else null
                    }
                }.collect { now ->
                    limit = now; ready = true
                    flag.value = now != null
                    changed.tryEmit(Unit)
                }
            }
        }
        override val changes: Flow<Unit> = merge(changed, lookup.changes)

        init {
            // Titles asked about and not known yet go to MDBList in batches, a moment after a list draws.
            scope.launch {
                nudge.collect {
                    delay(300)
                    val batch = synchronized(wanted) { wanted.toList().also { wanted.clear() } }
                    if (batch.isNotEmpty()) runCatching { lookup.request(batch) }
                }
            }
        }

        override fun hides(item: MediaItem): Boolean {
            if (!ready) return true
            val max = limit ?: return false
            val known = lookup.known(item.type, item.id)
            if (known == null) {
                synchronized(wanted) { wanted += item.type to item.id }
                nudge.tryEmit(Unit)
                return true
            }
            return !max.allows(known.value)
        }
    }
}

/** Whether a title may be opened in the profile now: false in a kids profile unless its certification is known and allowed. */
internal fun kidsAllows(settings: AppSettings, profile: String, lookup: CertificationLookup, type: String, id: String): Boolean {
    if (!settings.get(ProfileGuard.kidsKey(profile), false)) return true
    val limit = KidsLimit.entries.getOrNull(settings.get(ProfileGuard.limitKey(profile), KidsLimit.Kids.ordinal)) ?: KidsLimit.LittleKids
    return limit.allows(lookup.known(type, id)?.value)
}
