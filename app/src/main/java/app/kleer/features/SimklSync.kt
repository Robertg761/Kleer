package app.kleer.features

import app.kleer.core.LibraryEntry
import app.kleer.core.watchedVideoCount
import app.kleer.core.MediaItem
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One change to send: the profile set ([add]) or took away a Watched mark. */
internal data class SimklChange(val profile: String, val mark: SimklMark, val add: Boolean)

/**
 * Turns the core's library (and the open title's episode list) into Watched-mark changes, by comparing each snapshot
 * with the one before. The first snapshot of a profile is only remembered: nothing already watched is sent by
 * itself (that is the one-time offer's job). Memory only; cheap enough to run on every library change.
 *
 * - A film: its title's Watched mark going on or off.
 * - Episodes ticked or unticked on the open title page (one, or a whole series' "Mark watched": a batch), from the
 *   episode list's own marks.
 * - An episode finished in the player while its title page is not open: the series' count of watched videos rising
 *   by one, with the episode the player last showed for that series.
 * Titles need an IMDb id (`tt…`), the only id Kleer and Simkl share for sure; others are skipped.
 */
internal class SimklWatchedDiff {
    private var profile: String? = null
    private var library: Map<String, LibraryEntry>? = null
    private var detailsId: String? = null
    private var episodes: Map<String, Boolean> = emptyMap()
    private val lastPlayed = HashMap<String, String>()

    fun played(metaId: String, videoId: String) { lastPlayed[metaId] = videoId }

    fun next(profile: String, entries: List<LibraryEntry>, details: MediaItem?, now: Long): List<SimklChange> {
        if (profile != this.profile) { this.profile = profile; library = null; detailsId = null; episodes = emptyMap(); lastPlayed.clear() }
        val out = ArrayList<SimklChange>()
        val handled = HashSet<String>()
        // The open title's episodes.
        val openId = details?.id?.takeIf { details.type == "series" && SimklApi.IMDB.matches(it) && details.videos.isNotEmpty() }
        val nowEpisodes = openId?.let { details!!.videos.filter { v -> v.season != null && v.episode != null }.associate { v -> v.id to v.watched } }.orEmpty()
        if (openId != null && openId == detailsId) {
            for (video in details!!.videos) {
                val was = episodes[video.id] ?: continue
                if (was == video.watched || video.season == null || video.episode == null) continue
                out += SimklChange(profile, SimklMark(openId, video.season, video.episode, now), video.watched)
                handled += openId
            }
        }
        if (openId != null) { detailsId = openId; episodes = nowEpisodes }
        else if (details == null || details.id != detailsId) { detailsId = null; episodes = emptyMap() }

        val before = library
        val current = entries.associateBy { it.id }
        library = current
        if (before == null) return out
        for (entry in entries) {
            if (!SimklApi.IMDB.matches(entry.id)) continue
            val old = before[entry.id]
            when (entry.type) {
                "movie" -> if ((old?.watched ?: false) != entry.watched)
                    out += SimklChange(profile, SimklMark(entry.id, null, null, isoMillis(entry.lastWatched).takeIf { it > 0 && entry.watched } ?: now), entry.watched)
                // The marks field is decoded only when it changed (an episode finished), never on a progress push.
                "series" -> if (entry.id !in handled && old != null && entry.watchedField != old.watchedField &&
                    watchedVideoCount(entry.watchedField) == watchedVideoCount(old.watchedField) + 1) {
                    val video = lastPlayed[entry.id] ?: continue
                    val parts = video.split(':')
                    if (parts.size == 3 && parts[0] == entry.id) {
                        val season = parts[1].toIntOrNull(); val episode = parts[2].toIntOrNull()
                        if (season != null && episode != null) out += SimklChange(profile, SimklMark(entry.id, season, episode, now), true)
                    }
                }
            }
        }
        return out
    }
}

/**
 * What is waiting to go to Simkl, on the device (survives restarts), at most [limit] changes (the oldest go first
 * when full). A newer change to the same mark of the same profile replaces the older one, so a mark set and taken
 * away while offline is sent once, as it ends. Thread-safe; every write rewrites the small file whole.
 */
internal class SimklOutbox(private val file: File?, private val limit: Int = 5_000) {
    data class Item(val seq: Long, val change: SimklChange)

