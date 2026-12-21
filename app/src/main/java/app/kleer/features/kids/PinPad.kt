package app.kleer.features.kids

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.kleer.ui.ButtonVariant
import app.kleer.ui.CinemaButton
import app.kleer.ui.CinemaColors
import app.kleer.ui.CinemaStyle
import app.kleer.ui.CinemaText

/**
 * A 4-digit PIN entry: a number pad of focusable keys (a remote moves with the D-pad and presses OK; the remote's own
 * digit keys work too), touch on a phone. The PIN is sent as soon as the fourth digit is in. [message] (a wrong PIN)
 * clears what was typed. [onCancel] is the Cancel key; Back is the caller's (it should cancel too).
 */
@Composable internal fun PinPad(title: String, message: String?, onPin: (String) -> Unit, onCancel: () -> Unit,
    modifier: Modifier = Modifier, subtitle: String? = null, enabled: Boolean = true) {
    var typed by remember(title, message) { mutableStateOf("") }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    fun press(digit: Char) {
        if (!enabled || typed.length >= ProfilePin.Length) return
        typed += digit
        if (typed.length == ProfilePin.Length) { val pin = typed; typed = ""; onPin(pin) }
    }
    Box(modifier.fillMaxSize().testTag("pin-pad").onPreviewKeyEvent { e ->
        if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        val digit = DigitKeys[e.key] ?: return@onPreviewKeyEvent false
        press(digit); true
    }, contentAlignment = Alignment.Center) {
        Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
            CinemaText(title, heading = true, style = CinemaStyle.Headline, textAlign = TextAlign.Center)
            subtitle?.let { Spacer(Modifier.height(6.dp)); CinemaText(it, muted = true, style = CinemaStyle.BodyM, textAlign = TextAlign.Center) }
            Spacer(Modifier.height(16.dp))
            Row(Modifier.semantics { contentDescription = "${typed.length} of ${ProfilePin.Length} digits entered" }.testTag("pin-dots"),
                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                repeat(ProfilePin.Length) { i ->
                    Box(Modifier.size(14.dp).clip(CircleShape).background(if (i < typed.length) CinemaColors.TextPrimary else CinemaColors.Surface3))
                }
            }
            Spacer(Modifier.height(10.dp))
            CinemaText(message ?: " ", Modifier.widthIn(max = 420.dp).semantics { liveRegion = LiveRegionMode.Polite }.testTag("pin-message"),
                style = CinemaStyle.BodyM, textAlign = TextAlign.Center, muted = message == null)
            Spacer(Modifier.height(10.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                listOf("123", "456", "789").forEach { row ->
                    Row(Modifier.widthIn(max = 396.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { d ->
                            CinemaButton(d.toString(), { press(d) }, Modifier.weight(1f).testTag("pin-key-$d")
                                .then(if (d == '1') Modifier.focusRequester(first) else Modifier), enabled = enabled)
                        }
                    }
                }
                Row(Modifier.widthIn(max = 396.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CinemaButton("Cancel", onCancel, Modifier.weight(1f).testTag("pin-cancel"), enabled = enabled, variant = ButtonVariant.Ghost)
                    CinemaButton("0", { press('0') }, Modifier.weight(1f).testTag("pin-key-0"), enabled = enabled)
                    CinemaButton("Delete", { typed = typed.dropLast(1) }, Modifier.weight(1f).testTag("pin-delete"), variant = ButtonVariant.Ghost)
                }
            }
        }
    }
}

private val DigitKeys = mapOf(Key.Zero to '0', Key.One to '1', Key.Two to '2', Key.Three to '3', Key.Four to '4',
    Key.Five to '5', Key.Six to '6', Key.Seven to '7', Key.Eight to '8', Key.Nine to '9',
    Key.NumPad0 to '0', Key.NumPad1 to '1', Key.NumPad2 to '2', Key.NumPad3 to '3', Key.NumPad4 to '4',
    Key.NumPad5 to '5', Key.NumPad6 to '6', Key.NumPad7 to '7', Key.NumPad8 to '8', Key.NumPad9 to '9')
