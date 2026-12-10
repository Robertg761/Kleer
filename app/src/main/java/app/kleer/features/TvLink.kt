package app.kleer.features

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import java.net.InetAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import app.kleer.playback.PlaybackPhase
import app.kleer.playback.PlaybackState
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A Kleer TV found on the home network. [id] is its link id (from the advertisement), when it gave one. */
internal data class FoundTv(val name: String, val id: String?, val host: InetAddress, val port: Int)

/**
 * The network service discovery the link needs, behind an interface (Robolectric cannot run NSD).
 * The TV advertises; the phone discovers and resolves.
 */
internal interface LinkDiscovery {
    fun advertise(name: String, tvId: String, port: Int)
    fun stopAdvertising()
    fun discover(onChange: (List<FoundTv>) -> Unit)
    fun stopDiscovery()
}

/** The phone's way to talk to a TV, behind an interface so phone screens can be tested with a stand-in TV. */
internal interface TvRemote {
    suspend fun pair(tv: FoundTv, showCode: (String) -> Unit): TvLinkClient.PairResult
    suspend fun send(tv: FoundTv, peer: LinkPeer, vararg commands: TvCommand): TvReply
}

/** A pairing waiting for OK on the TV. */
internal class PairRequest(val phoneName: String, val code: String, val answer: CompletableDeferred<Boolean>)

/**
 * "Play on TV": the process-wide state of both ends. On a TV, while Kleer is in the foreground, it listens and
 * advertises itself; on a phone, while Kleer is in the foreground, it looks for TVs. Nothing runs in the background
 * and nothing polls.
 */
internal object TvLink {
    const val PhonesSecret = "kleer-link-phones"
    const val TvsSecret = "kleer-link-tvs"
    private const val OwnIdSecret = "kleer-link-id"

    var discovery: LinkDiscovery? = null
    var remote: TvRemote? = null
    @Volatile var secrets: SecretStore? = null

    /** Phone: TVs on the network now. */
    val found = MutableStateFlow<List<FoundTv>>(emptyList())
    /** Phone: TVs this phone is paired with. */
    val pairedTvs = MutableStateFlow<List<LinkPeer>>(emptyList())
    /** TV: how many phones are paired. */
    val pairedPhones = MutableStateFlow(0)
    /** TV: the paired phones, kept in memory (read once from the secrets; a command never touches the Keystore). */
    @Volatile private var phoneList: List<LinkPeer> = emptyList()
    /** TV: pairing is possible only until this time (millis), set while the "Pair a phone" page is open. */
    @Volatile private var pairingOpenUntil = 0L
    const val PairingWindowMs = 2 * 60_000L
    internal var clock: () -> Long = System::currentTimeMillis

    /** TV: the viewer opened "Pair a phone"; phones may ask to pair for [PairingWindowMs]. */
    fun openPairing() { pairingOpenUntil = clock() + PairingWindowMs }
    /** TV: the pairing page closed; a `PAIR` is dropped silently again. */
    fun closePairing() { pairingOpenUntil = 0L; pairing.value?.answer?.complete(false); pairing.value = null }
    fun pairingOpen() = clock() < pairingOpenUntil
    fun pairingClosesAt() = pairingOpenUntil
    /** TV: the pairing waiting for OK. */
    val pairing = MutableStateFlow<PairRequest?>(null)
    /** TV: the text a phone types into Search, newest last. */
    val search = MutableStateFlow<TvCommand.Search?>(null)

    /** Phone: the paired TVs on the network now, with where to reach them. */
    fun reachable(found: List<FoundTv>, paired: List<LinkPeer>): List<Pair<FoundTv, LinkPeer>> =
        found.mapNotNull { tv -> paired.firstOrNull { it.id == tv.id }?.let { tv to it } }.distinctBy { it.second.id }

    fun unpaired(found: List<FoundTv>, paired: List<LinkPeer>) = found.filter { tv -> paired.none { it.id == tv.id } }

    private var server: TvLinkServer? = null
    private var starting = false
    private var generation = 0
    private var foreground = 0
    private var discoveryUsers = 0
    private var discovering = false
    private var env: FeatureStartEnv? = null

    /** Drops a play, open or search a phone left waiting (for "Who's watching?"). */
    fun dropHeld() {
        if (FeatureInbox.pending.value?.id in setOf(TvCommandPaneId, TvSearchPaneId)) FeatureInbox.clear()
    }

