package app.kleer.addons

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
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
import app.kleer.ui.ButtonVariant
import app.kleer.ui.CinemaButton
import app.kleer.ui.CinemaColors
import app.kleer.ui.CinemaShapes
import app.kleer.ui.CinemaStyle
import app.kleer.ui.CinemaText
import app.kleer.ui.FeedbackTone
import app.kleer.ui.InlineBanner
import app.kleer.ui.KleerIcons
import app.kleer.ui.QrCode
import app.kleer.ui.rememberFocusOnAppear
import java.net.InetAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun cometSetupFlow(core: CoreFacade) = CometSetupFlow(
    verifier = RealDebridVerifier.Network,
    installed = { core.state.value.addons },
    install = { url ->
        val reviewed = core.previewAddon(url)
        reviewed != null && !reviewed.requiresConfiguration && "stream" in reviewed.resources &&
            core.dispatchWithResult(CoreCommand.InstallPreview(reviewed)) == CoreCommandResult.Success
    },
    remove = { key -> core.dispatchWithResult(CoreCommand.RemoveAddon(key)) },
    enable = { key -> core.dispatchWithResult(CoreCommand.SetAddonEnabled(key, true)) == CoreCommandResult.Success },
)

internal sealed interface PhoneLink {
    data class Ready(val qr: Bitmap) : PhoneLink { override fun toString() = "Ready([private])" }
    data object Opening : PhoneLink
    data object NoNetwork : PhoneLink
}

/** The viewer explicitly chooses Comet before a token can be sent. Tokens never enter saved state. */
@Composable
internal fun CometSetupCard(flow: CometSetupFlow, television: Boolean, remote: Boolean, cometInstalled: Boolean,
    onBack: () -> Unit, onConnected: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val tokenFocus = remember { FocusRequester() }
    var token by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    SecureAddonInput(true)
    fun connect() {
        if (busy || token.isBlank()) return
        busy = true
        error = null
        scope.launch {
            val reply = try { flow.connectToken(token) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { HandoffReply(false, "Kleer couldn’t connect. Try again.") }
            busy = false
            if (reply.done) {
                token = ""
                onConnected()
            } else error = reply.message
        }
    }
    SetupPanel("Connect Real-Debrid", if (remote)
        "Open real-debrid.com/apitoken on your phone, sign in and enter the API token here."
    else "Get your API token from Real-Debrid, then return here and paste it. You only need to do this once.") {
        if (!remote) CinemaButton("Get my token", {
            try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(CometSetup.TOKEN_PAGE))) }
            catch (_: ActivityNotFoundException) { error = "Open real-debrid.com/apitoken in your browser to copy your API token." }
        }, rememberFocusOnAppear(television), enabled = !busy, icon = KleerIcons.Link)
        AddonManifestInput(token, { token = it; error = null }, remote, enabled = !busy,
            label = "Real-Debrid API token", tag = "comet-token-input", placeholder = "Paste or type your token",
            focusRequester = tokenFocus, onSubmit = ::connect, privateToken = true, sent = busy)
        if (remote) LaunchedEffect(Unit) { withFrameNanos { }; runCatching { tokenFocus.requestFocus() } }
        CinemaText("Kleer checks your token with Real-Debrid and shares it with Comet to find sources." +
            if (cometInstalled) " This replaces your current Comet setup." else "", style = CinemaStyle.BodyS, muted = true)
        error?.let { InlineBanner(safeAddonText(it), tone = FeedbackTone.Error) }
        CinemaButton(if (busy) "Connecting…" else "Connect", ::connect, Modifier.fillMaxWidth(),
            enabled = !busy && token.isNotBlank(), variant = ButtonVariant.Primary)
        CinemaButton("Back", onBack, variant = ButtonVariant.Ghost)
    }
}

