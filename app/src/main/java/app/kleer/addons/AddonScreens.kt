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
import androidx.compose.ui.layout.onGloballyPositioned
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
import app.kleer.core.CoreCommandResult
import app.kleer.core.CoreFacade
import app.kleer.core.CoreSnapshot
import app.kleer.core.AddonInfo
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
private fun AddonText(text: String, television: Boolean, heading: Boolean = false,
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
    AddonContent(snapshot, controller, television, core::dispatchWithResult,
        configurationUrl = { core.configurationUrl(it) }, incomingLink = incomingLink,
        onLinkConsumed = onLinkConsumed, onBack = onBack)
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun AddonContent(snapshot: CoreSnapshot, controller: AddonController, television: Boolean,
    dispatch: suspend (CoreCommand) -> CoreCommandResult, configurationUrl: suspend (String) -> String?,
    incomingLink: String? = null, onLinkConsumed: () -> Unit = {}, onBack: () -> Unit = {}) {
    val installer by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val input = installer.input
    val backFocus = remember { FocusRequester() }
    var initialBackFocusPending by remember(television) { mutableStateOf(television) }
    var message by remember { mutableStateOf<String?>(null) }
    var qr by remember { mutableStateOf<Bitmap?>(null) }
    var configurationLoading by remember { mutableStateOf(false) }
    var configurationJob by remember { mutableStateOf<Job?>(null) }
    var configurationGeneration by remember { mutableLongStateOf(0L) }
    var removal by remember { mutableStateOf<AddonInfo?>(null) }
    var editing by remember { mutableStateOf<AddonInfo?>(null) }
    var managementBusy by remember { mutableStateOf(false) }
    var managementMessage by remember { mutableStateOf<String?>(null) }
    val privateMaterialVisible = input.isNotBlank() || qr != null || configurationLoading
    DisposableEffect(privateMaterialVisible) {
        val window = context.activity()?.window
        val alreadySecure = window?.attributes?.flags?.and(WindowManager.LayoutParams.FLAG_SECURE) != 0
        if (privateMaterialVisible) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if (privateMaterialVisible && !alreadySecure) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
    fun cancelConfiguration() {
        configurationGeneration++
        configurationJob?.cancel()
        configurationJob = null
        configurationLoading = false
        qr = null
    }
    fun preview(value: String) {
        cancelConfiguration()
        message = null
        controller.updateInput(value)
        controller.submitPreview()
    }
    LaunchedEffect(incomingLink) {
        if (incomingLink != null) { preview(incomingLink); onLinkConsumed() }
    }
    fun back() {
        when {
            qr != null || configurationLoading -> cancelConfiguration()
            removal != null || editing != null -> if (!managementBusy) {
                removal = null; editing = null; managementMessage = null
            }
            installer.preview != null || installer.loading -> controller.cancelPreview()
            else -> { cancelConfiguration(); controller.dismiss(); onBack() }
        }
    }
    BackHandler(onBack = ::back)
    LaunchedEffect(snapshot.addons) {
        if (removal?.key?.let { key -> snapshot.addons.none { it.key == key } } == true) removal = null
        if (editing?.key?.let { key -> snapshot.addons.none { it.key == key } } == true) editing = null
    }
    fun configure(urlProvider: suspend () -> String?, showQr: Boolean) {
        cancelConfiguration()
        val mine = configurationGeneration
        message = null
        configurationLoading = true
        configurationJob = scope.launch {
            try {
                val url = urlProvider()
                if (mine != configurationGeneration) return@launch
                if (url == null) { message = "This addon has no configuration page."; return@launch }
                if (showQr) {
                    val bitmap = withContext(Dispatchers.Default) { runCatching { configurationQr(url) }.getOrNull() }
                    if (mine != configurationGeneration) return@launch
                    qr = bitmap
                    if (qr == null) message = "The configuration QR could not be created. Try opening a browser."
                } else {
                    try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    catch (_: ActivityNotFoundException) { message = "No browser is available. Use the configuration QR to configure on another device." }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (mine == configurationGeneration) message = "The configuration page is unavailable. Try again."
            } finally {
                if (mine == configurationGeneration) { configurationLoading = false; configurationJob = null }
            }
        }
    }
    LazyColumn(Modifier.fillMaxSize().background(background),
        verticalArrangement = Arrangement.spacedBy(20.dp), contentPadding = PaddingValues(if (television) 40.dp else 20.dp)) {
        item {
            AddonAction("Back", television, modifier = if (television) Modifier.focusRequester(backFocus)
                .onGloballyPositioned {
                    if (initialBackFocusPending) {
                        backFocus.requestFocus()
                        initialBackFocusPending = false
                    }
                } else Modifier, action = ::back)
        }
        item {
            AddonText("Addons", television, heading = true)
            Spacer(Modifier.height(8.dp))
            AddonText("Your catalogs. Your sources.", television, muted = true)
        }
        item {
            Column(Modifier.fillMaxWidth().background(surface, RoundedCornerShape(20.dp)).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                AddonText("Add a provider", television, heading = true)
                AddonText("Use a catalog to discover titles and a stream addon such as Comet to find sources.", television, muted = true)
                AddonText("Open your provider's setup page in a browser and complete its configuration. Copy or share the configured manifest link, then paste it here to preview and install.", television, muted = true)
                AddonText("For an installed provider, use Configure in browser or scan its configuration QR on another device. Return here with the configured manifest link. Keep private links out of local labels.", television, muted = true)
                AddonManifestInput(input, controller::updateInput, television, enabled = !installer.loading)
                AddonAction("Preview addon", television, !installer.loading && input.isNotBlank(), primary = true) { preview(input) }
            }
        }
        if (installer.loading) item {
            AddonText("Working…", television, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            AddonAction("Cancel", television) { controller.cancelPreview() }
        }
        (message ?: installer.message)?.let { item { AddonText(it, television, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) } }
        if (configurationLoading) item { AddonText("Opening addon configuration…", television, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        installer.preview?.let { reviewed ->
            val name = safeAddonText(reviewed.name).ifBlank { "addon" }.take(60)
            item {
                Column(Modifier.fillMaxWidth().background(surface, RoundedCornerShape(20.dp)).border(1.dp, mint.copy(alpha = .35f), RoundedCornerShape(20.dp)).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    AddonText("READY TO REVIEW", television, muted = true)
                    AddonText(reviewed.name, television, heading = true)
                    if (reviewed.description.isNotBlank()) AddonText(reviewed.description, television)
                    AddonText("Resources: ${reviewed.resources.joinToString().ifBlank { "None declared" }}", television)
                    AddonText("Types: ${reviewed.types.joinToString().ifBlank { "None declared" }}", television)
                    if (reviewed.resources.none { it == "catalog" }) AddonText("This addon supplies no browse catalog. Keep a catalog addon installed to discover titles.", television)
                    if (reviewed.requiresConfiguration) AddonText("This addon requires configuration. Install your configured manifest link before browsing.", television)
                    AddonAction("Install $name", television, !reviewed.requiresConfiguration, primary = true) { controller.submitInstall(reviewed) }
                    if (reviewed.supportsConfiguration) {
                        AddonAction("Configure $name in browser", television, !configurationLoading) { configure(reviewed.configure, false) }
                        AddonAction("Show configuration QR for $name", television, !configurationLoading) { configure(reviewed.configure, true) }
                    }
                    AddonAction("Cancel preview of $name", television) { cancelConfiguration(); controller.cancelPreview() }
                }
            }
        }
        if (snapshot.addons.isNotEmpty()) item { AddonText("Installed · ${snapshot.addons.size}", television, heading = true) }
        if (snapshot.addons.isEmpty()) item { AddonText("No addons installed. Add a catalog manifest link above to begin.", television) }
        itemsIndexed(snapshot.addons, key = { _, addon -> addon.key }) { index, addon ->
            val name = safeAddonText(addon.displayName).ifBlank { "addon" }.take(60)
            Column(Modifier.fillMaxWidth().background(surface, RoundedCornerShape(20.dp)).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                AddonText("${index + 1}. ${addon.displayName}", television, heading = true)
                if (addon.localLabel != null) AddonText("Provider: ${addon.name}", television, muted = true)
                AddonText("${if (addon.enabled) "Enabled" else "Disabled"} · ${addon.catalogs.size} catalogs · ${addon.types.joinToString()}", television, muted = true)
                // Distinct configured installations remain distinct rows, including matching manifest IDs.
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AddonAction("${if (addon.enabled) "Disable" else "Enable"} $name", television) { scope.launch { dispatch(CoreCommand.SetAddonEnabled(addon.key, !addon.enabled)) } }
                AddonAction("Edit label for $name", television) { cancelConfiguration(); editing = addon; managementMessage = null }
                if (addon.supportsConfiguration) {
                    AddonAction("Configure $name in browser", television, !configurationLoading) { configure({ configurationUrl(addon.key) }, false) }
                    AddonAction("Show configuration QR for $name", television, !configurationLoading) { configure({ configurationUrl(addon.key) }, true) }
                }
                AddonAction("Move $name up", television, index > 0) {
                    val order = snapshot.addons.map { it.key }.toMutableList()
                    java.util.Collections.swap(order, index, index - 1)
                    scope.launch { dispatch(CoreCommand.ReorderAddons(order)) }
                }
                AddonAction("Move $name down", television, index < snapshot.addons.lastIndex) {
                    val order = snapshot.addons.map { it.key }.toMutableList()
                    java.util.Collections.swap(order, index, index + 1)
                    scope.launch { dispatch(CoreCommand.ReorderAddons(order)) }
                }
                AddonAction("Remove $name", television) { cancelConfiguration(); removal = addon; managementMessage = null }
                }
            }
        }
        snapshot.errors.lastOrNull { it.operation == app.kleer.core.CoreOperation.ADDONS || it.operation == app.kleer.core.CoreOperation.INSTALL }?.let {
            item { AddonText(it.message, television, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        }
    }
    qr?.let { bitmap ->
        ConfigurationQrDialog(bitmap, television, ::back)
    }
    removal?.let { addon ->
        val name = safeAddonText(addon.displayName).ifBlank { "addon" }.take(60)
        val keepFocus = remember(addon.key) { FocusRequester() }
        var initialKeepFocusPending by remember(addon.key) { mutableStateOf(true) }
        AddonManagementDialog("Remove $name?", television, ::back) {
            AddonText("Its catalogs and sources will no longer be available. You can install it again using your configured manifest link.", television)
            managementMessage?.let { AddonText(it, television, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            AddonAction("Keep $name", television, !managementBusy, primary = true,
                modifier = Modifier.focusRequester(keepFocus).onGloballyPositioned {
                    // Dialog content attaches after effects in the parent composition.
                    if (initialKeepFocusPending) {
                        keepFocus.requestFocus()
                        initialKeepFocusPending = false
                    }
                }, action = ::back)
            AddonAction("Confirm removal of $name", television, !managementBusy) {
                managementBusy = true
                scope.launch {
                    try {
                        val result = dispatch(CoreCommand.RemoveAddon(addon.key))
                        if (removal?.key == addon.key) {
                            if (result == CoreCommandResult.Success) removal = null
                            else managementMessage = "Could not remove $name. Try again."
                        }
                    } finally { managementBusy = false }
                }
            }
        }
    }
    editing?.let { addon ->
        val name = safeAddonText(addon.displayName).ifBlank { "addon" }.take(60)
        var label by remember(addon.key) { mutableStateOf(safeAddonLabelInput(addon.localLabel.orEmpty())) }
        AddonManagementDialog("Local label for $name", television, ::back) {
            AddonText("Choose a short name to distinguish this configuration, such as Living room. The label stays on this device. Leave it blank to use the provider name.", television)
            AddonLabelInput(label, { label = safeAddonLabelInput(it) }, television, enabled = !managementBusy)
            managementMessage?.let { AddonText(it, television, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            AddonAction("Save label for $name", television, !managementBusy, primary = true) {
                managementBusy = true
                scope.launch {
                    try {
                        val result = dispatch(CoreCommand.SetAddonLabel(addon.key, label))
                        if (editing?.key == addon.key) {
                            if (result == CoreCommandResult.Success) editing = null
                            else managementMessage = "Could not save this label. Your previous label is unchanged. Try again."
                        }
                    } finally { managementBusy = false }
                }
            }
            AddonAction("Cancel label edit for $name", television, !managementBusy, action = ::back)
        }
    }
}

@Composable
private fun AddonManagementDialog(title: String, television: Boolean, onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().background(surface, RoundedCornerShape(24.dp)).padding(24.dp)
            .verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            AddonText(title, television, heading = true)
            content()
        }
    }
}

@Composable
private fun AddonLabelInput(value: String, onValueChange: (String) -> Unit, television: Boolean, enabled: Boolean) {
    val requester = remember { FocusRequester() }
    val modifier = Modifier.fillMaxWidth().testTag("addon-label-input").focusRequester(requester)
    if (television) {
        var focused by remember { mutableStateOf(false) }
        AddonText("Local label, up to 60 characters", true)
        BasicTextField(value, onValueChange, singleLine = true, enabled = enabled,
            modifier = modifier.heightIn(min = 56.dp).semantics { contentDescription = "Local addon label" }
                .onFocusChanged { focused = it.isFocused }
                .border(if (focused) 3.dp else 1.dp, if (focused) mint else Color.Gray, RoundedCornerShape(12.dp)).padding(16.dp),
            textStyle = TextStyle(color = Color.White, fontSize = 18.sp), cursorBrush = SolidColor(mint))
    } else {
        OutlinedTextField(value, onValueChange, singleLine = true, enabled = enabled, modifier = modifier,
            label = { Text("Local label, up to 60 characters") })
    }
    LaunchedEffect(Unit) { requester.requestFocus() }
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
internal fun AddonManifestInput(value: String, onValueChange: (String) -> Unit, television: Boolean, enabled: Boolean = true) {
    val label = "Paste or type an addon manifest link"
    if (television) {
        var focused by remember { mutableStateOf(false) }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            androidx.tv.material3.Text(label, color = Color.LightGray)
            BasicTextField(value, onValueChange, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
                .testTag("addon-manifest-input").semantics { contentDescription = label }.onFocusChanged { focused = it.isFocused }
                .border(if (focused) 3.dp else 1.dp, if (focused) mint else Color.Gray, RoundedCornerShape(12.dp)).padding(16.dp),
                singleLine = true, enabled = enabled, visualTransformation = PasswordVisualTransformation(),
                textStyle = TextStyle(color = Color.White, fontSize = 18.sp), cursorBrush = SolidColor(mint))
        }
    } else {
        OutlinedTextField(value, onValueChange, modifier = Modifier.fillMaxWidth().testTag("addon-manifest-input"),
            label = { Text(label) }, enabled = enabled, singleLine = true, visualTransformation = PasswordVisualTransformation(),
            colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                focusedBorderColor = mint, unfocusedBorderColor = Color.Gray, focusedLabelColor = mint, unfocusedLabelColor = Color.LightGray))
    }
}
