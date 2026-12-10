package app.kleer.addons

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import app.kleer.ui.KleerIcons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Send from phone" (issue #67): a QR code for a one-time page on the home network where a phone pastes a link
 * (an addon's setup link, a magnet link) instead of typing it with the remote. The link goes to [onLink] on the main
 * thread, exactly as if it had been typed; the dialog closes a moment later and the screen carries on from there.
 * The link crosses the home network once over plain HTTP, like the Comet setup token; nothing is stored.
 */
@Composable
internal fun SendFromPhoneAction(television: Boolean, form: HandoffForm.Link, title: String, noNetwork: String,
    modifier: Modifier = Modifier, enabled: Boolean = true, label: String = "Send from phone", onLink: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var phone by remember { mutableStateOf<PhoneLink?>(null) }
    var server by remember { mutableStateOf<PhoneHandoffServer?>(null) }
    var result by remember { mutableStateOf<HandoffReply?>(null) }
    val latest by rememberUpdatedState(onLink)

    fun close() { server?.stop(); server = null; phone = null; result = null }
    DisposableEffect(Unit) { onDispose { server?.stop() } }
    LaunchedEffect(result?.done) { if (result?.done == true) { delay(1_500); close() } }

    fun open() {
        result = null
        val host = PhoneHandoffServer.localAddress()
        if (host == null) { phone = PhoneLink.NoNetwork; return }
        // Listens on the home-network address the QR code names only (not every interface: mobile data, VPN, IPv6).
        val bind = runCatching { java.net.InetAddress.getByName(host) }.getOrNull()
        val handoff = PhoneHandoffServer(scope, form = form, bindAddress = bind, onSubmit = { submission ->
            val link = submission.link.trim()
            val reply = if (link.isEmpty()) HandoffReply(false, form.empty)
                else { withContext(Dispatchers.Main) { latest(link) }; HandoffReply(true, "Sent. Pick up the remote and carry on on the TV.") }
            withContext(Dispatchers.Main) { result = reply }
            reply
        })
        scope.launch {
            val opened = try {
                withContext(Dispatchers.IO) {
                    val port = handoff.start()
                    val url = handoff.url(host, port)
                    url to configurationQr(url)
                }
            } catch (cancelled: CancellationException) { handoff.stop(); throw cancelled }
            catch (_: Exception) { handoff.stop(); null }
            if (opened == null) { phone = PhoneLink.NoNetwork; return@launch }
            server = handoff
            phone = PhoneLink.Ready(opened.first, opened.second)
        }
    }

    AddonAction(label, television, enabled = enabled, modifier = modifier, icon = KleerIcons.QrCode) { open() }
    phone?.let { link ->
        PhoneHandoffDialog(link, null, result, television, title = title,
            instructions = "Scan with a phone on the same Wi-Fi, paste the link on the page that opens and choose Send to TV.",
            noNetwork = noNetwork, onDismiss = ::close)
    }
}
