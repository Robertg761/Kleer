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
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import app.kleer.core.CoreCommand
import app.kleer.core.CoreFacade
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val background = Color(0xFF0C1015)
private val mint = Color(0xFF77E2BB)

@Composable
fun KleerAddonTheme(television: Boolean, content: @Composable () -> Unit) {
    if (television) androidx.tv.material3.MaterialTheme(
        colorScheme = androidx.tv.material3.darkColorScheme(primary = mint, background = background), content = content)
    else MaterialTheme(colorScheme = darkColorScheme(primary = mint, background = background), content = content)
}

@Composable
fun AddonAction(label: String, television: Boolean, enabled: Boolean = true, action: () -> Unit) {
    if (television) androidx.tv.material3.Button(onClick = action, enabled = enabled) {
        androidx.tv.material3.Text(safeAddonText(label))
    } else Button(onClick = action, enabled = enabled) { Text(safeAddonText(label)) }
}

@Composable
private fun AddonText(text: String, television: Boolean, heading: Boolean = false) {
    // Addon-provided text may contain URLs. Only input and an explicitly requested QR expose credentials.
    val safe = safeAddonText(text)
    if (television) androidx.tv.material3.Text(safe, color = Color.White,
        style = if (heading) androidx.tv.material3.MaterialTheme.typography.headlineSmall else androidx.tv.material3.MaterialTheme.typography.bodyLarge)
    else Text(safe, color = Color.White, style = if (heading) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.bodyLarge)
}

