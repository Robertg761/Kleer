package app.kleer.addons

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import app.kleer.core.CoreCommand
import app.kleer.core.CoreFacade
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val background = Color(0xFF090D12)
private val surface = Color(0xFF17212C)
private val mint = Color(0xFF77E2BB)

@Composable
fun KleerAddonTheme(television: Boolean, content: @Composable () -> Unit) {
    if (television) androidx.tv.material3.MaterialTheme(
        colorScheme = androidx.tv.material3.darkColorScheme(primary = mint, background = background), content = content)
    else MaterialTheme(colorScheme = darkColorScheme(primary = mint, background = background), content = content)
}

@Composable
fun AddonAction(label: String, television: Boolean, enabled: Boolean = true, primary: Boolean = false,
    modifier: Modifier = Modifier, action: () -> Unit) {
    val treatment = modifier.heightIn(min = 48.dp)
    if (television) androidx.tv.material3.Button(onClick = action, modifier = treatment, enabled = enabled,
        colors = androidx.tv.material3.ButtonDefaults.colors(
            containerColor = if (primary) mint else surface, contentColor = if (primary) background else Color.White,
            focusedContainerColor = mint, focusedContentColor = background)) {
            androidx.tv.material3.Text(safeAddonText(label))
        }
    else if (primary) Button(onClick = action, modifier = treatment, enabled = enabled) { Text(safeAddonText(label)) }
    else OutlinedButton(onClick = action, modifier = treatment, enabled = enabled) { Text(safeAddonText(label)) }
}

@Composable
internal fun AddonText(text: String, television: Boolean, heading: Boolean = false,
    modifier: Modifier = Modifier, muted: Boolean = false) {
    // Addon-provided text may contain URLs. Only input and an explicitly requested QR expose credentials.
    val safe = safeAddonText(text)
    val treatment = modifier.then(if (heading) Modifier.semantics { heading() } else Modifier)
    val color = if (muted) Color(0xFFADBCCB) else Color(0xFFF1F6FA)
    if (television) androidx.tv.material3.Text(safe, modifier = treatment, color = color,
        style = if (heading) androidx.tv.material3.MaterialTheme.typography.headlineSmall else androidx.tv.material3.MaterialTheme.typography.bodyLarge)
    else Text(safe, modifier = treatment, color = color, style = if (heading) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.bodyLarge)
}

