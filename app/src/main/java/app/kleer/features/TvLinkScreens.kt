@file:OptIn(kotlinx.coroutines.FlowPreview::class)

package app.kleer.features

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import app.kleer.ui.ButtonVariant
import app.kleer.ui.CinemaButton
import app.kleer.ui.CinemaListRow
import app.kleer.ui.CinemaStyle
import app.kleer.ui.CinemaText
import app.kleer.ui.CinemaTextField
import app.kleer.ui.KleerIcons
import app.kleer.ui.LocalTelevision
import app.kleer.ui.PosterCard
import app.kleer.ui.SettingsCard
import app.kleer.ui.rememberFocusOnAppear
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

internal const val TvCommandPaneId = "tv-link"
internal const val TvPairPaneId = "tv-link-pair"
internal const val TvSearchPaneId = "tv-link-search"
internal const val PhoneTvPaneId = "phone-tv"

// ---------------------------------------------------------------- TV

/**
 * TV: a phone's "open" or "play", carried out as the remote would: the title's page opens, then its own Play starts
 * (this TV's source choice, this TV's profile). Back from the player returns to the title page; Back from there
 * leaves this page too, to wherever the TV was.
 */
internal object TvCommandPage : FeaturePane {
    override val id = TvCommandPaneId
    @Composable override fun Content(env: FeaturePaneEnv) {
        var done by rememberSaveable(env.argument) { mutableStateOf(false) }
        LaunchedEffect(env.argument) {
            if (done) { env.back(); return@LaunchedEffect }
            done = true
            val p = env.argument.orEmpty().split('|')
            // Checked when the command runs, under the profile chosen by then (a kids profile refuses what it may not show).
            if (p.size >= 3 && app.kleer.features.kids.KidsGate.refuses(p[1], p[2])) { env.back(); return@LaunchedEffect }
            // A play's video is the title or one of its episodes, never another title under an allowed one's name.
            if (p.size == 4 && !app.kleer.features.kids.KidsGate.videoBelongs(p[2], p[3])) { env.back(); return@LaunchedEffect }
            when {
                p.size == 3 && p[0] == "o" -> env.openTitle(p[1], p[2])
                p.size == 4 && p[0] == "p" -> { env.openTitle(p[1], p[2]); env.play(p[1], p[2], p[3]) }
                else -> env.back()
            }
        }
        FeaturePaneScaffold("From your phone", env) {}
    }
}

/**
 * TV: "Pair a phone", opened only from Settings > Phones. While it is open (at most [TvLink.PairingWindowMs]) a phone
 * may ask to pair; at any other time the TV ignores such a request. A request shows the phone's name and the code,
 * with focus on "Don't pair": the viewer moves to "Pair" to accept.
 */
internal object TvPairPage : FeaturePane {
    override val id = TvPairPaneId
    @Composable override fun Content(env: FeaturePaneEnv) {
        val request by TvLink.pairing.collectAsState()
        val tv = LocalTelevision.current
        var open by remember { mutableStateOf(true) }
        DisposableEffect(Unit) { TvLink.openPairing(); onDispose { TvLink.closePairing() } }
        LaunchedEffect(Unit) { delay(TvLink.PairingWindowMs); open = false }
        FeaturePaneScaffold("Pair a phone", env, subtitle = request?.phoneName ?: "Play on this TV from your phone") {
            val r = request
            if (r == null) item(key = "wait") {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    CinemaText(if (open) "On your phone, open a title or Settings > Your TV in Kleer and choose Connect. This page shows a code to check."
                        else "Pairing has closed. Open Pair a phone again to pair.", style = CinemaStyle.BodyL)
                    CinemaButton("Done", { env.back() }, rememberFocusOnAppear(tv))
                }
            } else item(key = "code:${r.code}") {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    CinemaText("Check that your phone shows this code:", style = CinemaStyle.BodyL)
                    CinemaText(r.code.chunked(3).joinToString(" "), style = CinemaStyle.TitleL, tabular = true)
                    CinemaText("Once paired, the phone can play titles here and type into Search. It plays with the profile watching on this TV.",
                        muted = true, style = CinemaStyle.BodyM)
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CinemaButton("Pair", { r.answer.complete(true); env.back() }, variant = ButtonVariant.Primary)
                        CinemaButton("Don't pair", { r.answer.complete(false); env.back() }, rememberFocusOnAppear(tv))
                    }
                }
            }
        }
    }
}

