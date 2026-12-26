package app.kleer.addons

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.kleer.ui.*

/** Layout and input are independent. A computer normally uses the TV layout but has its own browser and clipboard. */
@Composable
internal fun PlaybackSetup(flow: CometSetupFlow, entry: AddonEntry, television: Boolean, desktop: Boolean,
    cometInstalled: Boolean, onSignIn: () -> Unit, onExit: () -> Unit, onReview: (String?) -> Unit) {
    val remote = television && !desktop
    var manual by rememberSaveable { mutableStateOf(false) }
    var tokenEntry by rememberSaveable { mutableStateOf(false) }
    var showPhoneCode by remember { mutableStateOf(false) }
    var connected by rememberSaveable { mutableStateOf(false) }
    val welcome = entry == AddonEntry.Welcome && !manual
    val phoneFirst = remote && !manual

    fun back() {
        when {
            tokenEntry -> tokenEntry = false
            manual -> manual = false
            else -> onExit()
        }
    }

    if (connected) {
        SetupComplete("Real-Debrid is connected. Kleer will ask Comet for sources when you choose a movie or show.",
            entry, television, onExit)
        return
    }
    BackHandler(enabled = !LocalPaneExiting.current, onBack = ::back)
    if (tokenEntry) {
        CometSetupCard(flow, television, remote, cometInstalled, onBack = ::back, onConnected = { connected = true })
        return
    }

    val title = when {
        welcome -> "Welcome to Kleer"
        entry == AddonEntry.Manager -> "Add an addon"
        else -> "Set up playback"
    }
    val intro = when {
        welcome -> "You can browse right away and finish setup later in Settings."
        phoneFirst -> "Use your phone to connect Real-Debrid or add a source. You won’t need to type with the remote."
        else -> "Source addons find ways to play movies and shows. Choose the account or setup link you already have."
    }
    key(manual) {
        SetupPanel(title, intro) {
            if (phoneFirst) {
                SetupChoice("Set up with your phone", "Scan one code for Real-Debrid or an addon link.", KleerIcons.QrCode,
                    primary = true, modifier = rememberFocusOnAppear(television)) { showPhoneCode = true }
                SetupChoice("Set up on this TV", "Enter a token or link with the remote.", KleerIcons.Tv) { manual = true }
            } else {
                SetupChoice(if (cometInstalled) "Reconnect Real-Debrid" else "Connect Real-Debrid",
                    "Find sources through the Comet addon.", KleerIcons.Bolt,
                    primary = true, modifier = rememberFocusOnAppear(television)) { tokenEntry = true }
                SetupChoice("Use a setup link", "Add a source addon with a link from its website.",
                    KleerIcons.Link) { onReview(null) }
            }
            if (welcome) SetupChoice("Sign in to Kleer", "Sync your devices or import from Stremio.",
                KleerIcons.Account, onClick = onSignIn)
            if (!remote) CinemaButton(if (desktop) "Set up with your phone" else "Use another device",
                { showPhoneCode = true }, icon = KleerIcons.QrCode, variant = ButtonVariant.Ghost)
            CinemaButton(if (welcome) "Browse first" else "Back", ::back, variant = ButtonVariant.Ghost)
        }
    }
    if (showPhoneCode) PlaybackPhoneDialog(flow, television, remote,
        onClose = { showPhoneCode = false },
        onConnected = { showPhoneCode = false; connected = true },
        onLink = { showPhoneCode = false; onReview(it) })
}

@Composable
internal fun SetupComplete(message: String, entry: AddonEntry, television: Boolean, onExit: () -> Unit) {
    BackHandler(enabled = !LocalPaneExiting.current, onBack = onExit)
    SetupPanel("Setup complete", safeAddonText(message)) {
        CinemaButton(when (entry) {
            AddonEntry.Welcome -> "Start browsing"
            AddonEntry.Title -> "Check sources again"
            AddonEntry.Manager -> "Back to addons"
            AddonEntry.Settings -> "Done"
        }, onExit, Modifier.fillMaxWidth().then(rememberFocusOnAppear(television)), variant = ButtonVariant.Primary)
    }
}

@Composable
internal fun SetupPanel(title: String, intro: String, content: @Composable ColumnScope.() -> Unit) {
    val tv = LocalTelevision.current
    BoxWithConstraints(Modifier.fillMaxSize().background(CinemaColors.Canvas)) {
        val wide = maxWidth >= 760.dp
        val gutter = if (wide) (maxWidth * .09f).coerceAtMost(160.dp) else if (tv) 42.dp else 22.dp
        Box(Modifier.matchParentSize().setupBackdrop(wide))
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = gutter, vertical = if (wide) 34.dp else 24.dp),
            verticalArrangement = Arrangement.Center) {
            Column(Modifier.widthIn(max = 520.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    KleerMark(22.dp)
                    CinemaText("Kleer", style = CinemaStyle.TitleM)
                }
                CinemaText(title, style = CinemaStyle.Headline, semanticHeading = true)
                CinemaText(intro, style = CinemaStyle.BodyM, muted = true)
                Spacer(Modifier.height(2.dp))
                content()
            }
        }
    }
}