/** URL state is deliberately transient: it must never enter saved state, a database, or a log. */
@Composable
@OptIn(ExperimentalLayoutApi::class)
fun AddonScreen(core: CoreFacade, controller: AddonController, television: Boolean,
    incomingLink: String? = null, onLinkConsumed: () -> Unit = {}, onBack: () -> Unit = {}) {
    val snapshot by core.state.collectAsState()
    val installer by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val input = installer.input
    var message by remember { mutableStateOf<String?>(null) }
    var qr by remember { mutableStateOf<Bitmap?>(null) }
    var qrLoading by remember { mutableStateOf(false) }
    var cometTokenVisible by remember { mutableStateOf(false) }
    val privateMaterialVisible = input.isNotBlank() || qr != null || cometTokenVisible
    DisposableEffect(privateMaterialVisible) {
        val window = context.activity()?.window
        val alreadySecure = window?.attributes?.flags?.and(WindowManager.LayoutParams.FLAG_SECURE) != 0
        if (privateMaterialVisible) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if (privateMaterialVisible && !alreadySecure) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
    fun preview(value: String) {
        message = null
        controller.updateInput(value)
        controller.submitPreview()
    }
    LaunchedEffect(incomingLink) {
        if (incomingLink != null) { preview(incomingLink); onLinkConsumed() }
    }
    fun leave() { controller.dismiss(); onBack() }
    BackHandler {
        when {
            qr != null -> qr = null
            installer.preview != null || installer.loading -> controller.cancelPreview()
            else -> leave()
        }
    }
    fun configure(urlProvider: suspend () -> String?, showQr: Boolean) {
        scope.launch {
            message = null
            val url = try { urlProvider() }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { message = "The configuration page is unavailable. Try again."; return@launch }
            if (url == null) { message = "This addon has no configuration page."; return@launch }
            if (showQr) {
                qrLoading = true
                qr = withContext(Dispatchers.Default) { runCatching { configurationQr(url) }.getOrNull() }
                qrLoading = false
                if (qr == null) message = "The configuration QR could not be created. Try opening a browser."
            } else {
                try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                catch (_: ActivityNotFoundException) { message = "No browser is available. Use Show configuration QR to configure on another device." }
                catch (_: Exception) { message = "The configuration page could not be opened." }
            }
        }
    }
    LazyColumn(Modifier.fillMaxSize().background(background),
        verticalArrangement = Arrangement.spacedBy(20.dp), contentPadding = PaddingValues(if (television) 40.dp else 20.dp)) {
        item { AddonAction("Back", television, action = ::leave) }
        item {
            AddonText("Addons", television, heading = true)
            Spacer(Modifier.height(8.dp))
            AddonText("Your catalogs. Your sources.", television, muted = true)
        }
        item {
            CometSetupCard(core, television, cometInstalled = snapshot.addons.any(CometSetup::isComet),
                onPrivateInput = { cometTokenVisible = it })
        }
        item {
            Column(Modifier.fillMaxWidth().background(surface, RoundedCornerShape(20.dp)).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                AddonText("Add a provider", television, heading = true)
                AddonText("Use a catalog to discover titles and a stream addon such as Comet to find sources.", television, muted = true)
                AddonManifestInput(input, controller::updateInput, television, enabled = !installer.loading)
                AddonAction("Preview addon", television, !installer.loading && input.isNotBlank(), primary = true) { preview(input) }
            }
        }
        if (installer.loading) item {
            AddonText("Working…", television, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            AddonAction("Cancel", television) { controller.cancelPreview() }
        }
        (message ?: installer.message)?.let { item { AddonText(it, television, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) } }
        if (qrLoading) item { AddonText("Creating configuration QR…", television, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        installer.preview?.let { reviewed ->
            item {
                Column(Modifier.fillMaxWidth().background(surface, RoundedCornerShape(20.dp)).border(1.dp, mint.copy(alpha = .35f), RoundedCornerShape(20.dp)).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    AddonText("READY TO REVIEW", television, muted = true)
                    AddonText(reviewed.name, television, heading = true)
                    if (reviewed.description.isNotBlank()) AddonText(reviewed.description, television)
                    AddonText("Resources: ${reviewed.resources.joinToString().ifBlank { "None declared" }}", television)
                    AddonText("Types: ${reviewed.types.joinToString().ifBlank { "None declared" }}", television)
                    if (reviewed.resources.none { it == "catalog" }) AddonText("This addon supplies no browse catalog. Keep a catalog addon installed to discover titles.", television)
                    if (reviewed.requiresConfiguration) AddonText("This addon requires configuration. Install your configured manifest link before browsing.", television)
                    AddonAction("Install ${reviewed.name.take(60)}", television, !reviewed.requiresConfiguration, primary = true) { controller.submitInstall(reviewed) }
                    if (reviewed.supportsConfiguration) {
                        AddonAction("Configure in browser", television) { configure(reviewed.configure, false) }
                        AddonAction("Show configuration QR", television) { configure(reviewed.configure, true) }
                    }
                    AddonAction("Cancel preview", television) { controller.cancelPreview() }
                }
            }
        }
        if (snapshot.addons.isNotEmpty()) item { AddonText("Installed · ${snapshot.addons.size}", television, heading = true) }
        if (snapshot.addons.isEmpty()) item { AddonText("No addons installed. Add a catalog manifest link above to begin.", television) }
        itemsIndexed(snapshot.addons, key = { _, addon -> addon.key }) { index, addon ->
            Column(Modifier.fillMaxWidth().background(surface, RoundedCornerShape(20.dp)).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                AddonText("${index + 1}. ${addon.name}", television, heading = true)
                AddonText("${if (addon.enabled) "Enabled" else "Disabled"} · ${addon.catalogs.size} catalogs · ${addon.types.joinToString()}", television, muted = true)
                // Distinct configured installations remain distinct rows, including matching manifest IDs.
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AddonAction(if (addon.enabled) "Disable" else "Enable", television) { scope.launch { core.dispatch(CoreCommand.SetAddonEnabled(addon.key, !addon.enabled)) } }
                if (addon.supportsConfiguration) {
                    AddonAction("Configure in browser", television) { configure({ core.configurationUrl(addon.key) }, false) }
                    AddonAction("Show configuration QR", television) { configure({ core.configurationUrl(addon.key) }, true) }
                }
                AddonAction("Move up", television, index > 0) {
                    val order = snapshot.addons.map { it.key }.toMutableList()
                    java.util.Collections.swap(order, index, index - 1)
                    scope.launch { core.dispatch(CoreCommand.ReorderAddons(order)) }
                }
                AddonAction("Move down", television, index < snapshot.addons.lastIndex) {
                    val order = snapshot.addons.map { it.key }.toMutableList()
                    java.util.Collections.swap(order, index, index + 1)
                    scope.launch { core.dispatch(CoreCommand.ReorderAddons(order)) }
                }
                AddonAction("Remove", television) { scope.launch { core.dispatch(CoreCommand.RemoveAddon(addon.key)) } }
                }
            }
        }
        snapshot.errors.lastOrNull { it.operation == app.kleer.core.CoreOperation.ADDONS || it.operation == app.kleer.core.CoreOperation.INSTALL }?.let {
            item { AddonText(it.message, television, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        }
    }
    qr?.let { bitmap ->
        ConfigurationQrDialog(bitmap, television) { qr = null }
    }
}

@Composable
internal fun ConfigurationQrDialog(bitmap: Bitmap, television: Boolean, onDismiss: () -> Unit) {
    val closeFocus = remember { FocusRequester() }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Column(Modifier.fillMaxWidth().background(surface, RoundedCornerShape(24.dp)).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            // The unweighted close action is measured first and always retains its height.
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                AddonText("Scan to configure this addon", television, heading = true)
                AddonText("This QR contains your private addon configuration link. Close it when finished.", television, muted = true)
                Image(bitmap.asImageBitmap(), contentDescription = "Private addon configuration QR",
                    modifier = Modifier.widthIn(max = 300.dp).fillMaxWidth().aspectRatio(1f))
            }
            AddonAction("Close QR", television, primary = true, modifier = Modifier.fillMaxWidth().focusRequester(closeFocus), action = onDismiss)
        }
        LaunchedEffect(Unit) { closeFocus.requestFocus() }
    }
}

internal fun configurationQr(url: String): Bitmap {
    val matrix = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 600, 600)
    return Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.ARGB_8888).apply {
        val pixels = IntArray(matrix.width * matrix.height) { index -> if (matrix[index % matrix.width, index / matrix.width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
        setPixels(pixels, 0, matrix.width, 0, 0, matrix.width, matrix.height)
    }
}

internal fun safeAddonText(text: String): String = text.replace(Regex("(?i)(?:https?|stremio)://\\S+"), "[private link]").take(1200)

private tailrec fun Context.activity(): Activity? = when (this) { is Activity -> this; is ContextWrapper -> baseContext.activity(); else -> null }

/** The TV subtree has no phone Material controls; the raw value remains transient and masked. */
@Composable
internal fun AddonManifestInput(value: String, onValueChange: (String) -> Unit, television: Boolean, enabled: Boolean = true,
    label: String = "Paste or type an addon manifest link", tag: String = "addon-manifest-input", autoFocus: Boolean = true) {
    if (television) {
        var focused by remember { mutableStateOf(false) }
        val requester = remember { FocusRequester() }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            androidx.tv.material3.Text(label, color = Color.LightGray)
            BasicTextField(value, onValueChange, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
                .testTag(tag).semantics { contentDescription = label }.focusRequester(requester).onFocusChanged { focused = it.isFocused }
                .border(if (focused) 3.dp else 1.dp, if (focused) mint else Color.Gray, RoundedCornerShape(12.dp)).padding(16.dp),
                singleLine = true, enabled = enabled, visualTransformation = PasswordVisualTransformation(),
                textStyle = TextStyle(color = Color.White, fontSize = 18.sp), cursorBrush = SolidColor(mint))
        }
        if (autoFocus) LaunchedEffect(Unit) { requester.requestFocus() }
    } else {
        OutlinedTextField(value, onValueChange, modifier = Modifier.fillMaxWidth().testTag(tag),
            label = { Text(label) }, enabled = enabled, singleLine = true, visualTransformation = PasswordVisualTransformation(),
            colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                focusedBorderColor = mint, unfocusedBorderColor = Color.Gray, focusedLabelColor = mint, unfocusedLabelColor = Color.LightGray))
    }
}
