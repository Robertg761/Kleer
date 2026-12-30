package app.kleer.account

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.kleer.addons.configurationQr
import app.kleer.core.account.SignInCode
import app.kleer.ui.*

private val AccountPaneWidth = 640.dp

/** Settings > Account: sign in (email code, or a QR code on a TV), sync, Stremio import and sign-out. */
@Composable fun AccountScreen(controller: AccountController, onBack: () -> Unit) {
    val state by controller.state.collectAsState()
    val tv = LocalTelevision.current
    val backFocus = remember { FocusRequester() }
    val primaryFocus = remember { FocusRequester() }
    val step = state.step
    // Each step lands focus on its main control, so a remote never starts on Back.
    LaunchedEffect(step) {
        withFrameNanos { }
        runCatching { primaryFocus.requestFocus() }.onFailure { runCatching { backFocus.requestFocus() } }
    }
    val pane = Modifier.widthIn(max = AccountPaneWidth).fillMaxWidth()
    LazyColumn(Modifier.fillMaxSize(), state = rememberLazyListState(), horizontalAlignment = Alignment.CenterHorizontally,
        contentPadding = PaddingValues(horizontal = if (tv) 48.dp else 20.dp, vertical = if (tv) 27.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        pinnedHeader(tv) {
            Row(pane, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                CinemaButton("Back", {
                    if (step == AccountStep.Start || step == AccountStep.SignedIn) onBack() else controller.back()
                }, Modifier.focusRequester(backFocus), variant = ButtonVariant.Glass, size = ButtonSize.Compact,
                    icon = Icons.AutoMirrored.Filled.ArrowBack)
                Column(Modifier.weight(1f)) {
                    CinemaText("Account", heading = true, style = CinemaStyle.Headline)
                    CinemaText(state.email?.let { "Signed in as $it" } ?: "Sync your place, Library and addons between your TV and phone.",
                        muted = true, style = CinemaStyle.BodyM)
                }
            }
        }
        item(key = "body") {
            Column(pane.clip(CinemaShapes.L).background(CinemaColors.Surface1).border(1.dp, CinemaColors.Outline, CinemaShapes.L)
                .padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                when (step) {
                    AccountStep.Start -> StartStep(controller, tv, state.busy, primaryFocus)
                    AccountStep.Email -> EmailStep(controller, state.busy, primaryFocus)
                    is AccountStep.Code -> CodeStep(controller, step, state.busy, state.doing, primaryFocus)
                    is AccountStep.TvCode -> TvCodeStep(controller, step, primaryFocus)
                    AccountStep.SignedIn -> SignedInStep(controller, state.busy, state.doing, primaryFocus)
                    is AccountStep.ApproveTv -> ApproveStep(controller, step, state.busy, primaryFocus)
                    AccountStep.Stremio -> StremioStep(controller, state.busy, primaryFocus)
                    is AccountStep.UnsentWarning -> UnsentStep(controller, step, state.busy, state.doing, primaryFocus)
                }
                state.message?.let {
                    // InlineBanner announces itself, so no live region of its own here.
                    InlineBanner(it.text, Modifier.testTag("account-message"), tone = it.tone.feedback())
                }
            }
        }
        item(key = "footer") {
            CinemaText("Playback and subtitle settings stay separate on each device. Kleer keeps your addon settings, such as a debrid key, encrypted.",
                pane.padding(horizontal = 4.dp), muted = true, style = CinemaStyle.BodyS)
        }
    }
}

private fun AccountMessage.Tone.feedback() = when (this) {
    AccountMessage.Tone.Success -> FeedbackTone.Success
    AccountMessage.Tone.Info -> FeedbackTone.Info
    AccountMessage.Tone.Error -> FeedbackTone.Error
}

@Composable private fun Title(text: String) = CinemaText(text, heading = true, style = CinemaStyle.TitleM)
@Composable private fun Body(text: String) = CinemaText(text, muted = true, style = CinemaStyle.BodyM)

@Composable private fun StartStep(c: AccountController, tv: Boolean, busy: Boolean, focus: FocusRequester) {
    Title("Sign in to sync")
    Body("Pick up on your phone where you stopped on the TV. Your Library, what you've watched and your addons come along too.")
    if (tv) {
        CinemaButton(if (busy) "Getting a code…" else "Sign in with your phone", { c.showTvCode() }, Modifier.focusRequester(focus).fillMaxWidth(),
            variant = ButtonVariant.Primary, enabled = !busy)
        CinemaButton("Use email on this TV", { c.useEmail() }, Modifier.fillMaxWidth(), enabled = !busy)
    } else {
        CinemaButton("Sign in with email", { c.useEmail() }, Modifier.focusRequester(focus).fillMaxWidth(), variant = ButtonVariant.Primary)
        Body("To sign in a TV, open Settings > Account on the TV and scan its code with this phone.")
    }
}

@Composable private fun EmailStep(c: AccountController, busy: Boolean, focus: FocusRequester) {
    var email by remember { mutableStateOf("") }
    Title("Your email")
    Body("We'll email you a sign-in code. There's no password, and the first code creates your account.")
    TvSafeTextField(email, { email = it }, "Email", fieldModifier = Modifier.testTag("account-email"), focusRequester = focus,
        placeholder = "you@example.com", enabled = !busy, imeAction = ImeAction.Send, input = FieldInput.Email, onImeAction = { c.sendCode(email) })
    CinemaButton(if (busy) "Sending…" else "Email me a code", { c.sendCode(email) }, Modifier.fillMaxWidth(),
        variant = ButtonVariant.Primary, enabled = !busy && email.isNotBlank())
}

@Composable private fun CodeStep(c: AccountController, step: AccountStep.Code, busy: Boolean, doing: String?, focus: FocusRequester) {
    var code by remember(step) { mutableStateOf("") }
    val valid = SignInCode.isValid(code)
    Title("Check your email")
    Body("Enter the full code from the latest email we sent to ${step.email}.")
    TvSafeTextField(code, { code = SignInCode.normalize(it) }, "Code", fieldModifier = Modifier.testTag("account-code"),
        focusRequester = focus, enabled = !busy, imeAction = ImeAction.Done, input = FieldInput.OneTimeCode,
        onImeAction = { if (!busy && valid) c.verify(code) })
    if (!valid && code.length >= SignInCode.lengths.first) Body("Enter only the digits in the sign-in code.")
    CinemaButton(if (doing == AccountController.Doing.VERIFY) "Signing in…" else "Sign in", { c.verify(code) }, Modifier.fillMaxWidth(),
        variant = ButtonVariant.Primary, enabled = !busy && valid)
    CinemaButton(if (doing == AccountController.Doing.CODE) "Sending…" else "Send a new code", { c.sendCode(step.email) },
        Modifier.fillMaxWidth(), enabled = !busy)
}

@Composable private fun TvCodeStep(c: AccountController, step: AccountStep.TvCode, focus: FocusRequester) {
    val qr = remember(step.url) { configurationQr(step.url) }
    Title("Scan with your phone")
    Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
        QrCode(qr, "Sign-in QR code", Modifier.size(220.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Body("Point your phone's camera at the code. It opens Kleer if it's installed, or a sign-in page if not.")
            CinemaText(step.code.chunked(4).joinToString(" "), Modifier.testTag("account-tv-code"), style = CinemaStyle.Headline)
            Body("Waiting for your phone…")
        }
    }
    CinemaButton("Use email on this TV instead", { c.useEmail() }, Modifier.focusRequester(focus).fillMaxWidth())
}

@Composable private fun SignedInStep(c: AccountController, busy: Boolean, doing: String?, focus: FocusRequester) {
    val tv = LocalTelevision.current
    // Signing out takes the account's Library, places and addons off this device, so it asks first, like removing an addon.
    var confirming by rememberSaveable { mutableStateOf(false) }
    var backToSignOut by remember { mutableStateOf(false) }
    val signOutFocus = remember { FocusRequester() }
    val keep = remember { FocusRequester() }
    fun stay() { backToSignOut = true; confirming = false }
    // The question opens on the safe answer; "Stay signed in" (or Back) hands focus back to the button that asked.
    LaunchedEffect(confirming) {
        withFrameNanos { }
        if (confirming) runCatching { keep.requestFocus() }
        else if (backToSignOut) { backToSignOut = false; if (tv) runCatching { signOutFocus.requestFocus() } }
    }
    BackHandler(enabled = confirming && !LocalPaneExiting.current) { stay() }
    Title("Sync is on")
    if (!confirming) {
        Body("Your place in each episode, what you've watched, your Library and your addons are kept the same on every device signed in to this account.")
        CinemaButton(if (doing == AccountController.Doing.SYNC) "Syncing…" else "Sync now", { c.syncNow() }, Modifier.focusRequester(focus).fillMaxWidth(),
            variant = ButtonVariant.Primary, enabled = !busy)
        CinemaButton("Import from Stremio", { c.openStremioImport() }, Modifier.fillMaxWidth(), enabled = !busy)
        CinemaButton("Sign out", { confirming = true },
            Modifier.focusRequester(signOutFocus).fillMaxWidth(), variant = ButtonVariant.Danger, enabled = !busy)
    } else {
        // The question takes the buttons' place, so all of it is on a television's screen with nothing to scroll to.
        Column(Modifier.fillMaxWidth().clip(CinemaShapes.M).background(CinemaColors.Surface3)
            .border(1.dp, CinemaColors.Error.copy(alpha = .35f), CinemaShapes.M).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            CinemaText("Sign out of this device?", style = CinemaStyle.TitleS, semanticHeading = true)
            CinemaText("Your Library, your place in each title and your addons leave this device. They stay in your account for when you sign in again.",
                muted = true, style = CinemaStyle.BodyM)
            Row(horizontalArrangement = Arrangement.spacedBy(if (tv) 20.dp else 12.dp)) {
                // The question stays up while Kleer signs out, so the button that was pressed says so and keeps the remote.
                CinemaButton("Stay signed in", { stay() }, Modifier.weight(1f).focusRequester(keep).focusRequester(focus), enabled = !busy)
                CinemaButton(if (doing == AccountController.Doing.SIGN_OUT) "Signing out…" else "Sign out", { c.signOut() }, Modifier.weight(1f),
                    variant = ButtonVariant.Danger, enabled = !busy)
            }
        }
    }
}

@Composable private fun ApproveStep(c: AccountController, step: AccountStep.ApproveTv, busy: Boolean, focus: FocusRequester) {
    Title("Sign in this TV?")
    Body("The TV showing ${step.code.chunked(4).joinToString(" ")} will be signed in to your account. Only approve a TV you just scanned.")
    CinemaButton(if (busy) "Signing in the TV…" else "Sign in the TV", { c.approveTv(step.code) }, Modifier.focusRequester(focus).fillMaxWidth(),
        variant = ButtonVariant.Primary, enabled = !busy)
    CinemaButton("Cancel", { c.back() }, Modifier.fillMaxWidth(), enabled = !busy)
}

@Composable private fun StremioStep(c: AccountController, busy: Boolean, focus: FocusRequester) {
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    Title("Import from Stremio")
    Body("Brings your Stremio library, what you've watched and your addons into Kleer, once. Kleer doesn't keep your Stremio password.")
    TvSafeTextField(email, { email = it }, "Stremio email", fieldModifier = Modifier.testTag("stremio-email"), focusRequester = focus,
        enabled = !busy, imeAction = ImeAction.Next, input = FieldInput.Email)
    TvSafeTextField(password, { password = it }, "Stremio password", fieldModifier = Modifier.testTag("stremio-password"),
        enabled = !busy, imeAction = ImeAction.Done, visualTransformation = PasswordVisualTransformation(), input = FieldInput.Password,
        onImeAction = { c.importFromStremio(email, password) })
    CinemaButton(if (busy) "Importing…" else "Import", { c.importFromStremio(email, password); password = "" }, Modifier.fillMaxWidth(),
        variant = ButtonVariant.Primary, enabled = !busy && email.isNotBlank() && password.isNotEmpty())
}

@Composable private fun UnsentStep(c: AccountController, step: AccountStep.UnsentWarning, busy: Boolean, doing: String?, focus: FocusRequester) {
    Title("Some changes haven't synced yet")
    Body(when {
        step.titles > 0 -> "What you watched on this device for ${if (step.titles == 1) "1 title" else "${step.titles} titles"} hasn't reached your account. Signing out now loses it."
        step.addons -> "An addon change on this device hasn't reached your account. Signing out now loses it."
        else -> "Kleer can't reach your account to check. Anything watched here since the last sync would be lost."
    })
    CinemaButton(if (doing == AccountController.Doing.SYNC) "Syncing…" else "Wait until it's synced", { c.syncThenSignOut() },
        Modifier.focusRequester(focus).fillMaxWidth(), variant = ButtonVariant.Primary, enabled = !busy)
    CinemaButton(if (doing == AccountController.Doing.SIGN_OUT) "Signing out…" else "Sign out anyway", { c.signOut(force = true) },
        Modifier.fillMaxWidth(), variant = ButtonVariant.Danger, enabled = !busy)
}