    private val items = LinkedHashMap<String, Item>()
    private var seq = 0L
    private var loaded = false

    private fun key(c: SimklChange) = c.profile + "\u0000" + c.mark.key

    @Synchronized private fun load() {
        if (loaded) return
        loaded = true
        val text = runCatching { file?.takeIf { it.isFile }?.readText() }.getOrNull() ?: return
        text.lineSequence().forEach { line ->
            val p = line.split('\t')
            if (p.size != 7) return@forEach
            val change = SimklChange(p[1], SimklMark(p[3], p[4].toIntOrNull(), p[5].toIntOrNull(), p[6].toLongOrNull() ?: return@forEach), p[2] == "+")
            if (!SimklApi.IMDB.matches(change.mark.imdb)) return@forEach
            val item = Item(p[0].toLongOrNull() ?: return@forEach, change)
            items[key(change)] = item
            seq = maxOf(seq, item.seq)
        }
    }

    @Synchronized private fun save() {
        val file = file ?: return
        runCatching {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(items.values.joinToString("") { (s, c) ->
                listOf(s, c.profile, if (c.add) "+" else "-", c.mark.imdb, c.mark.season ?: "", c.mark.episode ?: "", c.mark.watchedAt).joinToString("\t") + "\n"
            })
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        }
    }

    @Synchronized fun add(changes: List<SimklChange>) {
        if (changes.isEmpty()) return
        load()
        for (c in changes) { val k = key(c); items.remove(k); items[k] = Item(++seq, c) }
        while (items.size > limit) items.remove(items.keys.first())
        save()
    }

    /** Up to [max] waiting changes of one profile, all adds or all removes (one request), oldest first. */
    @Synchronized fun batch(profile: String, max: Int = 100): List<Item> {
        load()
        val first = items.values.firstOrNull { it.change.profile == profile } ?: return emptyList()
        return items.values.filter { it.change.profile == profile && it.change.add == first.change.add }.take(max)
    }

    @Synchronized fun profiles(): Set<String> { load(); return items.values.mapTo(LinkedHashSet()) { it.change.profile } }

    /** Drops what was sent, unless a newer change to the same mark arrived meanwhile. */
    @Synchronized fun sent(batch: List<Item>) {
        load()
        var changed = false
        for (item in batch) { val k = key(item.change); if (items[k]?.seq == item.seq) { items.remove(k); changed = true } }
        if (changed) save()
    }

    @Synchronized fun size(): Int { load(); return items.size }
}

/**
 * Sends the outbox, one profile and one batch at a time, never faster than Simkl's one write per second, off the main
 * thread. Waits with growing pauses while offline or limited; a 401 disconnects that profile (its changes wait for
 * "Connect again"); a refusal drops that batch. [wake] is poked when something new arrives.
 */
internal class SimklSender(private val accounts: SimklAccounts, private val outbox: SimklOutbox,
    private val io: CoroutineDispatcher = Dispatchers.IO, private val sleep: suspend (Long) -> Unit = { delay(it) }) {
    val wake = MutableStateFlow(0)

    /** Sends everything it can now; answers how long to wait before trying again, or null when the outbox is done. */
    suspend fun drain(): Long? = withContext(io) {
        var retry: Long? = null
        for (profile in outbox.profiles()) {
            while (true) {
                val batch = outbox.batch(profile)
                if (batch.isEmpty()) break
                val token = accounts.token(profile) ?: break   // not connected: keep the changes for later
                val api = accounts.api() ?: return@withContext null
                val body = SimklApi.historyBody(batch.map { it.change.mark }, withTimes = batch.first().change.add)
                val answer = try { api.history(token, batch.first().change.add, body) } catch (e: IOException) { null }
                when (answer) {
                    is Answer.Ok, is Answer.Refused -> outbox.sent(batch)
                    Answer.SignedOut -> { accounts.signedOut(profile); break }
                    is Answer.Later -> { retry = minOf(retry ?: Long.MAX_VALUE, answer.seconds * 1000); break }
                    null -> return@withContext 30_000L
                }
                sleep(1_100)
            }
        }
        retry
    }

    /** The process-lifetime loop: drain on every wake, backing off (30 s to 30 min) while it cannot. */
    fun start(scope: CoroutineScope, changes: Flow<Int>) {
        scope.launch {
            combine(wake, changes) { a, b -> a to b }.collectLatest {
                var backoff = 30_000L
                while (true) {
                    val wait = runCatching { drain() }.getOrElse { if (it is CancellationException) throw it; backoff } ?: break
                    sleep(maxOf(wait, backoff).coerceAtMost(30 * 60_000L))
                    backoff = (backoff * 2).coerceAtMost(30 * 60_000L)
                }
            }
        }
    }
}

