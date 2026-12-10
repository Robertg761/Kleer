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
    /** TV: the pairing waiting for OK. */
    val pairing = MutableStateFlow<PairRequest?>(null)
    /** TV: the text a phone types into Search, newest last. */
    val search = MutableStateFlow<TvCommand.Search?>(null)

    /** Phone: the paired TVs on the network now, with where to reach them. */
    fun reachable(found: List<FoundTv>, paired: List<LinkPeer>): List<Pair<FoundTv, LinkPeer>> =
        found.mapNotNull { tv -> paired.firstOrNull { it.id == tv.id }?.let { tv to it } }.distinctBy { it.second.id }

    fun unpaired(found: List<FoundTv>, paired: List<LinkPeer>) = found.filter { tv -> paired.none { it.id == tv.id } }

    private var server: TvLinkServer? = null
    private var foreground = 0

    fun start(env: FeatureStartEnv) {
        val store = env.secrets
        secrets = store
        env.scope.launch {
            pairedTvs.value = LinkPeers.decode(runCatching { store.get(TvsSecret) }.getOrNull())
            pairedPhones.value = LinkPeers.decode(runCatching { store.get(PhonesSecret) }.getOrNull()).size
        }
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
        if (env.television) startTv(env)
        else discovery?.discover { found.value = it }
    }

    private fun pause() {
        server?.stop(); server = null
        discovery?.stopAdvertising()
        discovery?.stopDiscovery()
        found.value = emptyList()
        pairing.value?.answer?.complete(false); pairing.value = null
    }

    private fun startTv(env: FeatureStartEnv) {
        if (server != null) return
        val name = deviceName(env.context)
        env.scope.launch {
            val tvId = ownId(env.secrets)
            val handler = TvLinkCommands(env.playback.nowPlaying, name)
            val created = TvLinkServer(env.scope, tvId, { name }, phones = { phones(env.secrets) },
                remember = { peer -> val list = LinkPeers.add(phones(env.secrets), peer); runCatching { env.secrets.set(PhonesSecret, LinkPeers.encode(list)) }; pairedPhones.value = list.size },
                confirm = { phoneName, code -> confirmOnTv(phoneName, code) },
                onCommand = { withContext(Dispatchers.Main) { handler.handle(it) } })
            val port = runCatching { withContext(Dispatchers.IO) { created.start() } }.getOrNull() ?: return@launch
            server = created
            discovery?.advertise(name, tvId, port)
        }
    }

    private suspend fun confirmOnTv(phoneName: String, code: String): Boolean {
        val request = PairRequest(phoneName, code, CompletableDeferred())
        pairing.value?.answer?.complete(false)
        pairing.value = request
        FeatureInbox.open(TvPairPaneId)
        return try { request.answer.await() } finally { pairing.compareAndSet(request, null) }
    }

    suspend fun phones(store: SecretStore): List<LinkPeer> = LinkPeers.decode(runCatching { store.get(PhonesSecret) }.getOrNull())

    suspend fun forgetPhones() { secrets?.set(PhonesSecret, null); pairedPhones.value = 0 }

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

/** The TV's answer to each command: what to open, through the inbox, as if done with the remote. */
internal class TvLinkCommands(private val nowPlaying: StateFlow<*>, private val tvName: String,
    private val waitMs: Long = 1_500) {
    suspend fun handle(command: TvCommand): TvReply {
        val argument = when (command) {
            TvCommand.Ping -> return TvReply(true, "Connected to $tvName")
            is TvCommand.Open -> "o|${command.type}|${command.id}"
            is TvCommand.Play -> "p|${command.type}|${command.id}|${command.videoId ?: command.id}"
            is TvCommand.Search -> { TvLink.search.value = command; null }
        }
        val paneId = if (command is TvCommand.Search) TvSearchPaneId else TvCommandPaneId
        if (command is TvCommand.Search && TvSearchPage.showing) return TvReply(true, "Typing on $tvName")
        FeatureInbox.open(paneId, argument)
        val request = FeatureInbox.pending.value
        var waited = 0L
        while (FeatureInbox.pending.value === request && request != null && waited < waitMs) { delay(50); waited += 50 }
        if (FeatureInbox.pending.value === request && request != null) {
            return TvReply(false, if (nowPlaying.value != null) "$tvName is playing something. It starts when that is stopped there."
                else "Choose who's watching on $tvName first. It starts then.")
        }
        return TvReply(true, when (command) {
            is TvCommand.Play -> "Playing on $tvName"
            is TvCommand.Open -> "Opened on $tvName"
            else -> "Typing on $tvName"
        })
    }
}