/**
 * TV: Search as typed on a phone. The query follows the phone (debounced); results are the TV's own Search results.
 * When the phone presses Enter, focus goes to the first result.
 */
internal object TvSearchPage : FeaturePane {
    override val id = TvSearchPaneId
    @Volatile var showing = false
    @Composable override fun Content(env: FeaturePaneEnv) {
        val typed by TvLink.search.collectAsState()
        val tv = LocalTelevision.current
        val first = remember { FocusRequester() }
        DisposableEffect(Unit) { showing = true; onDispose { showing = false } }
        val query = typed?.text.orEmpty().trim()
        LaunchedEffect(typed) {
            if (query.isNotEmpty() && typed?.done != true) delay(160)
            env.model.search(query, remember = typed?.done == true)
        }
        val matching = query.isNotEmpty() && env.state.query == query
        val results = if (matching) env.state.searchRows else emptyList()
        val rows = results.filter { it.items.isNotEmpty() }
        LaunchedEffect(typed, rows.isNotEmpty()) {
            if (typed?.done == true && rows.isNotEmpty()) {
                androidx.compose.runtime.withFrameNanos { }
                runCatching { first.requestFocus() }
            }
        }
        FeaturePaneScaffold("Search", env, subtitle = typed?.text?.ifBlank { null }?.let { "“$it” typed on your phone" } ?: "Type on your phone") {
            if (rows.isEmpty()) item(key = "none") {
                val failed = results.any { row -> row.error?.let { it.category != app.kleer.core.CoreErrorCategory.UNAVAILABLE } == true } || matching && env.state.message != null
                val label = when {
                    query.isEmpty() -> "Waiting for your phone…"
                    !matching || env.state.searchLoading -> "Searching…"
                    failed -> "Search failed"
                    results.isEmpty() && env.state.addons.none { it.enabled && it.catalogs.any { c -> "search" in c.extraNames || c.extra.any { extra -> extra.name == "search" } } } -> "No search addons"
                    else -> "No results for “$query”"
                }
                CinemaText(label, muted = true, style = CinemaStyle.BodyL)
                if (failed && !env.state.searchLoading) CinemaButton("Retry", { env.model.search(query) }, rememberFocusOnAppear(tv))
            }
            rows.forEachIndexed { rowIndex, row ->
                item(key = "row:${row.key}") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        CinemaText(row.name, style = CinemaStyle.BodyL)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(horizontal = 2.dp)) {
                            itemsIndexed(row.items.take(20), key = { _, it -> it.id }) { index, item ->
                                PosterCard(item.name, item.poster, { env.openTitle(item.type, item.id) },
                                    if (rowIndex == 0 && index == 0) Modifier.focusRequester(first).then(rememberFocusOnAppear(tv)) else Modifier, showTitle = true)
                            }
                        }
                    }
                }
            }
        }
    }
}

internal const val TvPhonesCardName = "Phones"

/** TV Settings, "Phones": "Pair a phone" (the only way to pair), and "Forget paired phones" while any are. */
internal object TvLinkTvSettings : SettingsSlot {
    override val id = "tv-link-phones"
    @Composable override fun shows(env: SettingsSlotEnv): Boolean = env.television && !app.kleer.features.kids.KidsMode.rememberActive(env)
    @Composable override fun Content(env: SettingsSlotEnv) {
        val count by TvLink.pairedPhones.collectAsState()
        val scope = rememberCoroutineScope()
        SettingsCard(TvPhonesCardName) {
            CinemaListRow("Pair a phone", env.opener(TvPairPaneId), supporting = "Play here from Kleer on your phone",
                icon = KleerIcons.Tv, onClick = { env.openPane(TvPairPaneId) })
            if (count > 0) CinemaListRow("Forget paired phones", supporting = if (count == 1) "1 phone can play here" else "$count phones can play here",
                icon = KleerIcons.Tv, chevron = false, onClick = { scope.launch { TvLink.forgetPhones(); env.showMessage("Paired phones forgotten") } })
        }
    }
}

// ---------------------------------------------------------------- phone

/**
 * Phone, on a title page: "Play on TV" while a paired TV is on the network, "Connect a TV" while only unpaired ones
 * are. With no Kleer TV around there is no button at all.
 */