/**
 * A profile switch replaces the core's library while the old profile is still the current one (the core signs in as
 * the new profile first; the profile list follows a moment later), so the diff of that snapshot is the other
 * profile's history, not a change. Changes are kept only when the profile that made them still watches [holdMs]
 * later; otherwise they are dropped (the next snapshot, under the new profile, is only remembered).
 */
internal class SimklSwitchGuard(private val current: () -> String, private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val holdMs: Long = 3_000) {
    suspend fun keep(profile: String, changes: List<SimklChange>): List<SimklChange> {
        if (changes.isEmpty()) return changes
        sleep(holdMs)
        return if (current() == profile) changes else emptyList()
    }
}

/** Wires it up from `onStart`: library changes → [SimklWatchedDiff] → [SimklOutbox] → [SimklSender]. */
internal object SimklSync {
    @Volatile private var outbox: SimklOutbox? = null
    @Volatile private var sender: SimklSender? = null

    /** "Send your Kleer history to Simkl?": every film this profile has marked watched, batched by the sender. */
    suspend fun sendHistory(profile: String, library: List<LibraryEntry>): Int {
        val outbox = outbox ?: return 0
        val now = System.currentTimeMillis()
        val changes = library.filter { it.type == "movie" && it.watched && SimklApi.IMDB.matches(it.id) }.map {
            SimklChange(profile, SimklMark(it.id, null, null, isoMillis(it.lastWatched).takeIf { t -> t > 0 } ?: it.modifiedAt.takeIf { t -> t > 0 } ?: now), true)
        }
        withContext(Dispatchers.IO) { outbox.add(changes) }
        sender?.wake?.let { it.value++ }
        return changes.size
    }

    fun start(env: FeatureStartEnv) {
        val accounts = SimklRuntime.get(env.secrets)
        val outbox = SimklOutbox(File(env.context.filesDir, "simkl-outbox.tsv")).also { this.outbox = it }
        val sender = SimklSender(accounts, outbox).also { this.sender = it }
        SimklWatchlistRuntime.cache = SimklWatchlistCache(env.context.filesDir).also { it.start(env, accounts) }
        val diff = SimklWatchedDiff()
        val switches = SimklSwitchGuard(env::profileId)
        env.scope.launch {
            // Nothing at all happens without a client id.
            if (accounts.clientId() == null) accounts.changes.first { accounts.clientId() != null }
            launch { env.playback.nowPlaying.collect { it?.let { p -> diff.played(p.metaId, p.videoId) } } }
            combine(env.core.state, env.profileIds()) { s, p -> Triple(s.library, s.details, p) }
                .distinctUntilChanged { a, b -> a.first === b.first && a.second === b.second && a.third == b.third }
                .collect { (library, details, profile) ->
                    val seen = diff.next(profile, library, details, System.currentTimeMillis())
                    if (seen.isEmpty()) return@collect
                    // Only connected profiles queue anything.
                    if (accounts.grant(profile) == null) return@collect
                    // Never another profile's library, seen under this one's id during a switch.
                    val changes = switches.keep(profile, seen)
                    if (changes.isEmpty()) return@collect
                    withContext(Dispatchers.IO) { outbox.add(changes) }
                    sender.wake.value++
                }
        }
        sender.start(env.scope, accounts.changes)
    }
}

/** The core's raw ISO time ([LibraryEntry.lastWatched]) in epoch milliseconds; 0 when missing or unreadable. */
internal fun isoMillis(text: String?): Long {
    if (text.isNullOrBlank()) return 0
    return runCatching { java.time.Instant.parse(text).toEpochMilli() }
        .recoverCatching { java.time.OffsetDateTime.parse(text).toInstant().toEpochMilli() }.getOrDefault(0)
}
