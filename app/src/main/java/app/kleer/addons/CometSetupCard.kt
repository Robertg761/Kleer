package app.kleer.addons

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import app.kleer.core.CoreCommand
import app.kleer.core.CoreCommandResult
import app.kleer.core.CoreFacade
import app.kleer.ui.CinemaColors
import app.kleer.ui.CinemaShapes
import app.kleer.ui.CinemaStyle
import app.kleer.ui.CinemaText
import app.kleer.ui.FeedbackTone
import app.kleer.ui.InlineBanner
import app.kleer.ui.QrCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun cometSetupFlow(core: CoreFacade) = CometSetupFlow(
    verifier = RealDebridVerifier.Network,
    installed = { core.state.value.addons },
    install = { url ->
        val reviewed = core.previewAddon(url)
        reviewed != null && core.dispatchWithResult(CoreCommand.InstallPreview(reviewed)) == CoreCommandResult.Success
    },
    remove = { key -> core.dispatchWithResult(CoreCommand.RemoveAddon(key)) },
    enable = { key -> core.dispatchWithResult(CoreCommand.SetAddonEnabled(key, true)) },
)

internal sealed interface PhoneLink {
    data class Ready(val url: String, val qr: Bitmap) : PhoneLink { override fun toString() = "Ready([private])" }
    data object NoNetwork : PhoneLink
}

/**
 * Comet with Real-Debrid in one step. The phone path shows a QR code for a one-time page on the home
 * network; the token typed there (or here, masked) never leaves memory except inside the Comet link.
 */