    /**
     * Phone: discovery runs only while something that shows TVs is on screen (a title page, "Your TV") and Kleer is
     * in the foreground. Call [releaseDiscovery] when it leaves. Main thread.
     */
    fun holdDiscovery() { discoveryUsers++; updateDiscovery() }
    fun releaseDiscovery() { discoveryUsers = (discoveryUsers - 1).coerceAtLeast(0); updateDiscovery() }
    private fun updateDiscovery() {
        val want = foreground > 0 && discoveryUsers > 0 && env?.television == false
        if (want && !discovering) { discovering = true; discovery?.discover { found.value = it } }
        else if (!want && discovering) { discovering = false; discovery?.stopDiscovery(); found.value = emptyList() }
    }

    fun start(env: FeatureStartEnv) {
        val store = env.secrets
        secrets = store
        env.scope.launch {
            pairedTvs.value = LinkPeers.decode(runCatching { store.get(TvsSecret) }.getOrNull())
            phoneList = LinkPeers.decode(runCatching { store.get(PhonesSecret) }.getOrNull())
            pairedPhones.value = phoneList.size
        }
        if (env.television) env.scope.launch {
            // A held command belongs to the profile that was watching: a switch drops it (see TvLinkCommands).
            runCatching { env.profileIds().drop(1).collect { dropHeld() } }
        }
        this.env = env
        val app = env.context as? Application ?: return
        if (discovery == null) discovery = NsdLinkDiscovery(app)
        if (remote == null) remote = SocketTvRemote(env.scope)
        // The shell shows now, so Kleer is in the foreground; from here on activities say when it is not.
        foreground = 1
        resume(env)
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { if (foreground++ == 0) resume(env) }
            override fun onActivityStopped(activity: Activity) { if (--foreground <= 0) { foreground = 0; pause() } }
            override fun onActivityCreated(activity: Activity, state: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    private fun resume(env: FeatureStartEnv) {
        if (env.television) startTv(env) else updateDiscovery()
    }

    private fun pause() {
        generation++
        server?.stop(); server = null
        discovery?.stopAdvertising()
        updateDiscovery()
        closePairing()
    }

    /** Main thread. Never two servers: a start that finishes after Kleer left the foreground stops what it made. */
    private fun startTv(env: FeatureStartEnv) {
        if (server != null || starting) return
        starting = true
        val started = generation
        val name = deviceName(env.context)
        env.scope.launch {
            var created: TvLinkServer? = null
            var port: Int? = null
            var tvId = ""
            try {
                tvId = ownId(env.secrets)
                val handler = TvLinkCommands(env.playback.state, name)
                val address = withContext(Dispatchers.IO) { homeAddress() }
                if (address != null) {
                    created = TvLinkServer(tvId, { name }, phones = { phoneList },
                        remember = { peer -> rememberPhone(env.secrets, peer) },
                        pairingOpen = ::pairingOpen,
                        confirm = { phoneName, code -> confirmOnTv(phoneName, code) },
                        onCommand = { withContext(Dispatchers.Main) { handler.handle(it) } },
                        bindAddress = address)
                    port = runCatching { withContext(Dispatchers.IO) { created.start() } }.getOrNull()
                }
            } finally { starting = false }
            val server0 = created ?: return@launch
            if (port == null) return@launch
            if (generation != started || foreground <= 0 || server != null) {
                server0.stop()
                if (foreground > 0 && server == null) startTv(env)
                return@launch
            }
            server = server0
            discovery?.advertise(name, tvId, port)
        }
    }

    /**
     * The address the TV listens on: a private (site-local) IPv4 address of a network that is up, so the link is
     * never reachable from outside the home through a public IPv6 address. None: the link stays off.
     */
    fun homeAddress(): InetAddress? = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is java.net.Inet4Address && it.isSiteLocalAddress }
    }.getOrNull()

    private suspend fun rememberPhone(store: SecretStore, peer: LinkPeer) {
        val list = LinkPeers.add(phoneList, peer)
        phoneList = list
        runCatching { store.set(PhonesSecret, LinkPeers.encode(list)) }
        pairedPhones.value = list.size
    }

    /** The pairing page is open (the server checked); it shows the phone's name and code until answered. */
    private suspend fun confirmOnTv(phoneName: String, code: String): Boolean {
        val request = PairRequest(phoneName, code, CompletableDeferred())
        pairing.value?.answer?.complete(false)
        pairing.value = request
        return try { request.answer.await() } finally { pairing.compareAndSet(request, null) }
    }