/** A single, short-lived phone page for both paths. Nothing listens until the viewer requests a code. */
@Composable
internal fun PlaybackPhoneDialog(flow: CometSetupFlow, television: Boolean, remote: Boolean,
    onClose: () -> Unit, onConnected: () -> Unit, onLink: (String) -> Unit) {
    var phone by remember { mutableStateOf<PhoneLink>(PhoneLink.Opening) }
    var status by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<HandoffReply?>(null) }
    var pendingLink by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(flow) {
        val owner = this
        var server: PhoneHandoffServer? = null
        try {
            phone = withContext(Dispatchers.IO) {
                val host = PhoneHandoffServer.localAddress() ?: return@withContext PhoneLink.NoNetwork
                val handoff = PhoneHandoffServer(owner, bindAddress = InetAddress.getByName(host), onSubmit = { submission ->
                    withContext(Dispatchers.Main.immediate) {
                        result = null
                        status = if (submission.token.isNotBlank()) "Connecting to Real-Debrid…" else "Checking the setup link…"
                        val reply = try { flow.submit(submission) { pendingLink = it } }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { HandoffReply(false, "Kleer couldn’t connect. Try again.") }
                        status = null
                        result = reply
                        reply
                    }
                })
                server = handoff
                val url = handoff.url(host, handoff.start())
                PhoneLink.Ready(configurationQr(url))
            }
            awaitCancellation()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { phone = PhoneLink.NoNetwork }
        finally { server?.stop() }
    }
    fun close() {
        val reply = result
        val link = pendingLink
        when {
            reply?.done != true -> onClose()
            link != null -> onLink(link)
            else -> onConnected()
        }
    }
    LaunchedEffect(result) {
        if (result?.done == true) { delay(1_500); close() }
    }
    PhoneHandoffDialog(phone, status, result, television,
        title = if (remote) "Set up with your phone" else "Set up from another device",
        instructions = "Scan on the same trusted Wi-Fi. Choose Real-Debrid or paste an addon link in the browser. No app needed.",
        noNetwork = if (remote) "Join your phone and TV to the same home network, or choose Set up on this TV."
            else "Join the same home network on both devices, or enter a token or link directly in Kleer.",
        onDismiss = ::close)
}

/** A finished setup reads as a success, anything else as an error, so the two never look alike. */
internal fun HandoffReply.feedbackTone() = if (done) FeedbackTone.Success else FeedbackTone.Error

/** The QR code for a [PhoneHandoffServer] page and what Kleer heard from the phone. */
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
                if (result?.done == true) InlineBanner(safeAddonText(result.message), tone = result.feedbackTone())
                else when (link) {
                    PhoneLink.Opening -> AddonText("Preparing code…", television)
                    is PhoneLink.Ready -> {
                        // Keep the whole code and the retry message in view together on a short TV screen.
                        val details: @Composable () -> Unit = {
                            AddonText(instructions, television, muted = true, style = CinemaStyle.BodyM)
                            if (result != null) InlineBanner(safeAddonText(result.message), tone = result.feedbackTone())
                            else AddonText(status ?: if (television) "Waiting for your phone…" else "Waiting for the other device…", television,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        }
                        BoxWithConstraints(Modifier.fillMaxWidth()) {
                            if (maxWidth >= 460.dp) {
                                val plate = (maxWidth * .4f).coerceAtMost(260.dp)
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                                    QrCode(link.qr, "Setup QR code", Modifier.width(plate))
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) { details() }
                                }
                            } else Column(verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                QrCode(link.qr, "Setup QR code", Modifier.widthIn(max = if (television) 184.dp else 240.dp).fillMaxWidth())
                                details()
                            }
                        }
                    }
                    PhoneLink.NoNetwork -> AddonText(noNetwork, television)
                }
            }
            AddonAction("Close", television, primary = true, modifier = Modifier.fillMaxWidth().focusRequester(closeFocus), action = onDismiss)
        }
        LaunchedEffect(Unit) { closeFocus.requestFocus() }
    }
}