/** URL state is deliberately transient: it must never enter saved state, a database, or a log. */
@Composable
fun AddonScreen(core: CoreFacade, controller: AddonController, television: Boolean,
    incomingLink: String? = null, onLinkConsumed: () -> Unit = {}, onBack: () -> Unit = {}) {
    val snapshot by core.state.collectAsState()
    val installer by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var input by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var qr by remember { mutableStateOf<Bitmap?>(null) }
    var qrLoading by remember { mutableStateOf(false) }
    var previewJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val privateMaterialVisible = input.isNotBlank() || qr != null
    DisposableEffect(privateMaterialVisible) {
        val window = context.activity()?.window
        val alreadySecure = window?.attributes?.flags?.and(WindowManager.LayoutParams.FLAG_SECURE) != 0
        if (privateMaterialVisible) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if (privateMaterialVisible && !alreadySecure) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
    fun preview(value: String) {
        previewJob?.cancel()
        controller.cancelPreview()
        input = ""
        val request = try { InstallLinkParser().parse(value) } catch (_: IllegalArgumentException) {
            message = "Enter an HTTP(S) or stremio addon manifest link."; return
        }
        message = null
        previewJob = scope.launch { controller.preview(request) }
    }
    LaunchedEffect(incomingLink) {
        if (incomingLink != null) { preview(incomingLink); onLinkConsumed() }
    }
    DisposableEffect(controller) { onDispose { previewJob?.cancel(); controller.cancelPreview() } }
    BackHandler {
        when {
            qr != null -> qr = null
            installer.preview != null || installer.loading -> { previewJob?.cancel(); controller.cancelPreview() }
            else -> onBack()
        }
    }
    fun configure(urlProvider: suspend () -> String?, showQr: Boolean) {
        scope.launch {
            val url = urlProvider()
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
    LazyColumn(Modifier.fillMaxSize().background(background).padding(if (television) 40.dp else 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp), contentPadding = PaddingValues(bottom = 40.dp)) {
        item {
            AddonText("Addons", television, heading = true)
            Spacer(Modifier.height(8.dp))
            AddonText("Install a catalog to discover titles, and stream addons such as Comet to find sources.", television)
            Spacer(Modifier.height(12.dp))
            AddonManifestInput(input, { input = it }, television)
            Spacer(Modifier.height(8.dp))
            AddonAction("Preview addon", television, !installer.loading && input.isNotBlank()) { preview(input) }
        }
        if (installer.loading) item {
            AddonText("Working…", television)
            AddonAction("Cancel", television) { previewJob?.cancel(); controller.cancelPreview() }
        }
        (message ?: installer.message)?.let { item { AddonText(it, television) } }
        if (qrLoading) item { AddonText("Creating configuration QR…", television) }
        installer.preview?.let { reviewed ->
            item {
                Column(Modifier.fillMaxWidth().background(Color(0xFF19232D)).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    AddonText(reviewed.name, television, heading = true)
                    if (reviewed.description.isNotBlank()) AddonText(reviewed.description, television)
                    AddonText("Resources: ${reviewed.resources.joinToString().ifBlank { "None declared" }}", television)
                    AddonText("Types: ${reviewed.types.joinToString().ifBlank { "None declared" }}", television)
                    if (reviewed.resources.none { it == "catalog" }) AddonText("This addon supplies no browse catalog. Keep a catalog addon installed to discover titles.", television)
                    if (reviewed.requiresConfiguration) AddonText("This addon requires configuration. Install your configured manifest link before browsing.", television)
                    AddonAction("Install ${reviewed.name.take(60)}", television, !reviewed.requiresConfiguration) { scope.launch { controller.install(reviewed) } }
                    if (reviewed.supportsConfiguration) {
                        AddonAction("Configure in browser", television) { configure(reviewed.configure, false) }
                        AddonAction("Show configuration QR", television) { configure(reviewed.configure, true) }
                    }
                    AddonAction("Cancel preview", television) { controller.cancelPreview() }
                }
            }
        }
        if (snapshot.addons.isEmpty()) item { AddonText("No addons installed. Add a catalog manifest link above to begin.", television) }
        itemsIndexed(snapshot.addons, key = { _, addon -> addon.key }) { index, addon ->
            Column(Modifier.fillMaxWidth().background(Color(0xFF141D26)).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                AddonText("${index + 1}. ${addon.name}", television, heading = true)
                AddonText("${if (addon.enabled) "Enabled" else "Disabled"} · ${addon.catalogs.size} catalogs · ${addon.types.joinToString()}", television)
                // Distinct configured installations remain distinct rows, including matching manifest IDs.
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
        snapshot.errors.lastOrNull { it.operation == app.kleer.core.CoreOperation.ADDONS || it.operation == app.kleer.core.CoreOperation.INSTALL }?.let {
            item { AddonText(it.message, television) }
        }
        item { AddonAction("Back", television, action = onBack) }
    }
    qr?.let { bitmap ->
        Dialog(onDismissRequest = { qr = null }) {
            Column(Modifier.background(background).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                AddonText("Scan to configure this addon", television, heading = true)
                AddonText("This QR contains your private addon configuration link. Close it when finished.", television)
                Image(bitmap.asImageBitmap(), contentDescription = "Private addon configuration QR", modifier = Modifier.size(300.dp))
                AddonAction("Close QR", television) { qr = null }
            }
        }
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
internal fun AddonManifestInput(value: String, onValueChange: (String) -> Unit, television: Boolean) {
    val label = "Paste or type an addon manifest link"
    if (television) {
        var focused by remember { mutableStateOf(false) }
        val requester = remember { FocusRequester() }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            androidx.tv.material3.Text(label, color = Color.LightGray)
            BasicTextField(value, onValueChange, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
                .testTag("addon-manifest-input").semantics { contentDescription = label }.focusRequester(requester).onFocusChanged { focused = it.isFocused }
                .border(if (focused) 3.dp else 1.dp, if (focused) mint else Color.Gray, RoundedCornerShape(12.dp)).padding(16.dp),
                singleLine = true, visualTransformation = PasswordVisualTransformation(),
                textStyle = TextStyle(color = Color.White, fontSize = 18.sp), cursorBrush = SolidColor(mint))
        }
        LaunchedEffect(Unit) { requester.requestFocus() }
    } else {
        OutlinedTextField(value, onValueChange, modifier = Modifier.fillMaxWidth().testTag("addon-manifest-input"),
            label = { Text(label) }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
            colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                focusedBorderColor = mint, unfocusedBorderColor = Color.Gray, focusedLabelColor = mint, unfocusedLabelColor = Color.LightGray))
    }
}