    suspend fun forgetPhones() { phoneList = emptyList(); secrets?.set(PhonesSecret, null); pairedPhones.value = 0 }

    suspend fun rememberTv(tv: LinkPeer) {
        val list = LinkPeers.add(pairedTvs.value, tv, max = 4)
        secrets?.set(TvsSecret, LinkPeers.encode(list)); pairedTvs.value = list
    }

    suspend fun forgetTv(id: String) {
        val list = pairedTvs.value.filter { it.id != id }
        secrets?.set(TvsSecret, LinkPeers.encode(list).ifEmpty { null }); pairedTvs.value = list
    }

    /** This device's link id: random, made once, kept with the secrets. */
    /** When it cannot be stored (no Keystore), it lasts this run only: phones pair again after a restart. */
    suspend fun ownId(store: SecretStore): String = runCatching { store.get(OwnIdSecret) }.getOrNull()
        ?: TvLinkProtocol.b64(TvLinkProtocol.nonce(12)).also { id -> runCatching { store.set(OwnIdSecret, id) } }

    fun deviceName(context: Context): String =
        runCatching { Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: Build.MODEL?.takeIf { it.isNotBlank() } ?: "Kleer TV"

    internal fun resetForTests() {
        server?.stop(); server = null; discovery = null; remote = null; secrets = null; foreground = 0
        starting = false; discoveryUsers = 0; discovering = false; env = null; phoneList = emptyList(); pairingOpenUntil = 0L
        clock = System::currentTimeMillis
        found.value = emptyList(); pairedTvs.value = emptyList(); pairedPhones.value = 0; pairing.value = null; search.value = null
    }
}

/** The phone's real remote: a socket per pairing or command, off the main thread. */
internal class SocketTvRemote(private val scope: CoroutineScope) : TvRemote {
    private suspend fun client(): TvLinkClient {
        val store = TvLink.secrets ?: SecretStore.inMemory()
        return TvLinkClient(TvLink.ownId(store), Build.MODEL ?: "Phone")
    }
    override suspend fun pair(tv: FoundTv, showCode: (String) -> Unit): TvLinkClient.PairResult {
        val client = client()
        return withContext(Dispatchers.IO) { client.pair(tv.host, tv.port) { code -> scope.launch(Dispatchers.Main) { showCode(code) } } }
    }
    override suspend fun send(tv: FoundTv, peer: LinkPeer, vararg commands: TvCommand): TvReply {
        val client = client()
        return withContext(Dispatchers.IO) { client.send(tv.host, tv.port, peer, *commands) }
    }
}

/**
 * NSD: the TV registers `_kleer._tcp` with its name and link id; the phone discovers and resolves one service at a
 * time (before Android 14, a second resolve while one runs fails with FAILURE_ALREADY_ACTIVE). A lost service is
 * dropped. Registration is redone each time Kleer comes to the foreground, so a new network address is announced.
 */
internal class NsdLinkDiscovery(context: Context) : LinkDiscovery {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var registration: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val resolved = linkedMapOf<String, FoundTv>()
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var report: (List<FoundTv>) -> Unit = {}

    override fun advertise(name: String, tvId: String, port: Int) {
        stopAdvertising()
        val info = NsdServiceInfo().apply { serviceName = name.take(60); serviceType = TvLinkProtocol.ServiceType; this.port = port; setAttribute("id", tvId) }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) { if (registration === this) registration = null }
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) {}
        }
        registration = listener
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }.onFailure { registration = null }
    }

    override fun stopAdvertising() { registration?.let { runCatching { nsd.unregisterService(it) } }; registration = null }

    override fun discover(onChange: (List<FoundTv>) -> Unit) {
        if (discoveryListener != null) return
        report = onChange
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, error: Int) { if (discoveryListener === this) discoveryListener = null }
            override fun onStopDiscoveryFailed(type: String, error: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) { synchronized(queue) { queue.addLast(info) }; next() }
            override fun onServiceLost(info: NsdServiceInfo) {
                val list = synchronized(resolved) { resolved.remove(info.serviceName); resolved.values.toList() }
                report(list)
            }
        }
        discoveryListener = listener
        runCatching { nsd.discoverServices(TvLinkProtocol.ServiceType, NsdManager.PROTOCOL_DNS_SD, listener) }.onFailure { discoveryListener = null }
    }

    @Suppress("DEPRECATION")
    private fun next() {
        val info = synchronized(queue) { if (resolving) return; queue.removeFirstOrNull()?.also { resolving = true } } ?: return
        runCatching {
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, error: Int) { done() }
                override fun onServiceResolved(info: NsdServiceInfo) {
                    val host = info.host
                    if (host != null) {
                        val id = info.attributes["id"]?.toString(Charsets.UTF_8)
                        val list = synchronized(resolved) { resolved[info.serviceName] = FoundTv(info.serviceName, id, host, info.port); resolved.values.toList() }
                        report(list)
                    }
                    done()
                }
            })
        }.onFailure { done() }
    }

    private fun done() { synchronized(queue) { resolving = false }; next() }

    override fun stopDiscovery() {
        discoveryListener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        discoveryListener = null
        synchronized(resolved) { resolved.clear() }
        synchronized(queue) { queue.clear() }
    }
}