@Composable
internal fun CometSetupCard(core: CoreFacade, television: Boolean, cometInstalled: Boolean,
    onPrivateInput: (Boolean) -> Unit = {}) {
    val scope = rememberCoroutineScope()
    val flow = remember(core) { cometSetupFlow(core) }
    var phone by remember { mutableStateOf<PhoneLink?>(null) }
    var server by remember { mutableStateOf<PhoneHandoffServer?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<HandoffReply?>(null) }
    var finished by remember { mutableStateOf(false) }
    var typing by remember { mutableStateOf(false) }
    var token by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<HandoffReply?>(null) }

    // With a remote, the button that was pressed is replaced by the field: focus goes into the field, and comes back to
    // the button when the field closes. It used to fall to "Back" at the top of the screen both times.
    val typeFocus = remember { FocusRequester() }
    val tokenFocus = remember { FocusRequester() }
    var typingSeen by remember { mutableStateOf(false) }
    if (television) LaunchedEffect(typing) {
        if (typing == typingSeen) return@LaunchedEffect
        typingSeen = typing
        repeat(6) { withFrameNanos { }; if (runCatching { (if (typing) tokenFocus else typeFocus).requestFocus() }.isSuccess) return@LaunchedEffect }
    }

    fun closePhone() { server?.stop(); server = null; phone = null; status = null; result = null; finished = false }
    DisposableEffect(Unit) { onDispose { server?.stop() } }
    LaunchedEffect(typing && token.isNotEmpty()) { onPrivateInput(typing && token.isNotEmpty()) }

    fun openPhone() {
        message = null; status = null; result = null; finished = false
        val host = PhoneHandoffServer.localAddress()
        if (host == null) { phone = PhoneLink.NoNetwork; return }
        val handoff = PhoneHandoffServer(scope, onSubmit = { submission ->
            status = "Connecting to Real-Debrid…"; result = null
            val reply = flow.submit(submission)
            status = null; result = reply; finished = reply.done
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

    LaunchedEffect(finished) { if (finished) { delay(4_000); closePhone() } }

    Column(Modifier.fillMaxWidth().background(CinemaColors.Surface2, CinemaShapes.L)
        .border(1.dp, CinemaColors.Accent.copy(alpha = .35f), CinemaShapes.L).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        AddonText("Comet with Real-Debrid", television, heading = true)
        AddonText(when {
            cometInstalled -> "Comet is installed. Reconnect if you changed your Real-Debrid token or account."
            television -> "Find sources through your Real-Debrid account. Scan a code with your phone and paste your API token there."
            // On a phone the token is usually copied on the same phone: a QR code for this screen can't be scanned by it.
            else -> "Find sources through your Real-Debrid account. Copy your API token from real-debrid.com/apitoken and paste it here."
        }, television, muted = true)
        if (television) {
            AddonAction(if (cometInstalled) "Reconnect with phone" else "Connect with phone", television,
                enabled = !busy, primary = !cometInstalled) { openPhone() }
            if (!typing) AddonAction("Type token on this screen", television, enabled = !busy, modifier = Modifier.focusRequester(typeFocus)) { typing = true }
        } else if (!typing) {
            AddonAction(if (cometInstalled) "Reconnect with token" else "Paste API token", television,
                enabled = !busy, primary = !cometInstalled, modifier = Modifier.focusRequester(typeFocus)) { typing = true }
            AddonAction("Set up from another device", television, enabled = !busy) { openPhone() }
        }
        if (typing) {
            fun connect() {
                if (busy || token.isBlank()) return
                busy = true; message = null
                scope.launch {
                    val reply = try { flow.connectToken(token) } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { HandoffReply(false, "Something went wrong. Try again.") }
                    busy = false; message = reply
                    if (reply.done) { token = ""; typing = false }
                }
            }
            // The keyboard's action key connects too (issue #64); it used to do nothing.
            AddonManifestInput(token, { token = it; message = null }, television, enabled = !busy,
                label = "Real-Debrid API token", tag = "comet-token-input", placeholder = "Paste or type your token", focusRequester = tokenFocus,
                onSubmit = ::connect)
            AddonAction(if (busy) "Connecting…" else "Connect", television, enabled = !busy && token.isNotBlank(), primary = true) { connect() }
            AddonAction("Cancel", television, enabled = !busy) { token = ""; typing = false; message = null }
        }
        message?.let { InlineBanner(safeAddonText(it.message), tone = it.feedbackTone()) }
    }

    phone?.let { link ->
        PhoneHandoffDialog(link, status, result, television,
            title = if (television) "Connect Real-Debrid from your phone" else "Connect Real-Debrid from another device",
            instructions = if (television) "Scan with a phone on the same Wi-Fi. Then open real-debrid.com/apitoken, copy your token and paste it on that page."
                else "Scan with another phone, or type the address below on a computer, on the same Wi-Fi. Then open real-debrid.com/apitoken, copy your token and paste it on that page.",
            noNetwork = if (television) "This TV isn't on a home network Kleer can share. Use Type token on this screen instead."
                else "This phone isn't on a Wi-Fi network Kleer can share. Use Paste API token instead.",
            onDismiss = ::closePhone)
    }
}

/** A finished setup reads as a success, anything else as an error, so the two never look alike. */
internal fun HandoffReply.feedbackTone() = if (done) FeedbackTone.Success else FeedbackTone.Error

/** The QR code for a [PhoneHandoffServer] page, its address, and what the TV heard from the phone. */
@Composable
internal fun PhoneHandoffDialog(link: PhoneLink, status: String?, result: HandoffReply?, television: Boolean,
    title: String, instructions: String, noNetwork: String, onDismiss: () -> Unit) {
    val closeFocus = remember { FocusRequester() }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Column(Modifier.fillMaxWidth().clip(CinemaShapes.Xl).background(CinemaColors.Surface3)
            .border(1.dp, CinemaColors.Outline, CinemaShapes.Xl).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                AddonText(title, television, heading = true)
                when (link) {
                    is PhoneLink.Ready -> {
                        AddonText(instructions, television, muted = true)
                        QrCode(link.qr, "Setup QR code", Modifier.widthIn(max = 260.dp).fillMaxWidth())
                        // Shown in full so it can be typed if the camera can't read the code. It works once, only on this network.
                        CinemaText(link.url, style = CinemaStyle.BodyM)
                        if (result != null) InlineBanner(safeAddonText(result.message), tone = result.feedbackTone())
                        else AddonText(status ?: if (television) "Waiting for your phone…" else "Waiting for the other device…", television,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    }
                    PhoneLink.NoNetwork -> AddonText(noNetwork, television)
                }
            }
            AddonAction("Close", television, primary = true, modifier = Modifier.fillMaxWidth().focusRequester(closeFocus), action = onDismiss)
        }
        LaunchedEffect(Unit) { closeFocus.requestFocus() }
    }
}