internal object PlayOnTvAction : TitleAction {
    override val key = "play-on-tv"
    override val placement = Placement.PhoneOnly
    @Composable override fun button(target: TitleTarget, env: FeatureEnv): TitleButton? {
        DisposableEffect(Unit) { TvLink.holdDiscovery(); onDispose { TvLink.releaseDiscovery() } }
        val found by TvLink.found.collectAsState()
        val paired by TvLink.pairedTvs.collectAsState()
        val reachable = TvLink.reachable(found, paired)
        val scope = rememberCoroutineScope()
        val media = target.media
        val video = target.episode?.id ?: media.id
        // A kids profile may play on a TV already paired (the TV checks the title) but never pairs a new one.
        val kids = app.kleer.features.kids.KidsMode.rememberActive(env)
        return when {
            reachable.size == 1 -> TitleButton("Play on TV", KleerIcons.Tv, "Play ${media.name} on ${reachable[0].second.name}") {
                scope.launch { playOnTv(env, reachable[0].first, reachable[0].second, media.type, media.id, video) }
            }
            reachable.size > 1 -> TitleButton("Play on TV", KleerIcons.Tv, "Play ${media.name} on a TV") {
                env.openPane(PhoneTvPaneId, "p|${media.type}|${media.id}|$video")
            }
            !kids && TvLink.unpaired(found, paired).isNotEmpty() -> TitleButton("Connect a TV", KleerIcons.Tv, "Connect a TV to play ${media.name} there") {
                env.openPane(PhoneTvPaneId, "c")
            }
            else -> null
        }
    }
}

/** Phone, on an episode's hold sheet: play that episode on the TV. Only with exactly one paired TV reachable. */
internal object PlayEpisodeOnTv : EpisodeAction {
    override val key = "play-episode-on-tv"
    override val placement = Placement.PhoneOnly
    /** One scope for every tap; the send outlives the sheet that closes. */
    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main) }
    override fun action(series: app.kleer.core.MediaItem, episode: app.kleer.core.VideoInfo, env: FeatureEnv): EpisodeActionItem? {
        val reachable = TvLink.reachable(TvLink.found.value, TvLink.pairedTvs.value)
        return when {
            reachable.isEmpty() -> null
            reachable.size == 1 -> EpisodeActionItem("Play on ${reachable[0].second.name}") {
                scope.launch { playOnTv(env, reachable[0].first, reachable[0].second, series.type, series.id, episode.id) }
            }
            else -> EpisodeActionItem("Play on TV") { env.openPane(PhoneTvPaneId, "p|${series.type}|${series.id}|${episode.id}") }
        }
    }
}

internal suspend fun playOnTv(env: FeatureEnv, tv: FoundTv, peer: LinkPeer, type: String, id: String, videoId: String) {
    val remote = TvLink.remote ?: return env.showMessage("Could not reach ${peer.name}.")
    val reply = remote.send(tv, peer, TvCommand.Play(type, id, videoId))
    env.showMessage(reply.message)
}

/**
 * Phone: the TVs page. Argument `p|type|id|video` chooses a TV to play on; `c` connects (pairs) a TV; none lists
 * the TVs with "Type on TV" and "Forget this TV".
 */