/**
 * The TV's answer to each command: what to open, through the inbox, as if done with the remote.
 *
 * While the player is open (playing, paused, buffering, starting, ended or failed) every command but a ping is refused at once,
 * from [playback], and nothing is queued: a search would type over the film, a play would replace it. Otherwise the
 * request goes to the inbox; if "Who's watching?" holds it, it waits at most [holdMs] and is dropped on a profile
 * switch ([TvLink.dropHeld]).
 */
internal class TvLinkCommands(private val playback: StateFlow<PlaybackState>, private val tvName: String,
    private val waitMs: Long = 1_500, private val holdMs: Long = 60_000) {

    companion object {
        /**
         * The gate every phone command passes before anything is opened, played or typed on the TV. Return null to
         * allow it, or the refusal the phone shows. Default: allow everything.
         *
         * For the PIN and kids lane: set this once (for example in your module's `onStart`) to check the profile
         * watching on the TV now, e.g. refuse a [TvCommand.Play] or [TvCommand.Open] of a title the active profile may
         * not see, or every command while a kids profile is active. It runs on the main thread and must be quick.
         * A request already held for "Who's watching?" is dropped when the profile changes, so it never starts
         * under a profile this gate did not see.
         */
        @Volatile var commandGate: (TvCommand) -> TvReply? = { null }

        /**
         * The phases in which the player is open on the TV. An ended or failed video still shows the player (Up next,
         * the failure and its choices) until the viewer leaves it, which stops the player (back to IDLE): a request held
         * until then would start a minute later, over whatever the viewer chose next.
         */
        private val PlayerOpen = setOf(PlaybackPhase.RESOLVING, PlaybackPhase.BUFFERING, PlaybackPhase.PLAYING, PlaybackPhase.PAUSED,
            PlaybackPhase.ENDED, PlaybackPhase.FAILED)
    }

    suspend fun handle(command: TvCommand): TvReply {
        if (command == TvCommand.Ping) return TvReply(true, "Connected to $tvName")
        commandGate(command)?.let { return it }
        if (playback.value.phase in PlayerOpen) return TvReply(false, when (command) {
            is TvCommand.Search -> "$tvName is playing something."
            else -> "Stop what is playing on $tvName first."
        })
        val argument = when (command) {
            TvCommand.Ping -> null
            is TvCommand.Open -> "o|${command.type}|${command.id}"
            is TvCommand.Play -> "p|${command.type}|${command.id}|${command.videoId ?: command.id}"
            is TvCommand.Search -> { TvLink.search.value = command; null }
        }
        val paneId = if (command is TvCommand.Search) TvSearchPaneId else TvCommandPaneId
        if (command is TvCommand.Search && TvSearchPage.showing) return TvReply(true, "Typing on $tvName")
        FeatureInbox.open(paneId, argument, holdMs)
        val request = FeatureInbox.pending.value
        var waited = 0L
        while (FeatureInbox.pending.value === request && request != null && waited < waitMs) { delay(50); waited += 50 }
        if (FeatureInbox.pending.value === request && request != null) {
            return TvReply(false, "Choose who's watching on $tvName first. It starts then, within a minute.")
        }
        return TvReply(true, when (command) {
            is TvCommand.Play -> "Playing on $tvName"
            is TvCommand.Open -> "Opened on $tvName"
            else -> "Typing on $tvName"
        })
    }
}
