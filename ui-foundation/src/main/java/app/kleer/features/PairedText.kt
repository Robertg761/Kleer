package app.kleer.features

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import app.kleer.ui.FieldInput

/** The paired keyboard never reads the TV field. Only the active, editable field accepts replacement text. */
object PairedText {
    var active: ((String) -> Unit)? = null
    @Composable fun register(enabled: Boolean, input: FieldInput, change: (String) -> Unit) {
        if (!enabled || input !in setOf(FieldInput.Text, FieldInput.Name, FieldInput.Email)) return
        val latest by rememberUpdatedState(change)
        DisposableEffect(Unit) {
            val receiver: (String) -> Unit = { latest(it) }
            active = receiver
            onDispose { if (active === receiver) active = null }
        }
    }
}