@Composable
private fun SetupChoice(title: String, detail: String, icon: ImageVector, modifier: Modifier = Modifier,
    primary: Boolean = false, onClick: () -> Unit) {
    val control = rememberControlState()
    val focused = control.focused && LocalTelevision.current
    val fill = when {
        focused -> CinemaColors.FocusFill
        primary -> CinemaColors.Accent
        else -> CinemaColors.Surface3
    }
    val ink = if (focused || primary) CinemaColors.OnLight else CinemaColors.TextPrimary
    Row(modifier.fillMaxWidth().cinemaControl(control, CinemaShapes.L, fill, null, true, Role.Button, null, onClick,
        focusScale = 1.025f).padding(horizontal = 18.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Icon(icon, null, Modifier.size(24.dp), tint = if (primary || focused) ink else CinemaColors.Accent)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            CinemaText(title, style = CinemaStyle.TitleS, color = ink)
            CinemaText(detail, style = CinemaStyle.BodyS, color = if (primary || focused) ink.copy(alpha = .8f) else CinemaColors.TextSecondary)
        }
    }
}

/** A quiet landscape behind setup. The menu stays on the dark bank, even at narrow aspect ratios. */
private fun Modifier.setupBackdrop(wide: Boolean) = drawWithCache {
    val canvas = CinemaColors.Canvas
    val scale = minOf(size.height / 425f, size.width / if (wide) 600f else 475f)
    val left = size.width - 720f * scale
    val sky = Brush.verticalGradient(listOf(Color(0xFF102034), Color(0xFF276E71), Color(0xFFB3D8BD)), endY = 295f)
    val lake = Brush.verticalGradient(listOf(Color(0xFF487C77), Color(0xFF132D3B), canvas), startY = 284f, endY = 425f)
    val moon = Offset(588f, 141f)
    val glow = Brush.radialGradient(listOf(Color(0x809EFFCB), Color.Transparent), moon, 165f)
    fun ridge(path: String) = PathParser().parsePathString(path).toPath()
    val far = ridge("M210 172L350 136 398 114 478 178 530 201 578 178 633 127 662 150 720 185V290H210Z")
    val middle = ridge("M300 179L423 210 477 193 507 157 538 188 576 207 626 187 674 152 720 91V295H300Z")
    val near = ridge("M0 198L333 148 424 192 484 201 566 251 634 227 686 204 720 162V295H0Z")
    val bank = ridge("M720 151L692 188 666 204 632 246 541 284 720 288ZM720 274L684 303 614 324 720 348ZM720 342L647 373 553 389 437 425H720Z")
    val pine = ridge("M0 -62L8 -35 4 -38 13 -17 7 -21 18 4H-16L-6 -21 -12 -17 -4 -38 -8 -35Z")
    val shade = if (wide) Brush.horizontalGradient(0f to canvas, .55f to canvas.copy(alpha = .93f),
        .74f to canvas.copy(alpha = .58f), 1f to Color.Transparent, startX = left.coerceAtLeast(0f))
    else Brush.verticalGradient(listOf(canvas.copy(alpha = .46f), canvas.copy(alpha = .8f), canvas), endY = 415f * scale)
    onDrawBehind {
        withTransform({ translate(left); scale(scale, scale, Offset.Zero) }) {
            drawRect(sky, size = Size(720f, 288f))
            repeat(60) { i -> drawCircle(Color(0xB3DBF6ED), if (i % 7 == 0) 1f else .55f, Offset((i * 79 % 341) + 369f, (i * 109 % 126) + 4f)) }
            drawCircle(glow, 165f, moon)
            drawCircle(Color(0xFFD2F9DF), 45f, moon)
            drawPath(far, Color(0xFF468383))
            drawPath(middle, Color(0xFF275666))
            drawPath(near, Color(0xFF163C49))
            drawRect(lake, Offset(0f, 284f), Size(720f, 141f))
            repeat(48) { i ->
                val x = 579f + kotlin.math.sin(18f * i) * (9 + i * .55f)
                val y = 287f + i * 2
                drawLine(Color(0xFFC2FADF), Offset(x, y), Offset(x + 6 + i * 7 % 21, y), alpha = .5f / (1 + i * .1f))
            }
            drawPath(bank, Color(0xFF081720))
            repeat(7) { i ->
                val tree = .36f + i * .06f + (i % 3) * .18f
                withTransform({ translate(637f + i * 14, 320f - i * 6); scale(tree, tree, Offset.Zero) }) {
                    drawPath(pine, Color(0xFF081720))
                }
            }
        }
        drawRect(shade)
    }
}