internal object PhoneTvPage : FeaturePane {
    override val id = PhoneTvPaneId
    @Composable override fun Content(env: FeaturePaneEnv) {
        DisposableEffect(Unit) { TvLink.holdDiscovery(); onDispose { TvLink.releaseDiscovery() } }
        val found by TvLink.found.collectAsState()
        val paired by TvLink.pairedTvs.collectAsState()
        val scope = rememberCoroutineScope()
        val reachable = TvLink.reachable(found, paired)
        val unpaired = TvLink.unpaired(found, paired)
        var check by remember { mutableStateOf<TvLinkClient.PairResult.Paired?>(null) }
        val play = env.argument?.split('|')?.takeIf { it.size == 4 && it[0] == "p" }
        var code by remember { mutableStateOf<String?>(null) }
        var status by remember { mutableStateOf<String?>(null) }
        var typingOn by remember { mutableStateOf<String?>(null) }
        var text by remember { mutableStateOf("") }
        val typingTv = reachable.firstOrNull { it.second.id == typingOn }
        val sends = remember { Mutex() }
        var submitted by remember { mutableStateOf(false) }
        LaunchedEffect(typingTv, text, submitted) {
            if (submitted) return@LaunchedEffect
            val target = typingTv ?: return@LaunchedEffect
            val edit = text
            if (edit.isNotEmpty()) delay(200)
            sends.withLock {
                if (!submitted && edit == text) TvLink.remote?.send(target.first, target.second, TvCommand.Search(edit, done = false))
            }
        }
        FeaturePaneScaffold(if (play != null) "Play on TV" else "Your TV", env,
            subtitle = "The TV plays with the profile watching on it.") {
            status?.let { item(key = "status") { CinemaText(it, style = CinemaStyle.BodyL) } }
            code?.let { shown -> item(key = "code") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    CinemaText("Check that the TV shows ${shown.chunked(3).joinToString(" ")}", style = CinemaStyle.BodyL)
                    CinemaText("Then choose Pair on the TV.", muted = true, style = CinemaStyle.BodyM)
                }
            } }
            check?.let { paired0 -> item(key = "check") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    CinemaText("Does the TV show ${paired0.code.chunked(3).joinToString(" ")}?", style = CinemaStyle.BodyL)
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CinemaButton("Yes", { check = null; scope.launch { TvLink.rememberTv(paired0.tv); status = "Connected to ${paired0.tv.name}" } }, variant = ButtonVariant.Primary)
                        CinemaButton("No", { check = null; status = "Not connected. If the codes differ, another device may be pretending to be your TV." })
                    }
                }
            } }
            if (typingTv != null) item(key = "type") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    CinemaTextField(text, { submitted = false; text = it }, "Type on ${typingTv.second.name}", Modifier.fillMaxWidth(), onImeAction = {
                        submitted = true
                        val final = text
                        scope.launch { sends.withLock {
                            if (submitted && final == text) status = TvLink.remote?.send(typingTv.first, typingTv.second, TvCommand.Search(final, done = true))?.message
                        } }
                    })
                }
            }
            items(reachable.size) { index ->
                val (tv, peer) = reachable[index]
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (play != null) CinemaListRow(peer.name, supporting = "Play here", icon = KleerIcons.Tv, onClick = {
                        scope.launch { val reply = TvLink.remote?.send(tv, peer, TvCommand.Play(play[1], play[2], play[3])); env.showMessage(reply?.message ?: "Could not reach ${peer.name}."); if (reply?.ok == true) env.back() }
                    }) else {
                        CinemaListRow("Type on ${peer.name}", supporting = "What you type shows in the TV's Search", icon = KleerIcons.Tv, onClick = {
                            typingOn = peer.id; text = ""; submitted = false
                        })
                    }
                }
            }
            if (play == null) items(paired.size) { index ->
                val peer = paired[index]
                CinemaListRow("Forget ${peer.name}", supporting = "This phone stops playing there", chevron = false, onClick = {
                    scope.launch { TvLink.forgetTv(peer.id); env.showMessage("${peer.name} forgotten") }
                })
            }
            items(unpaired.size) { index ->
                val tv = unpaired[index]
                CinemaListRow("Connect ${tv.name}", supporting = "First, on the TV: Settings > $TvPhonesCardName > Pair a phone", icon = KleerIcons.Tv, onClick = {
                    val remote = TvLink.remote ?: return@CinemaListRow
                    status = "Look at ${tv.name}…"; check = null
                    scope.launch {
                        when (val result = remote.pair(tv) { code = it }) {
                            is TvLinkClient.PairResult.Paired -> { check = result; status = null; code = null }
                            is TvLinkClient.PairResult.Failed -> { status = result.message; code = null }
                        }
                    }
                })
            }
            if (reachable.isEmpty() && unpaired.isEmpty()) item(key = "none") {
                CinemaText("No Kleer TV found. Open Kleer on the TV and keep this phone on the same Wi-Fi.", muted = true, style = CinemaStyle.BodyL)
            }
        }
    }
}

/** Phone Settings: "Your TV", while a TV is paired or one is on the network. */
internal object TvLinkPhoneSettings : SettingsSlot {
    override val id = "tv-link-tv"
    @Composable override fun shows(env: SettingsSlotEnv): Boolean =
        !env.television && !app.kleer.features.kids.KidsMode.rememberActive(env) &&
            (TvLink.pairedTvs.collectAsState().value.isNotEmpty() || TvLink.found.collectAsState().value.isNotEmpty())
    @Composable override fun Content(env: SettingsSlotEnv) {
        val paired by TvLink.pairedTvs.collectAsState()
        SettingsCard("Your TV") {
            CinemaListRow("Play on TV and Type on TV", env.opener(PhoneTvPaneId),
                supporting = if (paired.isEmpty()) "Connect a TV on this Wi-Fi" else paired.joinToString { it.name },
                icon = KleerIcons.Tv, onClick = { env.openPane(PhoneTvPaneId) })
        }
    }
}
